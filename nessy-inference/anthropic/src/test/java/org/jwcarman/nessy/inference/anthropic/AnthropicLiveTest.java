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
package org.jwcarman.nessy.inference.anthropic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.Ambient;
import org.jwcarman.nessy.api.JsonSchema;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.SystemPrompt;
import org.jwcarman.nessy.api.Tokens;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.block.Block;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.nessy.api.turn.Exchange;
import org.jwcarman.nessy.api.turn.Input;
import org.jwcarman.nessy.api.turn.ToolOutcome;
import org.jwcarman.nessy.api.turn.Turn;
import org.jwcarman.nessy.api.turn.TurnResult;
import org.jwcarman.nessy.inference.Failure;
import org.jwcarman.nessy.inference.InferenceContext;
import org.jwcarman.nessy.inference.InferenceOptions;
import org.jwcarman.nessy.inference.InferenceRequest;
import org.jwcarman.nessy.inference.InferenceResult;
import org.jwcarman.nessy.inference.ToolChoice;
import org.jwcarman.nessy.inference.ToolOffer;
import org.jwcarman.nessy.inference.Toolset;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The one thing the offline tests cannot tell you: whether Anthropic accepts what this adapter
 * builds.
 *
 * <p>Every other test here asserts on params this code produced, which proves the projection is
 * what was intended and nothing at all about whether it is <em>right</em>. Three things in
 * particular fail offline-clean and break on first contact: a schema shape the vendor rejects, a
 * message ordering it refuses, and reasoning replayed with a signature it will not accept.
 *
 * <p><b>Skipped, not failed, without {@code ANTHROPIC_API_KEY}.</b> Run it deliberately:
 *
 * <pre>{@code
 * ANTHROPIC_API_KEY=sk-ant-... ./mvnw -pl nessy-inference/anthropic test -Dtest=AnthropicLiveTest
 * }</pre>
 */
@Tag("live")
class AnthropicLiveTest {

  private static Exchange exchangeOf(
      Seq seq, List<Block.ActionRequestContent> request, List<ToolOutcome> outcomes) {
    Map<CallId, String> actions = new LinkedHashMap<>();
    for (Block.ActionRequestContent block : request) {
      if (block instanceof Block.ToolCall call) {
        actions.put(call.id(), "did " + call.name().value());
      }
    }
    Map<CallId, String> results = new LinkedHashMap<>();
    for (ToolOutcome outcome : outcomes) {
      if (outcome instanceof ToolOutcome.Succeeded done && actions.containsKey(done.callId())) {
        results.put(done.callId(), "returned for " + done.callId().value());
      }
    }
    return new Exchange(seq, request, outcomes, actions, results);
  }

  /** The current Sonnet: what a deployment starting today would pick. */
  private static final String MODEL = "claude-sonnet-5-5";

  /**
   * For the features the newest models refuse with a 400: a forced tool choice ({@code any} or a
   * named tool) and a manual thinking budget. The adapter still sends both, so they are proven
   * where they are still accepted. Haiku 4.5 is the cheapest active model that takes both; when it
   * retires, so do these features on this vendor, and the tests that use it go with it.
   */
  private static final String LEGACY_MODEL = "claude-haiku-4-5";

  private static final SystemPrompt SYSTEM =
      new SystemPrompt("You are a terse assistant. Answer in one short sentence.");

  private static AnthropicInferenceProvider provider() {
    return provider(config -> {});
  }

  /** A provider configured as a deployment would configure it: thinking, caching, or neither. */
  private static AnthropicInferenceProvider provider(Consumer<AnthropicProviderConfig> customizer) {
    assumeTrue(System.getenv("ANTHROPIC_API_KEY") != null, "ANTHROPIC_API_KEY is not set");
    return AnthropicInferenceProvider.of(config -> {
      config.fromEnv();
      customizer.accept(config);
    });
  }

  private static Turn open(long id, String question) {
    return new Turn(
        new TurnId(id), new Input(new Seq(id), List.of(new Block.Text(question))), List.of(), null);
  }

  private static InferenceRequest asking(List<Turn> turns, List<ToolOffer> tools) {
    return asking(turns, tools, ToolChoice.auto());
  }

  private static InferenceRequest asking(
      List<Turn> turns, List<ToolOffer> tools, ToolChoice choice) {
    return asking(MODEL, turns, tools, choice);
  }

  private static InferenceRequest asking(
      String model, List<Turn> turns, List<ToolOffer> tools, ToolChoice choice) {
    return new InferenceRequest(
        SYSTEM,
        InferenceContext.of(turns),
        new Toolset(tools, choice),
        new InferenceOptions(model, 2048));
  }

  private static InferenceRequest askingFor(List<Turn> turns, JsonSchema shape) {
    return new InferenceRequest(
        SYSTEM,
        InferenceContext.of(turns),
        Toolset.none(),
        new InferenceOptions(MODEL, 2048),
        Optional.of(shape));
  }

  @Test
  void a_real_question_gets_a_real_answer() {
    try (AnthropicInferenceProvider provider = provider()) {
      InferenceResult result =
          provider.infer(asking(List.of(open(1, "What is the capital of France?")), List.of()));

      assertThat(result).isInstanceOf(InferenceResult.Answer.class);
      assertThat(((InferenceResult.Answer) result).blocks())
          .filteredOn(Block.Text.class::isInstance)
          .isNotEmpty()
          .allSatisfy(block -> assertThat(((Block.Text) block).text()).isNotBlank())
          .anySatisfy(
              block -> assertThat(((Block.Text) block).text()).containsIgnoringCase("Paris"));
    }
  }

  /**
   * The narrator hears the answer in pieces before the result carries it whole: several deltas, and
   * their concatenation is exactly the text the engine is handed.
   */
  @Test
  void the_answer_is_narrated_as_it_streams() {
    try (AnthropicInferenceProvider provider = provider()) {
      Narration narrated = new Narration();

      InferenceResult result =
          provider.infer(
              asking(List.of(open(1, "List the seven days of the week, one per line.")), List.of()),
              narrated);

      assertThat(result).isInstanceOf(InferenceResult.Answer.class);
      String answer =
          ((InferenceResult.Answer) result)
              .blocks().stream()
                  .filter(Block.Text.class::isInstance)
                  .map(block -> ((Block.Text) block).text())
                  .collect(java.util.stream.Collectors.joining());
      List<String> deltas = narrated.text();
      assertThat(deltas).as("a real stream arrives in more than one piece").hasSizeGreaterThan(1);
      assertThat(String.join("", deltas)).isEqualTo(answer);
    }
  }

  /**
   * The schema this project generates, accepted by the vendor and answered against. This wire takes
   * properties and required as named fields, so {@code AnthropicSchemas} is doing real surgery and
   * only Anthropic can say whether the result binds a call.
   */
  @Test
  void a_tool_offer_is_accepted_and_called_with_arguments_that_fit_its_schema() {
    try (AnthropicInferenceProvider provider = provider()) {
      ToolOffer lookup =
          new ToolOffer(
              new ToolName("lake_depth"),
              "returns the maximum depth of a named lake, in metres",
              new JsonSchema(
                  """
                  {"type":"object","properties":{"name":{"type":"string",\
                  "description":"the lake to look up"}},"required":["name"]}\
                  """));

      InferenceResult result =
          provider.infer(asking(List.of(open(1, "How deep is Loch Ness?")), List.of(lookup)));

      assertThat(result).isInstanceOf(InferenceResult.Actions.class);
      assertThat(((InferenceResult.Actions) result).blocks())
          .filteredOn(Block.ToolCall.class::isInstance)
          .singleElement()
          .isInstanceOfSatisfying(
              Block.ToolCall.class,
              call -> {
                assertThat(call.name()).isEqualTo(new ToolName("lake_depth"));
                assertThat(call.arguments()).contains("name").contains("Loch Ness");
              });
    }
  }

  /**
   * <b>The assertion this whole adapter most needs.</b> Reasoning is only accepted back with the
   * signature it was issued with, and that signature is opaque -- so a round trip is the only thing
   * that can prove this code carries it intact. If {@code Block.Provider} lost or reshaped one
   * byte, the second call below is a 400 and nothing offline would ever have said so.
   */
  @Test
  void reasoning_is_replayed_intact_on_the_next_turn() {
    try (AnthropicInferenceProvider provider =
        // At the highest effort, because adaptive thinking may answer an easy question without
        // thinking, and then there is nothing to replay.
        provider(config ->
            config
                .property(AnthropicProperties.THINKING_TYPE, AnthropicThinkingType.ADAPTIVE)
                .property(AnthropicProperties.EFFORT, AnthropicEffort.MAX))) {
      InferenceResult first =
          provider.infer(
              asking(
                  List.of(
                      open(
                          1,
                          "Privately work out 17 x 23 + 41 x 19 and check it twice. Reply with the number only.")),
                  List.of()));

      assertThat(first).isInstanceOf(InferenceResult.Answer.class);
      List<Block.AnswerContent> answered = ((InferenceResult.Answer) first).blocks();
      assertThat(answered)
          .as("thinking was asked for, so the reply should carry this vendor's own state")
          .anyMatch(Block.Provider.class::isInstance);

      // The whole turn, reasoning included, sent straight back as history.
      Turn done =
          new Turn(
              new TurnId(1),
              new Input(
                  new Seq(1),
                  List.of(
                      new Block.Text(
                          "Privately work out 17 x 23 + 41 x 19 and check it twice. Reply with the number only."))),
              List.of(),
              new TurnResult.Answered(answered));

      InferenceResult second =
          provider.infer(asking(List.of(done, open(3, "Now halve it.")), List.of()));

      assertThat(second)
          .as("a signature this code altered would come back as a 400 rather than an answer")
          .isInstanceOf(InferenceResult.Answer.class);
    }
  }

  /**
   * Background moves between calls -- it ends each request, after a message the next call sends
   * without it -- and on the models that bind thinking to its prefix that changes the prefix, a 400
   * for accounts created since 2026-08-31. With the adapter asking for mismatched blocks to be
   * dropped, the vendor answers.
   *
   * <p>On an older account the check is not enforced without the setting, so this could not have
   * failed there before the fix. What it proves anywhere is that the setting and its beta header
   * are accepted on a model that enforces the check, with thinking replayed under a changed prompt,
   * and that the vendor's report of the drop is read off the stream: this is the one place the real
   * wire shape of that report passes through the SDK.
   */
  @Test
  void a_changed_system_prompt_under_replayed_thinking_is_still_answered() {
    String question =
        "Privately work out 17 x 23 + 41 x 19 and check it twice. Reply with the number only.";
    InferenceOptions thinking =
        new InferenceOptions(
            MODEL, 4096, Map.of("anthropic.thinking.type", "adaptive", "anthropic.effort", "max"));
    try (AnthropicInferenceProvider provider = provider()) {
      InferenceResult first =
          provider.infer(
              new InferenceRequest(
                  SYSTEM,
                  InferenceContext.of(List.of(open(1, question))),
                  Toolset.none(),
                  thinking));

      assertThat(first).isInstanceOf(InferenceResult.Answer.class);
      List<Block.AnswerContent> answered = ((InferenceResult.Answer) first).blocks();
      assumeTrue(
          answered.stream().anyMatch(Block.Provider.class::isInstance),
          "adaptive thinking chose not to think, so there is nothing to replay");

      Turn done =
          new Turn(
              new TurnId(1),
              new Input(new Seq(1), List.of(new Block.Text(question))),
              List.of(),
              new TurnResult.Answered(answered));
      SystemPrompt changed =
          new SystemPrompt(SYSTEM.value() + "\n<plan>\nStep 2 of 3: report the total.\n</plan>");

      InferenceResult[] second = new InferenceResult[1];
      List<ILoggingEvent> logged =
          LogCapture.during(
              AnthropicInferenceProvider.class,
              () ->
                  second[0] =
                      provider.infer(
                          new InferenceRequest(
                              changed,
                              InferenceContext.of(
                                  List.of(done, open(3, "And what is half of that?"))),
                              Toolset.none(),
                              thinking)));

      assertThat(second[0])
          .as("a prefix that changed under replayed thinking is dropped by the vendor, not refused")
          .isInstanceOf(InferenceResult.Answer.class);
      assertThat(logged)
          .as("the drop is reported on message_start, the only place the wire shape is read")
          .anyMatch(event ->
              event.getLevel() == Level.DEBUG
                  && event
                      .getFormattedMessage()
                      .contains("thinking block(s) whose prefix had changed"));
    }
  }

  /** Prompt caching is money rather than correctness, so what matters is that it is accepted. */
  @Test
  void a_cached_request_is_accepted() {
    try (AnthropicInferenceProvider provider =
        provider(config ->
            config.property(AnthropicProperties.CACHE_TTL, AnthropicCacheTtl.FIVE_MINUTES))) {
      InferenceResult result =
          provider.infer(asking(List.of(open(1, "What is the capital of France?")), List.of()));

      assertThat(result).isInstanceOf(InferenceResult.Answer.class);
    }
  }

  // ---- whether the vendor honours a tool choice ----------------------------------------

  /** Two tools, so naming one is a choice the model did not make for itself. */
  private static List<ToolOffer> twoTools() {
    return List.of(
        new ToolOffer(
            new ToolName("lake_depth"),
            "returns the maximum depth of a named lake, in metres",
            new JsonSchema(
                """
                {"type":"object","properties":{"name":{"type":"string"}},"required":["name"]}\
                """)),
        new ToolOffer(
            new ToolName("weather"),
            "returns today's weather for a named place",
            new JsonSchema(
                """
                {"type":"object","properties":{"place":{"type":"string"}},"required":["place"]}\
                """)));
  }

  private static ToolName calledIn(InferenceResult result) {
    assertThat(result).isInstanceOf(InferenceResult.Actions.class);
    return ((InferenceResult.Actions) result)
        .blocks().stream()
            .filter(Block.ToolCall.class::isInstance)
            .map(Block.ToolCall.class::cast)
            .findFirst()
            .orElseThrow()
            .name();
  }

  /**
   * Naming the tool the question does not call for.
   *
   * <p>Asked about a lake with a lake tool on offer, a model left to itself reaches for that one.
   * Requiring the weather tool instead is the only way to tell a vendor that honoured the choice
   * from one that ignored the field and happened to agree.
   */
  @Test
  void requiring_one_tool_by_name_overrides_what_the_model_would_have_picked() {
    try (AnthropicInferenceProvider provider = provider()) {
      InferenceResult result =
          provider.infer(
              asking(
                  LEGACY_MODEL,
                  List.of(open(1, "How deep is Loch Ness?")),
                  twoTools(),
                  new ToolChoice.Named(new ToolName("weather"))));

      assertThat(calledIn(result))
          .as("the vendor was told which tool, and this is whether it listened")
          .isEqualTo(new ToolName("weather"));
    }
  }

  /** Requiring some tool, where an answer would otherwise have done. */
  @Test
  void requiring_some_tool_leaves_no_room_for_an_answer() {
    try (AnthropicInferenceProvider provider = provider()) {
      InferenceResult result =
          provider.infer(
              asking(
                  LEGACY_MODEL, List.of(open(1, "Say hello.")), twoTools(), new ToolChoice.Any()));

      assertThat(result)
          .as("nothing here needs a tool, so an Answer would mean the requirement was dropped")
          .isInstanceOf(InferenceResult.Actions.class);
    }
  }

  /**
   * Forbidding tools, where the model would plainly have reached for one.
   *
   * <p>What is asserted is that no call was made, not that an answer arrived in its place. Measured
   * 2026-09-20: with tools in the request and a ban on using them, Claude ends the turn with an
   * empty content array -- stop_reason end_turn, eight output tokens, no blocks at all. That is the
   * model choosing to say nothing rather than the ban failing, and an adapter that reports it as a
   * fault is reporting what happened.
   *
   * <p>Worth knowing before banning tools to break a loop on this vendor: the turn that comes back
   * may hold nothing to show anyone.
   */
  @Test
  void forbidding_tools_means_no_call_is_made() {
    try (AnthropicInferenceProvider provider = provider()) {
      InferenceResult result =
          provider.infer(
              asking(
                  List.of(open(1, "How deep is Loch Ness?")), twoTools(), new ToolChoice.None()));

      assertThat(result.usage().counted())
          .as("the call reached the model, so what came back is behaviour and not a failed send")
          .isTrue();
      assertThat(result)
          .as("the lake tool was right there, so a call would mean the ban was dropped")
          .isNotInstanceOf(InferenceResult.Actions.class);
    }
  }

  /**
   * A shape asked for, and a shape that comes back.
   *
   * <p>This adapter satisfies it with {@code output_config.format} on the stable Messages API --
   * the parameter that replaced the beta {@code output_format}. What is asserted is only the
   * contract every adapter shares: the answer is JSON matching the schema. Which mechanism ran is
   * exactly what a caller must never have to know.
   */
  @Test
  void an_answer_can_be_asked_for_in_a_shape() {
    JsonSchema shape =
        new JsonSchema(
            """
            {"type":"object",
             "properties":{"city":{"type":"string"},"country":{"type":"string"}},
             "required":["city","country"],
             "additionalProperties":false}\
            """);

    try (AnthropicInferenceProvider provider = provider()) {
      InferenceResult result =
          provider.infer(askingFor(List.of(open(1, "What is the capital of France?")), shape));

      assertThat(result).isInstanceOf(InferenceResult.Answer.class);
      JsonNode parsed =
          JsonMapper.builder().build().readTree(textOf((InferenceResult.Answer) result));
      assertThat(parsed.get("city").asString()).containsIgnoringCase("Paris");
      assertThat(parsed.get("country").asString()).containsIgnoringCase("France");
    }
  }

  /** Asking for a shape the question fits badly still comes back as that shape. */
  @Test
  void the_shape_is_honoured_even_when_the_question_fits_it_badly() {
    JsonSchema shape =
        new JsonSchema(
            """
            {"type":"object",
             "properties":{"answer":{"type":"string"},"confident":{"type":"boolean"}},
             "required":["answer","confident"],
             "additionalProperties":false}\
            """);

    try (AnthropicInferenceProvider provider = provider()) {
      InferenceResult result =
          provider.infer(askingFor(List.of(open(1, "Tell me a joke.")), shape));

      assertThat(result).isInstanceOf(InferenceResult.Answer.class);
      JsonNode parsed =
          JsonMapper.builder().build().readTree(textOf((InferenceResult.Answer) result));
      assertThat(parsed.has("answer")).isTrue();
      assertThat(parsed.has("confident")).isTrue();
    }
  }

  /**
   * A shape as the schema generator writes one: no {@code additionalProperties} anywhere, and an
   * object nested inside. The two tests above hand-write a tidier schema than any caller sends, so
   * they passed while every generated answer type was refused with a 400 (found 2026-10-03).
   */
  @Test
  void a_generated_shape_with_a_nested_object_is_accepted() {
    JsonSchema shape =
        new JsonSchema(
            """
            {"$schema":"https://json-schema.org/draft/2020-12/schema",
             "type":"object",
             "properties":{"city":{"type":"string"},
                           "where":{"type":"object",
                                    "properties":{"country":{"type":"string"}}}}}\
            """);

    try (AnthropicInferenceProvider provider = provider()) {
      InferenceResult result =
          provider.infer(askingFor(List.of(open(1, "What is the capital of France?")), shape));

      assertThat(result).isInstanceOf(InferenceResult.Answer.class);
      JsonNode parsed =
          JsonMapper.builder().build().readTree(textOf((InferenceResult.Answer) result));
      assertThat(parsed.get("city").asString()).containsIgnoringCase("Paris");
    }
  }

  private static String textOf(InferenceResult.Answer answer) {
    return answer.blocks().stream()
        .filter(Block.Text.class::isInstance)
        .map(Block.Text.class::cast)
        .map(Block.Text::text)
        .collect(Collectors.joining());
  }

  private static InferenceRequest carrying(
      SystemPrompt system, List<Turn> turns, Map<String, String> properties) {
    return carrying(MODEL, system, turns, properties);
  }

  private static InferenceRequest carrying(
      String model, SystemPrompt system, List<Turn> turns, Map<String, String> properties) {
    return new InferenceRequest(
        system,
        InferenceContext.of(turns),
        Toolset.none(),
        new InferenceOptions(model, 2048, properties));
  }

  /**
   * Section 9c's tier rule on the wire: a provider that does not think, an agent type that asks it
   * to.
   */
  @Test
  void an_agent_type_s_budget_makes_a_provider_that_does_not_think_think() {
    try (AnthropicInferenceProvider provider = provider()) {
      InferenceResult result =
          provider.infer(
              carrying(
                  LEGACY_MODEL,
                  SYSTEM,
                  List.of(open(1, "Think about it, then say how many continents there are.")),
                  Map.of("anthropic.thinking.budget_tokens", "1024")));

      assertThat(result).isInstanceOf(InferenceResult.Answer.class);
      assertThat(((InferenceResult.Answer) result).blocks())
          .as("thinking was asked for, so the reply carries this vendor's own state")
          .anyMatch(Block.Provider.class::isInstance);
    }
  }

  /**
   * A tool loop with caching on: the second call must read back what the first one wrote.
   *
   * <p>The standing prompt and the one tool are far too short to cache, so a read here is a read of
   * the conversation. It shows the vendor accepts a marker on a tool result and finds a prefix the
   * last request stored; with only two blocks between the rounds it cannot tell which of the two
   * markers found it.
   */
  @Test
  void a_cached_tool_loop_reads_back_what_the_last_call_wrote() {
    ToolOffer lookup =
        new ToolOffer(
            new ToolName("lake_depth"),
            "returns the maximum depth of a named lake, in metres",
            new JsonSchema(
                """
                {"type":"object","properties":{"name":{"type":"string"}},"required":["name"]}\
                """));
    Input question =
        new Input(new Seq(1), List.of(new Block.Text("How deep are Loch Ness and Loch Morar?")));
    Exchange ness = looked(2, "call_ness", "Loch Ness", "230 metres. ");
    Exchange morar = looked(4, "call_morar", "Loch Morar", "310 metres. ");
    Turn afterOneRound = new Turn(new TurnId(1), question, List.of(ness), null);
    Turn afterTwoRounds = new Turn(new TurnId(1), question, List.of(ness, morar), null);
    Map<String, String> cached = Map.of("anthropic.cache_control.ttl", "FIVE_MINUTES");

    try (AnthropicInferenceProvider provider = provider()) {
      InferenceResult first = provider.infer(looping(afterOneRound, lookup, cached));
      InferenceResult second = provider.infer(looping(afterTwoRounds, lookup, cached));

      assertThat(first).isNotInstanceOf(InferenceResult.Fault.class);
      assertThat(second).isNotInstanceOf(InferenceResult.Fault.class);
      assertThat(second.usage().cacheReadTokens())
          .as("the second call starts with everything the first one ended on")
          .isInstanceOfSatisfying(
              Tokens.Counted.class, read -> assertThat(read.count()).isPositive());
    }
  }

  /**
   * Background that differs on every call sits after the cached prefix, so it cannot spoil it: the
   * second and third calls of a tool loop read back what the call before wrote even though the
   * clock said something new each time.
   */
  @Test
  void ambient_that_changes_on_every_call_does_not_spoil_the_cache() {
    ToolOffer lookup =
        new ToolOffer(
            new ToolName("lake_depth"),
            "returns the maximum depth of a named lake, in metres",
            new JsonSchema(
                """
                {"type":"object","properties":{"name":{"type":"string"}},"required":["name"]}\
                """));
    Input question =
        new Input(
            new Seq(1),
            List.of(new Block.Text("How deep are Loch Ness, Loch Morar and Loch Lomond?")));
    Exchange ness = looked(2, "call_ness", "Loch Ness", "230 metres. ");
    Exchange morar = looked(4, "call_morar", "Loch Morar", "310 metres. ");
    Exchange lomond = looked(6, "call_lomond", "Loch Lomond", "190 metres. ");
    Map<String, String> cached = Map.of("anthropic.cache_control.ttl", "FIVE_MINUTES");

    try (AnthropicInferenceProvider provider = provider()) {
      InferenceResult first =
          provider.infer(
              withClock(
                  new Turn(new TurnId(1), question, List.of(ness), null),
                  lookup,
                  cached,
                  "it is 10:00"));
      InferenceResult second =
          provider.infer(
              withClock(
                  new Turn(new TurnId(1), question, List.of(ness, morar), null),
                  lookup,
                  cached,
                  "it is 10:01"));
      InferenceResult third =
          provider.infer(
              withClock(
                  new Turn(new TurnId(1), question, List.of(ness, morar, lomond), null),
                  lookup,
                  cached,
                  "it is 10:02"));

      assertThat(first).isNotInstanceOf(InferenceResult.Fault.class);
      assertThat(second).isNotInstanceOf(InferenceResult.Fault.class);
      assertThat(third).isNotInstanceOf(InferenceResult.Fault.class);
      assertThat(second.usage().cacheReadTokens())
          .as("the second call reads the first call's prefix")
          .isInstanceOfSatisfying(
              Tokens.Counted.class, read -> assertThat(read.count()).isPositive());
      assertThat(third.usage().cacheReadTokens())
          .as("the third call reads the second call's prefix")
          .isInstanceOfSatisfying(
              Tokens.Counted.class, read -> assertThat(read.count()).isPositive());
    }
  }

  private static InferenceRequest withClock(
      Turn turn, ToolOffer offer, Map<String, String> properties, String clock) {
    return new InferenceRequest(
        SYSTEM,
        new InferenceContext(List.of(turn), List.of(Ambient.text("clock", clock))),
        new Toolset(List.of(offer), ToolChoice.auto()),
        new InferenceOptions(MODEL, 2048, properties));
  }

  /** One call and a result long enough that the prefix it ends is worth caching. */
  private static Exchange looked(long seq, String callId, String lake, String depth) {
    return exchangeOf(
        new Seq(seq),
        List.of(
            new Block.ToolCall(
                new CallId(callId),
                new ToolName("lake_depth"),
                "{\"name\":\"%s\"}".formatted(lake))),
        List.of(
            new ToolOutcome.Succeeded(
                new CallId(callId),
                List.of(
                    new Block.Text(
                        depth
                            + "Survey notes you may ignore: the loch is deep and cold. "
                                .repeat(300))))));
  }

  private static InferenceRequest looping(
      Turn turn, ToolOffer offer, Map<String, String> properties) {
    return new InferenceRequest(
        SYSTEM,
        InferenceContext.of(List.of(turn)),
        new Toolset(List.of(offer), ToolChoice.auto()),
        new InferenceOptions(MODEL, 2048, properties));
  }

  /** A prefix long enough to cache, asked twice: a write, then a read, is reported. */
  @Test
  void a_ttl_property_caches_the_prefix() {
    SystemPrompt longPrompt =
        new SystemPrompt(
            "You are a terse assistant. "
                + "Background you may ignore: the loch is deep and cold. ".repeat(300));
    Map<String, String> cached = Map.of("anthropic.cache_control.ttl", "FIVE_MINUTES");

    try (AnthropicInferenceProvider provider = provider()) {
      InferenceResult first =
          provider.infer(carrying(longPrompt, List.of(open(1, "Say hello.")), cached));
      InferenceResult second =
          provider.infer(carrying(longPrompt, List.of(open(1, "Say hello.")), cached));

      assertThat(List.of(first.usage().cacheWriteTokens(), second.usage().cacheReadTokens()))
          .as("the prefix was written to the cache, or read back from it")
          .anyMatch(count -> count instanceof Tokens.Counted(int value) && value > 0);
    }
  }

  /**
   * With no ttl property anywhere, the prefix is cached all the same: five minutes is the default.
   */
  @Test
  void a_request_that_says_nothing_about_caching_caches_the_prefix() {
    SystemPrompt longPrompt =
        new SystemPrompt(
            "You are a terse assistant. "
                + "Background you may ignore: the loch is wide and dark. ".repeat(300));

    try (AnthropicInferenceProvider provider = provider()) {
      InferenceResult first =
          provider.infer(carrying(longPrompt, List.of(open(1, "Say hello.")), Map.of()));
      InferenceResult second =
          provider.infer(carrying(longPrompt, List.of(open(1, "Say hello.")), Map.of()));

      assertThat(List.of(first.usage().cacheWriteTokens(), second.usage().cacheReadTokens()))
          .as("the prefix was written to the cache, or read back from it")
          .anyMatch(count -> count instanceof Tokens.Counted(int value) && value > 0);
    }
  }

  /**
   * {@code DISABLED} sends no marker, so the same long prefix asked twice is neither written nor
   * read.
   */
  @Test
  void disabled_caches_nothing() {
    SystemPrompt longPrompt =
        new SystemPrompt(
            "You are a terse assistant. "
                + "Background you may ignore: the loch is long and narrow. ".repeat(300));
    Map<String, String> disabled = Map.of("anthropic.cache_control.ttl", "DISABLED");

    try (AnthropicInferenceProvider provider = provider()) {
      InferenceResult first =
          provider.infer(carrying(longPrompt, List.of(open(1, "Say hello.")), disabled));
      InferenceResult second =
          provider.infer(carrying(longPrompt, List.of(open(1, "Say hello.")), disabled));

      List<Tokens> counts =
          List.of(
              first.usage().cacheWriteTokens(),
              first.usage().cacheReadTokens(),
              second.usage().cacheWriteTokens(),
              second.usage().cacheReadTokens());
      assertThat(counts)
          .as("nothing was written to the cache or read from it")
          .isNotEmpty()
          .noneMatch(count -> count instanceof Tokens.Counted(int value) && value > 0);
    }
  }

  // ---- a reply cut off at the output limit ----------------------------------------------

  private static final String LISTING =
      "Write the numbers 1 to 500, one per line, each followed by a colon and its square, for"
          + " example '12: 144'. Write every line yourself, starting now: no program, no"
          + " explanation, nothing but those lines.";

  private static final String NOTE_REQUEST =
      "Call save_note once, now. Its text must be the numbers 1 to 2000, one per line, each"
          + " followed by a colon and its square.";

  private static final ToolOffer SAVE_NOTE =
      new ToolOffer(
          new ToolName("save_note"),
          "saves a note",
          new JsonSchema(
              """
              {"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}\
              """));

  private static InferenceRequest limited(String question, Toolset toolset) {
    return limited(MODEL, question, toolset);
  }

  private static InferenceRequest limited(String model, String question, Toolset toolset) {
    return new InferenceRequest(
        new SystemPrompt("You are a terse assistant."),
        InferenceContext.of(List.of(open(1, question))),
        toolset,
        new InferenceOptions(model, 1500));
  }

  /**
   * A reply the vendor cut off at the output limit comes back as {@code Truncated}, holding what
   * was written, and is neither an answer nor a fault.
   *
   * <p>The full listing needs far more than the 1500 tokens allowed, and 1500 leaves room for a
   * model that reasons a little before it writes.
   */
  @Test
  void an_answer_cut_off_at_the_output_limit_is_truncated_and_keeps_what_was_written() {
    // Thinking off, as this model spells it: adaptive thinking can spend the whole limit before a
    // word of the listing is written, and that is the empty answer, not a truncated one.
    try (AnthropicInferenceProvider provider =
        provider(config ->
            config.property(
                AnthropicProperties.THINKING_TYPE, AnthropicThinkingType.BETWEEN_TOOLS))) {
      InferenceResult result = provider.infer(limited(LISTING, Toolset.none()));

      assertThat(result)
          .as("the reply, whole: %s", result)
          .isInstanceOf(InferenceResult.Truncated.class);
      InferenceResult.Truncated truncated = (InferenceResult.Truncated) result;
      assertThat(truncated.blocks()).isNotEmpty();
      assertThat(truncated.blocks())
          .filteredOn(Block.Text.class::isInstance)
          .isNotEmpty()
          .anySatisfy(block -> {
            String written = ((Block.Text) block).text();
            assertThat(written).isNotBlank();
            assertThat(written.strip()).startsWith("1: 1");
          });
      assertThat(truncated.usage().outputTokens())
          .as("the reply was written, and the vendor counted it")
          .isInstanceOfSatisfying(
              Tokens.Counted.class, written -> assertThat(written.count()).isPositive());
    }
  }

  /**
   * A tool call cut off at the output limit is a permanent fault and is never a call to run.
   *
   * <p>One tool, {@code save_note}, is offered and the model is required to call it with {@link
   * ToolChoice.Named}, the same way {@code
   * requiring_one_tool_by_name_overrides_what_the_model_would_have_picked} does. The text it is
   * asked to carry cannot fit in 1500 tokens, so the call is cut off mid-argument. What matters is
   * the first assertion: a call whose arguments are incomplete, or empty, must never be handed over
   * to run. The wire's own wording for the cut-off varies by model, so only {@code tool call} is
   * asserted of the reason.
   *
   * <p>Measured 2026-10-02 by a raw-HTTP probe: the non-streamed Messages API returned a cut-off
   * call as {@code tool_use} with {@code input: {}}, which parses, so a reader that trusted the
   * block would have run the tool with no arguments.
   */
  @Test
  void a_tool_call_cut_off_at_the_output_limit_is_a_fault_and_is_never_a_call_to_run() {
    try (AnthropicInferenceProvider provider = provider()) {
      InferenceResult result =
          provider.infer(
              limited(
                  LEGACY_MODEL,
                  NOTE_REQUEST,
                  new Toolset(
                      List.of(SAVE_NOTE), new ToolChoice.Named(new ToolName("save_note")))));

      assertThat(result)
          .as(
              "a call cut off at the output limit must never be handed over to run; result: %s",
              result)
          .isNotInstanceOf(InferenceResult.Actions.class);
      assertThat(result)
          .as("the reply, whole: %s", result)
          .isInstanceOf(InferenceResult.Fault.class);
      assertThat(((InferenceResult.Fault) result).failure())
          .isInstanceOfSatisfying(
              Failure.Permanent.class,
              failure -> assertThat(failure.reason()).contains("tool call"));
    }
  }

  /**
   * A copy of {@code ProseSummarizer.PROMPT} in {@code nessy-engine}, which this module cannot
   * depend on. Keep the two in step.
   */
  private static final String SUMMARY_PROMPT =
      """
      You are writing the record of one part of a longer conversation. It will be shown in place of that
      part, and it is the only trace of it that is kept in view, so it must stand alone.

      Keep what a reader would need in order to continue:
      - who said or did what, with names, places, numbers, identifiers and dates exactly as given
      - decisions made, and what they were made for
      - commitments and obligations, in either direction, and how things turned out
      - questions raised that are still open

      Work out actual dates when someone says "yesterday" or "last week" and the date is known. Do not
      narrate, and do not describe the conversation as a conversation. Keep exact values: a name, a
      number or an identifier is worth more than a sentence about it.
      """;

  private static final String CHAPTER_AS_TEXT =
      """
      user: my birthday is on 12/21
      assistant did: DaysUntilRequest[date=2025-12-21] -- succeeded: -285 days
      assistant did: remember the birthday -- succeeded: noted
      assistant: Got it! Your birthday was about 9.5 months ago.
      user: how about my upcoming birthday in 2026
      assistant did: DaysUntilRequest[date=2026-12-21] -- succeeded: 80 days
      assistant: Your birthday is in 80 days.

      Write the record of everything above now.\
      """;

  /**
   * A chapter written out as text, with its tool calls as recorded lines, is summarised.
   *
   * <p>On 2026-10-02 the same chapter sent as messages with tool blocks, and no tools declared,
   * came back empty five times of five on claude-sonnet-4-5; this is what is sent instead. The
   * request is the one {@code ProseSummarizer} builds: the rendered chapter and the ask as the
   * active turn's single input, no tools, sent as a one-off.
   */
  @Test
  void a_chapter_written_out_as_text_with_tool_lines_is_summarised() {
    try (AnthropicInferenceProvider provider = provider()) {
      Turn asking = open(1, CHAPTER_AS_TEXT);
      InferenceRequest request =
          new InferenceRequest(
                  new SystemPrompt(SUMMARY_PROMPT),
                  new InferenceContext(
                      List.of(), List.of(), List.of(), List.of(), asking, List.of()),
                  Toolset.none(),
                  new InferenceOptions(MODEL, 1024))
              .asOneOff();

      InferenceResult result = provider.infer(request);

      assertThat(result)
          .as("the reply, whole: %s", result)
          .isInstanceOf(InferenceResult.Answer.class);
      assertThat(((InferenceResult.Answer) result).blocks())
          .filteredOn(Block.Text.class::isInstance)
          .isNotEmpty()
          .allSatisfy(block -> assertThat(((Block.Text) block).text()).isNotBlank())
          .anySatisfy(block -> assertThat(((Block.Text) block).text()).contains("80"));
    }
  }

  // ---- media: the word in the picture, or in the document, comes back in the answer ----

  private static byte[] nessyPng() {
    BufferedImage image = new BufferedImage(400, 120, BufferedImage.TYPE_INT_RGB);
    Graphics2D graphics = image.createGraphics();
    try {
      graphics.setColor(Color.WHITE);
      graphics.fillRect(0, 0, 400, 120);
      graphics.setColor(Color.BLACK);
      graphics.setRenderingHint(
          RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
      graphics.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 80));
      graphics.drawString("NESSY", 30, 90);
    } finally {
      graphics.dispose();
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try {
      ImageIO.write(image, "png", out);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toByteArray();
  }

  private static byte[] lochPdf() {
    try (InputStream in = AnthropicLiveTest.class.getResourceAsStream("/loch.pdf")) {
      return Objects.requireNonNull(in, "loch.pdf is a test resource").readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Block.Media nessyImage() {
    return Block.Media.of("image/png", nessyPng());
  }

  private static Block.Media lochDocument() {
    return Block.Media.of("application/pdf", lochPdf(), "loch.pdf");
  }

  private static Turn asked(Block.Media media, String question) {
    return new Turn(
        new TurnId(1),
        new Input(new Seq(1), List.of(media, new Block.Text(question))),
        List.of(),
        null);
  }

  /** The model called a tool and the tool returned the media; the model is asked what it saw. */
  private static Turn returned(Block.Media media, String question) {
    Exchange fetched =
        exchangeOf(
            new Seq(2),
            List.of(new Block.ToolCall(new CallId("call_fetch"), new ToolName("fetch"), "{}")),
            List.of(new ToolOutcome.Succeeded(new CallId("call_fetch"), List.of(media))));
    return new Turn(
        new TurnId(1),
        new Input(new Seq(1), List.of(new Block.Text(question))),
        List.of(fetched),
        null);
  }

  private static final ToolOffer FETCH =
      new ToolOffer(
          new ToolName("fetch"),
          "fetches the file",
          new JsonSchema("{\"type\":\"object\",\"properties\":{}}"));

  private static InferenceRequest mediaRequest(List<Turn> turns) {
    return asking(turns, List.of(FETCH));
  }

  private static String saidAbout(InferenceResult result) {
    assertThat(result)
        .as("the reply, whole: %s", result)
        .isInstanceOf(InferenceResult.Answer.class);
    return ((InferenceResult.Answer) result)
        .blocks().stream()
            .filter(Block.Text.class::isInstance)
            .map(block -> ((Block.Text) block).text())
            .collect(Collectors.joining());
  }

  @Test
  void an_image_in_the_input_is_read() {
    try (AnthropicInferenceProvider provider = provider()) {
      InferenceResult result =
          provider.infer(
              mediaRequest(
                  List.of(asked(nessyImage(), "What word is written in this image? One word."))));

      assertThat(saidAbout(result)).containsIgnoringCase("NESSY");
    }
  }

  @Test
  void a_pdf_in_the_input_is_read() {
    try (AnthropicInferenceProvider provider = provider()) {
      InferenceResult result =
          provider.infer(
              mediaRequest(
                  List.of(
                      asked(lochDocument(), "What word is written in this document? One word."))));

      assertThat(saidAbout(result)).containsIgnoringCase("LOCH");
    }
  }

  @Test
  void an_image_in_a_tool_result_is_read() {
    try (AnthropicInferenceProvider provider = provider()) {
      InferenceResult result =
          provider.infer(
              mediaRequest(
                  List.of(
                      returned(
                          nessyImage(),
                          "The file you fetched is above. What word is written in it? One word."))));

      assertThat(saidAbout(result)).containsIgnoringCase("NESSY");
    }
  }

  @Test
  void a_pdf_in_a_tool_result_is_read() {
    try (AnthropicInferenceProvider provider = provider()) {
      InferenceResult result =
          provider.infer(
              mediaRequest(
                  List.of(
                      returned(
                          lochDocument(),
                          "The file you fetched is above. What word is written in it? One word."))));

      assertThat(saidAbout(result)).containsIgnoringCase("LOCH");
    }
  }
}
