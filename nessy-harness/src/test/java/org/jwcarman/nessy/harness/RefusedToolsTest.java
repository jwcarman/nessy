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
package org.jwcarman.nessy.harness;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.call;
import static org.jwcarman.nessy.harness.Harnesses.echo;

import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.stream.IntStream;
import javax.crypto.KeyGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.BoundCodecFactory;
import org.jwcarman.codec.crypto.EnvelopeCodec;
import org.jwcarman.codec.crypto.JceDataKeyProvider;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.InferenceResult.Failure.Kind;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;
import org.springframework.jdbc.core.simple.JdbcClient;

/** What the model is told of the tools that ran in refused turns. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class RefusedToolsTest {

  private static final String HEADER =
      "You no longer see some earlier messages, because a request with them in it was refused or failed."
          + " While working on them you called these tools, oldest first. What they did still"
          + " stands:";

  private static final String INPUT = "SECRET-input";
  private static final String ARGUMENT = "SECRET-argument";
  private static final String OUTPUT = "SECRET-result";
  private static final String REASON = "SECRET-reason";

  private final HarnessFactory factory = Harnesses.factory();
  private final Harnesses.Turns turns = new Harnesses.Turns();
  private final AgentId agent = AgentId.random();
  private final AgentType type = Harnesses.freshType();

  /**
   * Does what the input says. The first word is how the turn ends once the rounds are done: {@code
   * refuse}, {@code fail}, {@code give-up} or {@code answer}. Each word after it is one round,
   * which calls the tools it names, joined by commas.
   */
  private final ScriptedModel model = new ScriptedModel(RefusedToolsTest::scripted);

  @AfterEach
  void close() {
    factory.close();
  }

  private static InferenceResult scripted(InferenceContext context) {
    var said = ((Block.Text) context.activeTurn().input().getFirst()).text();
    var words = said.split(" ");
    int done = context.activeTurn().exchanges().size();
    if (done + 2 < words.length) {
      var names = words[done + 2].split(",");
      return Samples.calls(
          IntStream.range(0, names.length)
              .mapToObj(i ->
                  new Block.ToolCall(
                      "c" + done + "-" + i,
                      names[i].replace('~', ' '),
                      "{\"to\":\"" + ARGUMENT + "\"}"))
              .toArray(Block.ToolCall[]::new));
    }
    return switch (words[0]) {
      case "refuse" -> Samples.refusal();
      case "fail" -> Samples.failure(Kind.PERMANENT);
      case "give-up" -> Samples.failure(Kind.TRANSIENT);
      default -> Samples.answer("done");
    };
  }

  /** An input for {@link #scripted}: how the turn ends, then its rounds. */
  private static String turn(String ending, String... rounds) {
    var words = new ArrayList<>(List.of(ending, INPUT));
    words.addAll(Arrays.asList(rounds));
    return String.join(" ", words);
  }

  private HarnessBuilder.Settings<String, Void> settings() {
    return factory
        .harness(type.value())
        .input(String.class)
        .instructions("You help.")
        .inference(model, OPTIONS)
        .listener(turns.of(factory, type))
        .tool(echo("send_email"), Approver.allow())
        .tool(echo("days_until"), Approver.allow());
  }

  private void takeATurn(TellHarness<String> harness, String input) {
    var before = turns.heard.size();
    harness.tell(agent, input);
    turns.atLeast(before + 1);
  }

  private InferenceContext last() {
    return model.shown.getLast();
  }

  private static Section told(String... lines) {
    return new Section("refused-turns", HEADER + "\n" + String.join("\n", lines));
  }

  private static BiFunction<AgentId, Turn, String> saying(String text) {
    return (_, _) -> text;
  }

  @Nested
  class A_tool_of_a_refused_turn {

    @Test
    void is_named_with_how_it_came_out_and_nothing_else_of_the_turn_is_shown() {
      var ran = new AtomicInteger();
      var send =
          Harnesses.tool(
              "send_email",
              call -> {
                ran.incrementAndGet();
                return ToolResult.of(call, OUTPUT);
              });
      var harness =
          factory
              .harness(type.value())
              .input(String.class)
              .instructions("You help.")
              .inference(model, OPTIONS)
              .listener(turns.of(factory, type))
              .tool(send, Approver.allow())
              .build();

      takeATurn(harness, turn("refuse", "send_email"));
      takeATurn(harness, "answer next");

      assertThat(last().state()).containsExactly(told("- send_email: succeeded"));
      assertThat(last().history()).isEmpty();
      assertThat(last().toString()).doesNotContain(INPUT, ARGUMENT, OUTPUT);
      assertThat(ran).hasValue(1);
    }

    @Test
    void that_was_denied_or_failed_is_said_to_be_and_no_reason_is_given() {
      Approver no = request -> Awaited.ready(ApprovalResult.denied(REASON));
      var broken =
          Harnesses.tool(
              "days_until",
              call -> new ToolResult(call.id(), List.of(new Block.Text(REASON)), true));
      var harness =
          factory
              .harness(type.value())
              .input(String.class)
              .instructions("You help.")
              .inference(model, OPTIONS)
              .listener(turns.of(factory, type))
              .tool(echo("send_email"), no)
              .tool(broken, Approver.allow())
              .build();

      takeATurn(harness, turn("refuse", "send_email", "days_until"));
      takeATurn(harness, "answer next");

      assertThat(last().state())
          .containsExactly(told("- send_email: denied", "- days_until: failed"));
      assertThat(last().toString()).doesNotContain(INPUT, ARGUMENT, REASON);
    }

    @Test
    void that_may_have_been_done_is_not_said_to_have_failed() {
      var harness =
          factory
              .harness(type.value())
              .input(String.class)
              .instructions("You help.")
              .inference(model, OPTIONS)
              .listener(turns.of(factory, type))
              .tool(Harnesses.tool("send_email", _ -> null), Approver.allow())
              .build();

      takeATurn(harness, turn("refuse", "send_email"));
      takeATurn(harness, "answer next");

      assertThat(last().state())
          .containsExactly(told("- send_email: nobody knows whether it was done"));
    }

    @Test
    void comes_after_what_is_known_and_before_what_the_application_says() {
      var harness =
          factory
              .harness(type.value())
              .input(String.class)
              .facts(
                  ReturnFact.class,
                  facts ->
                      facts
                          .fromInput((input, context) ->
                              context.establish(new ReturnFact.ReasonGiven("broken")))
                          .shownAs(KnowledgeRenderer.eachFact(Object::toString)))
              .instructions("You help.")
              .inference(model, OPTIONS)
              .listener(turns.of(factory, type))
              .tool(echo("send_email"), Approver.allow())
              .state("account", saying("open"))
              .build();

      takeATurn(harness, turn("refuse", "send_email"));
      takeATurn(harness, "answer next");

      assertThat(last().state())
          .extracting(Section::kind)
          .containsExactly("knowledge", "refused-turns", "account");
    }

    @Test
    void whose_name_the_model_made_up_in_a_form_no_vendor_takes_is_left_out() {
      var harness = settings().build();

      takeATurn(harness, turn("refuse", "no~such~tool"));
      takeATurn(harness, "answer next");
      assertThat(last().state()).isEmpty();

      takeATurn(harness, turn("refuse", "no~such~tool,send_email"));
      takeATurn(harness, "answer next");

      assertThat(last().state()).containsExactly(told("- send_email: succeeded"));
    }
  }

  @Nested
  class Only_refused_turns {

    @Test
    void add_to_it_and_not_one_refused_before_any_tool_was_called() {
      var harness = settings().build();

      takeATurn(harness, turn("refuse"));
      takeATurn(harness, "answer next");
      assertThat(last().state()).isEmpty();

      takeATurn(harness, turn("refuse", "days_until"));
      takeATurn(harness, "answer next");

      assertThat(last().state()).containsExactly(told("- days_until: succeeded"));
    }

    @Test
    void and_those_that_failed_for_good_add_to_it_and_not_one_that_may_work_again() {
      var harness = settings().build();

      takeATurn(harness, turn("give-up", "send_email"));
      takeATurn(harness, "answer next");
      assertThat(last().state()).isEmpty();
      assertThat(last().history()).hasSize(1);

      takeATurn(harness, turn("fail", "days_until"));
      takeATurn(harness, "answer next");

      assertThat(last().state()).containsExactly(told("- days_until: succeeded"));
      assertThat(last().history()).hasSize(2);
    }
  }

  @Nested
  class The_newest_ten_calls {

    private final List<String> names =
        IntStream.rangeClosed(1, 11).mapToObj(i -> "tool_" + i).toList();

    private TellHarness<String> harness() {
      var settings = settings();
      names.forEach(name -> settings.tool(echo(name), Approver.allow()));
      return settings.build();
    }

    private String[] linesFrom(int first, int last) {
      return IntStream.rangeClosed(first, last)
          .mapToObj(i -> "- tool_" + i + ": succeeded")
          .toArray(String[]::new);
    }

    @Test
    void are_all_named_when_there_are_no_more() {
      var harness = harness();

      takeATurn(harness, turn("refuse", String.join(",", names.subList(0, 10))));
      takeATurn(harness, "answer next");

      assertThat(last().state()).containsExactly(told(linesFrom(1, 10)));
    }

    @Test
    void are_named_and_it_is_said_that_there_were_earlier_ones() {
      var harness = harness();

      takeATurn(harness, turn("refuse", String.join(",", names.subList(0, 6))));
      takeATurn(harness, turn("refuse", String.join(",", names.subList(6, 11))));
      takeATurn(harness, "answer next");

      var lines = new ArrayList<>(Arrays.asList(linesFrom(2, 11)));
      lines.add("There were earlier ones too.");
      assertThat(last().state()).containsExactly(told(lines.toArray(String[]::new)));
    }
  }

  @Nested
  class In_the_turns_that_follow {

    @Test
    void each_call_of_a_turn_begins_as_the_one_before() {
      var harness = settings().build();
      takeATurn(harness, turn("refuse", "send_email"));
      var from = model.shown.size();

      takeATurn(harness, "answer next send_email days_until");

      var calls = model.shown.subList(from, model.shown.size());
      assertThat(calls).hasSize(3);
      assertThat(calls.getFirst().state()).containsExactly(told("- send_email: succeeded"));
      for (int i = 1; i < calls.size(); i++) {
        var before = calls.get(i - 1);
        var after = calls.get(i);
        assertThat(after.instructions()).isEqualTo(before.instructions());
        assertThat(after.tools()).isEqualTo(before.tools());
        assertThat(after.summaries()).isEqualTo(before.summaries());
        assertThat(after.history()).isEqualTo(before.history());
        assertThat(after.state()).isEqualTo(before.state());
        assertThat(after.memory()).isEqualTo(before.memory());
        assertThat(after.activeTurn().input()).isEqualTo(before.activeTurn().input());
        assertThat(after.activeTurn().ambient()).isEqualTo(before.activeTurn().ambient());
        assertThat(after.activeTurn().exchanges()).hasSize(i);
        assertThat(after.activeTurn().exchanges().subList(0, i - 1))
            .isEqualTo(before.activeTurn().exchanges());
      }
    }

    @Test
    void it_is_still_said_and_the_history_holds_no_refused_turn() {
      var harness = settings().build();
      takeATurn(harness, turn("refuse", "send_email"));
      takeATurn(harness, "answer second");

      takeATurn(harness, "answer third");

      assertThat(last().state()).containsExactly(told("- send_email: succeeded"));
      assertThat(last().history())
          .singleElement()
          .satisfies(
              shown -> assertThat(shown.input()).containsExactly(new Block.Text("answer second")));
    }
  }

  @Test
  void its_name_is_the_harness_s_own_in_the_state() {
    var own = settings().state("refused-turns", saying("a"));
    var featured = settings().feature(config -> config.state("refused-turns", saying("a")));

    assertThatThrownBy(own::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("the harness uses the name refused-turns in state");
    assertThatThrownBy(featured::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("refused-turns");
  }

  @Test
  void what_is_said_is_in_no_table_in_the_clear_when_encrypted() {
    var harness = settings().encryption(envelope()).build();

    takeATurn(harness, turn("refuse", "send_email"));
    takeATurn(harness, "answer next days_until");

    // The second call of the turn read the section back out of the record of the first.
    assertThat(last().activeTurn().exchanges()).hasSize(1);
    assertThat(last().state()).containsExactly(told("- send_email: succeeded"));
    assertThat(columnsHolding("You no longer see some earlier messages")).isEmpty();
  }

  /** The columns, of all that hold bytes, in which some row of any agent holds the text. */
  private static List<String> columnsHolding(String text) {
    var jdbc = JdbcClient.create(Harnesses.dataSource());
    var columns =
        jdbc.sql(
                """
                SELECT table_name || '.' || column_name FROM information_schema.columns
                WHERE data_type = 'bytea' AND table_schema = current_schema()
                  AND (table_name LIKE 'nessy%' OR table_name LIKE 'pawl%')
                """)
            .query(String.class)
            .list();
    assertThat(columns).contains("nessy_content.body");
    return columns.stream()
        .filter(column -> {
          var at = column.split("\\.");
          return jdbc.sql(
                      "SELECT count(*) FROM " + at[0] + " WHERE position(? IN " + at[1] + ") > 0")
                  .param(text.getBytes(UTF_8))
                  .query(Integer.class)
                  .single()
              > 0;
        })
        .toList();
  }

  private static BoundCodecFactory<Saved, byte[]> envelope() {
    try {
      var generator = KeyGenerator.getInstance("AES");
      generator.init(256);
      var keys = new JceDataKeyProvider("test", Map.of("test", generator.generateKey()));
      return EnvelopeCodec.builder(keys).buildBoundFactory(Saved::toBytes);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
