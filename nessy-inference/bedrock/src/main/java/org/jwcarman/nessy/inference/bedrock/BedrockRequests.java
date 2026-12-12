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
package org.jwcarman.nessy.inference.bedrock;

import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.jwcarman.nessy.api.Ambient;
import org.jwcarman.nessy.api.JsonSchema;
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
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.document.Document;
import software.amazon.awssdk.services.bedrockruntime.model.AnyToolChoice;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ConversationRole;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamRequest;
import software.amazon.awssdk.services.bedrockruntime.model.DocumentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.DocumentFormat;
import software.amazon.awssdk.services.bedrockruntime.model.DocumentSource;
import software.amazon.awssdk.services.bedrockruntime.model.ImageBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ImageFormat;
import software.amazon.awssdk.services.bedrockruntime.model.ImageSource;
import software.amazon.awssdk.services.bedrockruntime.model.Message;
import software.amazon.awssdk.services.bedrockruntime.model.OutputFormatType;
import software.amazon.awssdk.services.bedrockruntime.model.ReasoningContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ReasoningTextBlock;
import software.amazon.awssdk.services.bedrockruntime.model.SpecificToolChoice;
import software.amazon.awssdk.services.bedrockruntime.model.SystemContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.Tool;
import software.amazon.awssdk.services.bedrockruntime.model.ToolConfiguration;
import software.amazon.awssdk.services.bedrockruntime.model.ToolInputSchema;
import software.amazon.awssdk.services.bedrockruntime.model.ToolResultBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ToolResultContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ToolResultStatus;
import software.amazon.awssdk.services.bedrockruntime.model.ToolSpecification;
import software.amazon.awssdk.services.bedrockruntime.model.ToolUseBlock;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turn-speak into Bedrock's Converse shape.
 *
 * <p>Pure translation, and the only place in this module that knows what a role is. Nothing here
 * touches the network, which is what makes the whole projection testable without a credential.
 *
 * <p><b>The system list holds the instructions and nothing else.</b> Anything placed there sits
 * ahead of every message, so a change in it would invalidate a provider's cached prefix for the
 * whole conversation. Memory and state are text blocks at the head of the active turn's first user
 * message, tagged {@code <memory kind="...">} or {@code <state kind="...">}; ambient is text
 * blocks, tagged by its kind, at the end of the last user message, or a user message of its own
 * when the request would otherwise end on the assistant. A blank one is left out.
 *
 * <p><b>This wire insists that roles alternate.</b> Converse rejects two consecutive messages with
 * the same role, and a summary followed by an input is exactly that, so the drafted messages are
 * coalesced before they are sent: neighbours with one role become one message with both contents.
 * The same rule shapes the two awkward turns: a failed turn is answered for so that two questions
 * do not run together, and a refused turn is left out whole.
 */
public final class BedrockRequests {

  private static final int IMAGE_CEILING = 3_750_000;
  private static final int DOCUMENT_CEILING = 4_500_000;
  private static final String DOCUMENT_ATTACHED = "[document attached]";

  private BedrockRequests() {}

  public static ConverseStreamRequest toRequest(InferenceRequest request, JsonMapper mapper) {
    return toRequest(request, Map.of(), mapper);
  }

  /**
   * @param providerProperties the provider's own {@code bedrock.} map, overlaid here by the agent
   *     type's (spec §7a)
   */
  static ConverseStreamRequest toRequest(
      InferenceRequest request, Map<String, String> providerProperties, JsonMapper mapper) {
    BedrockPropertyReader.Read read =
        BedrockPropertyReader.read(
            VendorProperties.merge(providerProperties, request.options().properties()));
    ConverseStreamRequest.Builder builder =
        ConverseStreamRequest.builder().modelId(request.options().modelName());
    if (request.options().hasMaxTokens() || read.tunesInference()) {
      builder.inferenceConfig(config -> {
        if (request.options().hasMaxTokens()) {
          config.maxTokens(request.options().maxTokens());
        }
        read.temperature().ifPresent(config::temperature);
        read.topP().ifPresent(config::topP);
      });
    }

    builder.system(SystemContentBlock.fromText(request.systemPrompt().value()));

    InferenceContext context = request.context();
    List<Message> drafted =
        Stream.of(
                context.summaries().stream().map(BedrockRequests::summary),
                context.tail().stream().flatMap(turn -> turn(turn, mapper)),
                background(recalled(context)).stream(),
                turn(context.activeTurn(), mapper),
                background(context.ambient().stream().map(BedrockRequests::ambient)).stream())
            .flatMap(rendered -> rendered)
            .toList();
    builder.messages(uniquelyNamed(alternating(drafted)));

    // Converse cannot say "not this turn" at all, so answering now is expressed the only way it
    // can be here: by offering nothing. The cached prefix is the price, paid only on the turns a
    // bound fires.
    boolean answering = request.toolset().choice() instanceof ToolChoice.Answer;
    if (request.toolset().any() && !answering) {
      ToolConfiguration.Builder tools =
          ToolConfiguration.builder()
              .tools(
                  request.toolset().offers().stream().map(offer -> tool(offer, mapper)).toList());
      chooseTool(tools, request.toolset().choice());
      builder.toolConfig(tools.build());
    }
    request.outputSchema().ifPresent(schema -> askForShape(builder, schema));
    return builder.build();
  }

  /**
   * Asks for the answer in a shape, natively.
   *
   * <p>Converse takes the schema as a string, so unlike every other adapter here nothing has to be
   * parsed and rebuilt into a vendor type on the way through -- what {@link JsonSchema} holds is
   * what goes on the wire.
   *
   * <p>The name is a label this wire requires and nothing reads, so it is a constant rather than
   * something {@code JsonSchema} has to carry.
   */
  private static void askForShape(ConverseStreamRequest.Builder builder, JsonSchema schema) {
    builder.outputConfig(output ->
        output.textFormat(format ->
            format
                .type(OutputFormatType.JSON_SCHEMA)
                .structure(structure ->
                    structure.jsonSchema(json -> json.name("answer").schema(schema.json())))));
  }

  /**
   * How the model is told whether it may reach for what it was offered.
   *
   * <p>Converse has three: auto, any, and a named tool. It has no way to say "not this turn", so a
   * ban is refused here rather than quietly sent as something weaker. A caller that asked for no
   * tool and got one anyway would be worse off than one told it cannot have that here.
   */
  private static void chooseTool(ToolConfiguration.Builder builder, ToolChoice choice) {
    switch (choice) {
      case ToolChoice.Auto _ -> {
        // What the absent field already means.
      }
      case ToolChoice.None _ ->
          throw new IllegalArgumentException(
              "Bedrock's Converse API cannot forbid tool use for a turn; offer no tools instead");
      case ToolChoice.Any _ ->
          builder.toolChoice(
              software.amazon.awssdk.services.bedrockruntime.model.ToolChoice.builder()
                  .any(AnyToolChoice.builder().build())
                  .build());
      case ToolChoice.Named(ToolName name) ->
          builder.toolChoice(
              software.amazon.awssdk.services.bedrockruntime.model.ToolChoice.builder()
                  .tool(SpecificToolChoice.builder().name(name.value()).build())
                  .build());
      // Never reached: a request that means to answer sends no tool configuration at all, so
      // nothing calls this. Here because the grammar is sealed and silence would be a guess.
      case ToolChoice.Answer _ ->
          throw new IllegalStateException("answering sends no tools, so no choice to make");
    }
  }

  /** Neighbours with one role become one message, so the wire's alternation holds. */
  private static List<Message> alternating(List<Message> drafted) {
    List<Message> merged = new ArrayList<>();
    for (Message message : drafted) {
      Message last = merged.isEmpty() ? null : merged.getLast();
      if (last != null && last.role() == message.role()) {
        List<ContentBlock> content = new ArrayList<>(last.content());
        content.addAll(message.content());
        merged.set(merged.size() - 1, last.toBuilder().content(content).build());
      } else {
        merged.add(message);
      }
    }
    return merged;
  }

  /** Memory, then state, each as one tagged section of text. */
  private static Stream<String> recalled(InferenceContext context) {
    return Stream.concat(
        context.memory().stream()
            .map(memory ->
                tagged("memory kind=\"" + memory.kind() + "\"", "memory", memory.content())),
        context.state().stream()
            .map(state -> tagged("state kind=\"" + state.kind() + "\"", "state", state.content())));
  }

  private static String ambient(Ambient ambient) {
    return tagged(ambient.kind(), ambient.kind(), ambient.content());
  }

  /** A section's text between its tags, or an empty string when there is nothing to say. */
  private static String tagged(String opening, String closing, List<? extends Block> content) {
    String text = text(content).strip();
    return text.isEmpty() ? "" : "<%s>\n%s\n</%s>".formatted(opening, text, closing);
  }

  /**
   * One user message of text blocks, or none when every section was blank. Placed between other
   * messages it merges with a neighbouring user message in {@link #alternating}: ahead of the input
   * it precedes, and after the tool results it follows, so a result is never separated from the
   * call it answers.
   */
  private static Optional<Message> background(Stream<String> sections) {
    List<ContentBlock> content =
        sections.filter(section -> !section.isEmpty()).map(ContentBlock::fromText).toList();
    return content.isEmpty()
        ? Optional.empty()
        : Optional.of(Message.builder().role(ConversationRole.USER).content(content).build());
  }

  // ---- the conversation ----------------------------------------------------------------

  private static Message summary(Summary summary) {
    return Message.builder()
        .role(ConversationRole.USER)
        .content(
            ContentBlock.fromText(
                "<summary from=\"%d\" through=\"%d\">\n%s\n</summary>"
                    .formatted(
                        summary.chapter().from().value(),
                        summary.chapter().through().value(),
                        summary.text())))
        .build();
  }

  private static Stream<Message> turn(Turn turn, JsonMapper mapper) {
    if (turn.result() instanceof TurnResult.Refused) {
      return Stream.of();
    }
    Stream<Message> opening =
        message(ConversationRole.USER, turn.input().blocks(), mapper).stream();
    Stream<Message> middle =
        turn.exchanges().stream().flatMap(exchange -> exchange(exchange, mapper));
    Stream<Message> ending =
        switch (turn.result()) {
          case null -> Stream.of();
          case TurnResult.Answered(var blocks) ->
              message(ConversationRole.ASSISTANT, blocks, mapper).stream();
          case TurnResult.Failed _ ->
              Stream.of(
                  Message.builder()
                      .role(ConversationRole.ASSISTANT)
                      .content(
                          ContentBlock.fromText(
                              "(The previous attempt to answer did not complete.)"))
                      .build());
          case TurnResult.Refused _ -> Stream.of();
        };
    return Stream.concat(opening, Stream.concat(middle, ending));
  }

  /** One round: the assistant asking, then the results coming back as user content. */
  private static Stream<Message> exchange(Exchange exchange, JsonMapper mapper) {
    Optional<Message> asking = message(ConversationRole.ASSISTANT, exchange.request(), mapper);
    List<ContentBlock> results =
        exchange.outcomes().stream().map(BedrockRequests::answering).toList();
    if (results.isEmpty()) {
      return asking.stream();
    }
    Message answering = Message.builder().role(ConversationRole.USER).content(results).build();
    return Stream.concat(asking.stream(), Stream.of(answering));
  }

  /**
   * One result, quoting the call it answers. This wire can say a call went wrong: {@code ERROR}
   * carries both a failure and a denial, because in each case the model is being told the content
   * is not the tool's answer; what the two are is still distinguished in the words.
   */
  private static ContentBlock answering(ToolOutcome outcome) {
    return switch (outcome) {
      case ToolOutcome.Succeeded(CallId id, var blocks) ->
          result(
              id,
              blocks.stream().map(BedrockRequests::resultBlock).toList(),
              ToolResultStatus.SUCCESS);
      case ToolOutcome.Failed(CallId id, String message) ->
          result(id, List.of(ToolResultContentBlock.fromText(message)), ToolResultStatus.ERROR);
      case ToolOutcome.Denied(CallId id, String reason) ->
          result(
              id,
              List.of(
                  ToolResultContentBlock.fromText(
                      "This call was not run because it was not permitted: " + reason)),
              ToolResultStatus.ERROR);
    };
  }

  private static ContentBlock result(
      CallId id, List<ToolResultContentBlock> content, ToolResultStatus status) {
    return ContentBlock.fromToolResult(
        ToolResultBlock.builder().toolUseId(id.value()).content(content).status(status).build());
  }

  /** One block of a tool's answer, in the shape this wire takes it: text, image or document. */
  private static ToolResultContentBlock resultBlock(Block.ToolResultContent block) {
    return switch (block) {
      case Block.Text(String text) -> ToolResultContentBlock.fromText(text);
      case Block.Media media -> {
        ContentBlock sent = media(media);
        if (sent.image() != null) {
          yield ToolResultContentBlock.fromImage(sent.image());
        }
        if (sent.document() != null) {
          yield ToolResultContentBlock.fromDocument(sent.document());
        }
        yield ToolResultContentBlock.fromText(sent.text());
      }
    };
  }

  private static Optional<Message> message(
      ConversationRole role, List<? extends Block> blocks, JsonMapper mapper) {
    List<ContentBlock> content = new ArrayList<>();
    for (Block block : blocks) {
      toContent(block, mapper).ifPresent(content::add);
    }
    if (content.isEmpty()) {
      return Optional.empty();
    }
    // Converse refuses a user message that is nothing but a document, so it is given a word.
    boolean noText = content.stream().noneMatch(block -> block.text() != null);
    if (noText && content.stream().anyMatch(block -> block.document() != null)) {
      content.add(ContentBlock.fromText(DOCUMENT_ATTACHED));
    }
    return Optional.of(Message.builder().role(role).content(content).build());
  }

  private static Optional<ContentBlock> toContent(Block block, JsonMapper mapper) {
    return switch (block) {
      case Block.Text(String text) ->
          text.isEmpty() ? Optional.empty() : Optional.of(ContentBlock.fromText(text));
      case Block.Commentary(String text) ->
          text.isEmpty() ? Optional.empty() : Optional.of(ContentBlock.fromText(text));
      case Block.ToolCall(CallId id, ToolName name, String arguments) ->
          Optional.of(
              ContentBlock.fromToolUse(
                  ToolUseBlock.builder()
                      .toolUseId(id.value())
                      .name(name.value())
                      .input(document(mapper.readValue(arguments, Object.class)))
                      .build()));
      case Block.Media media -> Optional.of(media(media));
      case Block.Provider(String vendor, String payload) -> ours(vendor, payload, mapper);
    };
  }

  /**
   * Another vendor's opaque state is not ours to send, and our own must go back exactly as it came.
   * Reasoning is only accepted back with the signature it was issued with, so an unsigned one is
   * dropped rather than sent and rejected.
   */
  private static Optional<ContentBlock> ours(String vendor, String payload, JsonMapper mapper) {
    if (!BedrockInferenceProvider.VENDOR.equals(vendor)) {
      return Optional.empty();
    }
    Map<String, Object> data = mapper.readValue(payload, new TypeReference<>() {});
    return switch (String.valueOf(data.get("type"))) {
      case "reasoning" -> {
        String signature = String.valueOf(data.getOrDefault("signature", ""));
        yield signature.isEmpty()
            ? Optional.empty()
            : Optional.of(
                ContentBlock.fromReasoningContent(
                    ReasoningContentBlock.fromReasoningText(
                        ReasoningTextBlock.builder()
                            .text(String.valueOf(data.getOrDefault("text", "")))
                            .signature(signature)
                            .build())));
      }
      case "redacted" ->
          Optional.of(
              ContentBlock.fromReasoningContent(
                  ReasoningContentBlock.fromRedactedContent(
                      SdkBytes.fromByteArray(
                          Base64.getDecoder()
                              .decode(String.valueOf(data.getOrDefault("data", "")))))));
      default -> Optional.empty();
    };
  }

  // ---- tools ---------------------------------------------------------------------------

  private static Tool tool(ToolOffer offer, JsonMapper mapper) {
    return Tool.fromToolSpec(
        ToolSpecification.builder()
            .name(offer.name().value())
            .description(offer.description())
            .inputSchema(
                ToolInputSchema.fromJson(
                    document(mapper.readValue(offer.schema().json(), Object.class))))
            .build());
  }

  /**
   * Plain JSON values into the SDK's own {@link Document} tree. The SDK has no Jackson bridge, and
   * the two sides are on different Jackson majors anyway, so the bridge is maps and lists.
   */
  static Document document(Object value) {
    return switch (value) {
      case null -> Document.fromNull();
      case Map<?, ?> map -> {
        Document.MapBuilder builder = Document.mapBuilder();
        map.forEach((key, entry) -> builder.putDocument(String.valueOf(key), document(entry)));
        yield builder.build();
      }
      case List<?> list -> {
        Document.ListBuilder builder = Document.listBuilder();
        list.forEach(entry -> builder.addDocument(document(entry)));
        yield builder.build();
      }
      case Boolean flag -> Document.fromBoolean(flag);
      case Number number -> Document.fromNumber(number.toString());
      default -> Document.fromString(String.valueOf(value));
    };
  }

  /**
   * The text of a run of blocks. A media block has no text, so it is the note that stands in for it
   * here, as it does wherever this wire cannot carry the bytes.
   */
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

  /**
   * An image block, a document block, or the note that stands in for them: this wire takes the
   * formats in {@link #imageFormat} and {@link #documentFormat}, and nothing over its ceilings.
   */
  private static ContentBlock media(Block.Media media) {
    Optional<ImageFormat> image = imageFormat(media.mediaType());
    if (image.isPresent()) {
      return decodedSize(media) > IMAGE_CEILING
          ? ContentBlock.fromText(larger(media))
          : ContentBlock.fromImage(
              ImageBlock.builder()
                  .format(image.get())
                  .source(ImageSource.fromBytes(SdkBytes.fromByteArray(media.bytes())))
                  .build());
    }
    Optional<DocumentFormat> document = documentFormat(media.mediaType());
    if (document.isPresent()) {
      return decodedSize(media) > DOCUMENT_CEILING
          ? ContentBlock.fromText(larger(media))
          : ContentBlock.fromDocument(
              DocumentBlock.builder()
                  .format(document.get())
                  .name(documentName(media.name()))
                  .source(DocumentSource.fromBytes(SdkBytes.fromByteArray(media.bytes())))
                  .build());
    }
    return ContentBlock.fromText(omitted(media));
  }

  /**
   * The size of the content once decoded, worked out from the base64 text so that a block over its
   * ceiling is refused without being decoded at all.
   */
  private static int decodedSize(Block.Media media) {
    String data = media.data();
    int padding = data.endsWith("==") ? 2 : data.endsWith("=") ? 1 : 0;
    return data.length() / 4 * 3 - padding;
  }

  /**
   * Gives every document in the request a name of its own. Converse is not known to accept two
   * documents with one name, and an agent with two unnamed documents would then fail on every later
   * turn, so the first keeps its name and each repeat gets {@code -2}, {@code -3} and so on.
   */
  private static List<Message> uniquelyNamed(List<Message> messages) {
    Set<String> taken = new HashSet<>();
    return messages.stream()
        .map(message ->
            message.toBuilder()
                .content(
                    message.content().stream().map(block -> uniquelyNamed(block, taken)).toList())
                .build())
        .toList();
  }

  private static ContentBlock uniquelyNamed(ContentBlock block, Set<String> taken) {
    if (block.document() != null) {
      return ContentBlock.fromDocument(uniquelyNamed(block.document(), taken));
    }
    if (block.toolResult() != null) {
      List<ToolResultContentBlock> content =
          block.toolResult().content().stream().map(inner -> uniquelyNamed(inner, taken)).toList();
      return ContentBlock.fromToolResult(block.toolResult().toBuilder().content(content).build());
    }
    return block;
  }

  private static ToolResultContentBlock uniquelyNamed(
      ToolResultContentBlock block, Set<String> taken) {
    return block.document() == null
        ? block
        : ToolResultContentBlock.fromDocument(uniquelyNamed(block.document(), taken));
  }

  private static DocumentBlock uniquelyNamed(DocumentBlock document, Set<String> taken) {
    String name = document.name();
    String candidate = name;
    for (int repeat = 2; !taken.add(candidate); repeat++) {
      candidate = name + "-" + repeat;
    }
    return document.toBuilder().name(candidate).build();
  }

  private static Optional<ImageFormat> imageFormat(String mediaType) {
    return switch (mediaType) {
      case "image/png" -> Optional.of(ImageFormat.PNG);
      case "image/jpeg" -> Optional.of(ImageFormat.JPEG);
      case "image/gif" -> Optional.of(ImageFormat.GIF);
      case "image/webp" -> Optional.of(ImageFormat.WEBP);
      default -> Optional.empty();
    };
  }

  private static Optional<DocumentFormat> documentFormat(String mediaType) {
    return switch (mediaType) {
      case "application/pdf" -> Optional.of(DocumentFormat.PDF);
      case "text/csv" -> Optional.of(DocumentFormat.CSV);
      case "application/msword" -> Optional.of(DocumentFormat.DOC);
      case "application/vnd.openxmlformats-officedocument.wordprocessingml.document" ->
          Optional.of(DocumentFormat.DOCX);
      case "application/vnd.ms-excel" -> Optional.of(DocumentFormat.XLS);
      case "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" ->
          Optional.of(DocumentFormat.XLSX);
      case "text/html" -> Optional.of(DocumentFormat.HTML);
      case "text/plain" -> Optional.of(DocumentFormat.TXT);
      case "text/markdown" -> Optional.of(DocumentFormat.MD);
      default -> Optional.empty();
    };
  }

  /**
   * A name this wire accepts: letters, digits, spaces, hyphens, parentheses and square brackets,
   * with no run of spaces. Anything else becomes a hyphen; no name means {@code document}.
   *
   * <p>{@link Block.Media} already holds a name to non-blank and at most 200 characters, and
   * neither rewriting can empty it or lengthen it, so neither limit is checked again here.
   */
  private static String documentName(Optional<String> name) {
    return name.map(value -> value.replaceAll("[^A-Za-z0-9 \\-()\\[\\]]", "-"))
        .map(value -> value.replaceAll(" {2,}", " ").strip())
        .orElse("document");
  }

  private static String omitted(Block.Media media) {
    return "[" + media.mediaType() + " omitted: this model cannot read it]";
  }

  private static String larger(Block.Media media) {
    return "[" + media.mediaType() + " omitted: larger than this model accepts]";
  }
}
