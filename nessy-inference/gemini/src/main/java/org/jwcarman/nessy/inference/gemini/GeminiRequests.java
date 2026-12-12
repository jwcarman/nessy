/*
 * Copyright © 2026 James Carman
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jwcarman.nessy.inference.gemini;

import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionCallingConfig;
import com.google.genai.types.FunctionCallingConfigMode;
import com.google.genai.types.FunctionCallingConfigMode.Known;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.Part;
import com.google.genai.types.Tool;
import com.google.genai.types.ToolConfig;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jwcarman.nessy.api.Ambient;
import org.jwcarman.nessy.api.JsonSchema;
import org.jwcarman.nessy.api.Memory;
import org.jwcarman.nessy.api.State;
import org.jwcarman.nessy.api.VendorProperties;
import org.jwcarman.nessy.api.block.Block;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.nessy.api.turn.Exchange;
import org.jwcarman.nessy.api.turn.Summary;
import org.jwcarman.nessy.api.turn.ToolOutcome;
import org.jwcarman.nessy.api.turn.Turn;
import org.jwcarman.nessy.api.turn.TurnResult;
import org.jwcarman.nessy.inference.InferenceContext;
import org.jwcarman.nessy.inference.InferenceRequest;
import org.jwcarman.nessy.inference.ToolChoice;
import org.jwcarman.nessy.inference.ToolOffer;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turn-speak into the Gemini Developer API's {@code generateContent} shape: a list of {@link
 * Content} and a {@link GenerateContentConfig}.
 *
 * <p>Pure translation, and the only place in this module that knows what a role is. Nothing here
 * touches the network, which is what makes the whole projection testable without a key.
 *
 * <p>Two roles, {@code user} and {@code model}, and a system instruction beside them. A tool's
 * result is a {@code functionResponse} part on a user turn, addressed by the function's
 * <em>name</em> rather than the call's id, which is why an exchange is translated as a unit: the
 * names are on the calls it carries.
 */
public final class GeminiRequests {

  private static final String USER = "user";
  private static final String MODEL = "model";

  /**
   * Google's documented sentinel that tells the API to skip thought-signature validation for one
   * function-call part, rather than reject a replayed history that carries no signature: a call
   * that predates capture, or one another vendor made. Validation is skipped for that call only.
   */
  private static final byte[] SKIP_THOUGHT_SIGNATURE_VALIDATOR =
      "skip_thought_signature_validator".getBytes(StandardCharsets.UTF_8);

  private GeminiRequests() {}

  /**
   * The conversation: every summary, then every turn, as the wire wants them, with the strata that
   * are not the story placed around the turn in flight.
   *
   * <p>Memory and state are text parts at the head of the active turn's first user content, ahead
   * of the question, so everything before them is the same from one call to the next and the
   * provider's implicit cache can reuse it. Ambient is text parts at the very end of the request,
   * because it changes on every call and nothing after it is left to invalidate.
   */
  public static List<Content> toContents(InferenceRequest request, JsonMapper mapper) {
    InferenceContext context = request.context();
    List<Content> contents =
        new ArrayList<>(
            Stream.concat(
                    context.summaries().stream().map(GeminiRequests::summary),
                    context.tail().stream().flatMap(turn -> turn(turn, mapper)))
                .toList());
    List<Content> active = turn(context.activeTurn(), mapper).collect(Collectors.toList());
    List<Part> leading = leading(context);
    if (!leading.isEmpty()) {
      if (active.isEmpty()) {
        active.add(Content.builder().role(USER).parts(leading).build());
      } else {
        active.set(0, withLeading(active.getFirst(), leading));
      }
    }
    contents.addAll(active);
    List<Part> trailing = trailing(context);
    if (!trailing.isEmpty()) {
      appendTrailing(contents, trailing);
    }
    return List.copyOf(contents);
  }

  /** Memory, then state, each as a labelled text part; blank ones are left out. */
  private static List<Part> leading(InferenceContext context) {
    List<Part> parts = new ArrayList<>();
    for (Memory memory : context.memory()) {
      section("memory kind=\"%s\"".formatted(memory.kind()), "memory", memory.content())
          .ifPresent(parts::add);
    }
    for (State state : context.state()) {
      section("state kind=\"%s\"".formatted(state.kind()), "state", state.content())
          .ifPresent(parts::add);
    }
    return parts;
  }

  /** Ambient, each as a text part labelled by its kind; blank ones are left out. */
  private static List<Part> trailing(InferenceContext context) {
    List<Part> parts = new ArrayList<>();
    for (Ambient ambient : context.ambient()) {
      section(ambient.kind(), ambient.kind(), ambient.content()).ifPresent(parts::add);
    }
    return parts;
  }

  private static Optional<Part> section(
      String opening, String closing, List<? extends Block> blocks) {
    String text = text(blocks);
    return text.isBlank()
        ? Optional.empty()
        : Optional.of(Part.fromText("<%s>\n%s\n</%s>".formatted(opening, text.strip(), closing)));
  }

  private static Content withLeading(Content content, List<Part> leading) {
    List<Part> parts = new ArrayList<>(leading);
    parts.addAll(content.parts().orElse(List.of()));
    return Content.builder().role(content.role().orElse(USER)).parts(parts).build();
  }

  /**
   * Ambient joins the last content when that is a user content of text alone, and otherwise stands
   * in a user content of its own: function responses and text are not mixed in one content, and a
   * model content cannot carry background.
   */
  private static void appendTrailing(List<Content> contents, List<Part> trailing) {
    Optional<Content> last =
        contents.isEmpty() ? Optional.empty() : Optional.of(contents.getLast());
    if (last.isPresent() && isUserText(last.get())) {
      List<Part> parts = new ArrayList<>(last.get().parts().orElseThrow());
      parts.addAll(trailing);
      contents.set(contents.size() - 1, Content.builder().role(USER).parts(parts).build());
    } else {
      contents.add(Content.builder().role(USER).parts(trailing).build());
    }
  }

  private static boolean isUserText(Content content) {
    List<Part> parts = content.parts().orElse(List.of());
    return content.role().filter(USER::equals).isPresent()
        && !parts.isEmpty()
        && parts.stream().allMatch(part -> part.text().isPresent());
  }

  /**
   * The standing instruction, the token cap and the tools on offer.
   *
   * <p>The system instruction holds the system prompt and nothing else. It sits ahead of every
   * message, so anything in it that changes between calls would invalidate the provider's cache for
   * the whole conversation; memory, state and ambient travel in the conversation instead.
   */
  public static GenerateContentConfig toConfig(InferenceRequest request, JsonMapper mapper) {
    return toConfig(request, Map.of(), mapper);
  }

  /**
   * @param providerProperties the provider's own {@code gemini.} map, overlaid here by the agent
   *     type's (spec §7a)
   */
  static GenerateContentConfig toConfig(
      InferenceRequest request, Map<String, String> providerProperties, JsonMapper mapper) {
    GeminiPropertyReader.Read read =
        GeminiPropertyReader.read(
            VendorProperties.merge(providerProperties, request.options().properties()));
    GenerateContentConfig.Builder builder = GenerateContentConfig.builder();
    if (request.options().hasMaxTokens()) {
      builder.maxOutputTokens(request.options().maxTokens());
    }
    builder.systemInstruction(
        Content.builder().parts(List.of(Part.fromText(request.systemPrompt().value()))).build());
    if (request.toolset().any()) {
      builder.tools(
          List.of(
              Tool.builder()
                  .functionDeclarations(
                      request.toolset().offers().stream()
                          .map(offer -> declaration(offer, mapper))
                          .toList())
                  .build()));
      chooseTool(builder, request.toolset().choice());
    }
    request.outputSchema().ifPresent(schema -> askForShape(builder, schema, mapper));
    read.thinking().ifPresent(builder::thinkingConfig);
    return builder.build();
  }

  /**
   * Asks for the answer in a shape, natively.
   *
   * <p>{@code responseJsonSchema} takes JSON Schema as it stands, so nothing here has to translate
   * into this vendor's own {@code Schema} type and lose whatever does not survive the trip. The
   * MIME type goes with it: this wire wants both, and a schema without it is ignored rather than
   * refused, which is the worst of the three possible outcomes.
   */
  private static void askForShape(
      GenerateContentConfig.Builder builder, JsonSchema schema, JsonMapper mapper) {
    builder.responseMimeType("application/json");
    builder.responseJsonSchema(mapper.readValue(schema.json(), new TypeReference<Object>() {}));
  }

  /**
   * How the model is told whether it may reach for what it was offered.
   *
   * <p>Said only when it is not the default: {@code AUTO} is what this config already means when it
   * is absent, so a request written before this existed goes out unchanged.
   */
  private static void chooseTool(GenerateContentConfig.Builder builder, ToolChoice choice) {
    FunctionCallingConfig.Builder calling = FunctionCallingConfig.builder();
    switch (choice) {
      case ToolChoice.Auto _ -> {
        return;
      }
      case ToolChoice.None _ -> calling.mode(new FunctionCallingConfigMode(Known.NONE));
      // Gemini's NONE is documented as the model not calling a function and producing text, which
      // is what answering now means -- so the same mode serves a different intent, and the
      // declarations stay in the request rather than being stripped out of it.
      //
      // Documented rather than measured. If a model here returns nothing under this, the fallback
      // is the one Anthropic already takes: send no declarations.
      case ToolChoice.Answer _ -> calling.mode(new FunctionCallingConfigMode(Known.NONE));
      case ToolChoice.Any _ -> calling.mode(new FunctionCallingConfigMode(Known.ANY));
      case ToolChoice.Named(ToolName name) ->
          calling.mode(new FunctionCallingConfigMode(Known.ANY)).allowedFunctionNames(name.value());
    }
    builder.toolConfig(ToolConfig.builder().functionCallingConfig(calling.build()).build());
  }

  /**
   * The schema goes onto {@code parametersJsonSchema} whole, as plain maps and lists: this SDK
   * accepts a raw JSON Schema object there and serialises it with its own Jackson, which is not
   * this project's Jackson, so nothing typed crosses the boundary.
   */
  private static FunctionDeclaration declaration(ToolOffer offer, JsonMapper mapper) {
    Map<String, Object> schema = mapper.readValue(offer.schema().json(), new TypeReference<>() {});
    return FunctionDeclaration.builder()
        .name(offer.name().value())
        .description(offer.description())
        .parametersJsonSchema(schema)
        .build();
  }

  // ---- the conversation ----------------------------------------------------------------

  /**
   * A summary, standing where the turns it replaces once stood: user role and bracketed, because
   * {@code user} is the role that reads as something the model is being shown, and the tag and the
   * range tell it from a question.
   */
  private static Content summary(Summary summary) {
    return Content.builder()
        .role(USER)
        .parts(
            List.of(
                Part.fromText(
                    "<summary from=\"%d\" through=\"%d\">\n%s\n</summary>"
                        .formatted(
                            summary.chapter().from().value(),
                            summary.chapter().through().value(),
                            summary.text()))))
        .build();
  }

  /**
   * One turn, as this provider wants to be asked.
   *
   * <p>A turn that <b>failed</b> gets a model message saying so, so its question and the next
   * turn's question are not two user messages running together. A turn that was <b>refused</b> is
   * omitted whole, question included, because the question is what caused the refusal, and
   * re-sending it keeps the conversation refused for as long as it is in the request.
   */
  private static Stream<Content> turn(Turn turn, JsonMapper mapper) {
    if (turn.result() instanceof TurnResult.Refused) {
      return Stream.of();
    }
    Stream<Content> opening = content(USER, turn.input().blocks(), mapper).stream();
    Stream<Content> middle =
        turn.exchanges().stream().flatMap(exchange -> exchange(exchange, mapper));
    Stream<Content> ending =
        switch (turn.result()) {
          case null -> Stream.of();
          case TurnResult.Answered(var blocks) -> content(MODEL, blocks, mapper).stream();
          case TurnResult.Failed _ ->
              Stream.of(
                  Content.builder()
                      .role(MODEL)
                      .parts(
                          List.of(
                              Part.fromText("(The previous attempt to answer did not complete.)")))
                      .build());
          case TurnResult.Refused _ -> Stream.of();
        };
    return Stream.concat(opening, Stream.concat(middle, ending));
  }

  /**
   * One round: the model asking, then the results coming back on a user turn, one {@code
   * functionResponse} part per result, each addressed by the name of the function it answers.
   */
  private static Stream<Content> exchange(Exchange exchange, JsonMapper mapper) {
    Optional<Content> asking = content(MODEL, exchange.request(), mapper);
    Map<CallId, ToolName> names = new HashMap<>();
    for (Block.ToolCall call : exchange.calls()) {
      names.put(call.id(), call.name());
    }
    List<Part> results =
        exchange.outcomes().stream().map(outcome -> answering(outcome, names)).toList();
    if (results.isEmpty()) {
      return asking.stream();
    }
    Content answering = Content.builder().role(USER).parts(results).build();
    return Stream.concat(asking.stream(), Stream.of(answering));
  }

  /**
   * One result, addressed to the function it answers.
   *
   * <p>The response map is what the model reads. {@code output} carries a tool's answer and {@code
   * error} carries a failure or a denial, so the model is told when the content is not the tool's
   * answer; what the two are is still distinguished in the words.
   */
  private static Part answering(ToolOutcome outcome, Map<CallId, ToolName> names) {
    ToolName name = names.get(outcome.callId());
    if (name == null) {
      throw new IllegalArgumentException(
          "a tool result answers a call this exchange did not make: " + outcome.callId());
    }
    Map<String, Object> response =
        switch (outcome) {
          case ToolOutcome.Succeeded(var _, var blocks) -> Map.of("output", text(blocks));
          case ToolOutcome.Failed(var _, String message) -> Map.of("error", message);
          case ToolOutcome.Denied(var _, String reason) ->
              Map.of("error", "This call was not run because it was not permitted: " + reason);
        };
    return Part.fromFunctionResponse(name.value(), response);
  }

  /**
   * A run of blocks as one content, or nothing if none of them travels on this wire. Gemini ties a
   * thought signature to the call it belongs to, so this adapter's provider blocks are indexed by
   * call before the parts are built and replayed onto the calls they vouch for.
   */
  private static Optional<Content> content(
      String role, List<? extends Block> blocks, JsonMapper mapper) {
    Map<String, byte[]> signatures = signaturesByCall(blocks, mapper);
    List<Part> parts = new ArrayList<>();
    for (Block block : blocks) {
      switch (block) {
        case Block.Text(String text) -> {
          if (!text.isEmpty()) {
            parts.add(Part.fromText(text));
          }
        }
        case Block.Commentary(String text) -> {
          if (!text.isEmpty()) {
            parts.add(Part.fromText(text));
          }
        }
        case Block.ToolCall(CallId id, ToolName name, String arguments) ->
            parts.add(call(id, name, arguments, signatures.get(id.value()), mapper));
        case Block.Media media -> parts.add(Part.fromText(omitted(media)));
        case Block.Provider _ -> {
          // Carried on the call it vouches for, or another vendor's and not ours to send.
        }
      }
    }
    return parts.isEmpty()
        ? Optional.empty()
        : Optional.of(Content.builder().role(role).parts(parts).build());
  }

  private static Map<String, byte[]> signaturesByCall(
      List<? extends Block> blocks, JsonMapper mapper) {
    Map<String, byte[]> signatures = new HashMap<>();
    for (Block block : blocks) {
      if (block instanceof Block.Provider(String vendor, String payload)
          && GeminiInferenceProvider.VENDOR.equals(vendor)) {
        Map<String, Object> data = mapper.readValue(payload, new TypeReference<>() {});
        if ("thought-signature".equals(data.get("type"))) {
          try {
            signatures.put(
                String.valueOf(data.get("callId")),
                Base64.getDecoder().decode(String.valueOf(data.get("signature"))));
          } catch (IllegalArgumentException _) {
            // Not base64: replayed unsigned below rather than failing the whole request and
            // making this history permanently unreplayable through Gemini.
          }
        }
      }
    }
    return signatures;
  }

  /**
   * A call as the model made it, with its signature back on it. Absent means the call predates
   * capture or another vendor made it, not "no continuity wanted", so the sentinel goes on instead
   * of nothing, which the API would refuse.
   */
  private static Part call(
      CallId id, ToolName name, String arguments, byte[] signature, JsonMapper mapper) {
    Map<String, Object> args = mapper.readValue(arguments, new TypeReference<>() {});
    return Part.builder()
        .functionCall(FunctionCall.builder().id(id.value()).name(name.value()).args(args).build())
        .thoughtSignature(signature != null ? signature : SKIP_THOUGHT_SIGNATURE_VALIDATOR.clone())
        .build();
  }

  /** The text of a run of blocks; media becomes its note, calls and provider payloads nothing. */
  static String text(List<? extends Block> blocks) {
    StringBuilder text = new StringBuilder();
    for (Block block : blocks) {
      switch (block) {
        case Block.Text(String value) -> text.append(value);
        case Block.Commentary(String value) -> text.append(value);
        case Block.Media media -> text.append(omitted(media));
        case Block.Provider _, Block.ToolCall _ -> {
          // Not something a person reads.
        }
      }
    }
    return text.toString();
  }

  private static String omitted(Block.Media media) {
    return "[" + media.mediaType() + " omitted: this model cannot read it]";
  }
}
