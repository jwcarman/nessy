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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.ask;
import static org.jwcarman.nessy.harness.Harnesses.call;
import static org.jwcarman.nessy.harness.Harnesses.callingThenAnswering;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.BacklogPolicy;
import org.jwcarman.nessy.api.TellOutcome;
import org.jwcarman.nessy.api.Trajectory;
import org.jwcarman.nessy.api.TurnDecision;
import org.jwcarman.nessy.api.TurnPolicy;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.harness.Harnesses.Outcomes;
import org.jwcarman.nessy.harness.Harnesses.Ref;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceResult;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/** What is left in the database of the path each turn took. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class TrajectoryTest {

  record Check(String order) {}

  /** A row, as far as these tests look. */
  private record Row(
      String json,
      String hash,
      int version,
      String outcome,
      int rounds,
      int calls,
      String label,
      boolean novel) {}

  private final HarnessFactory factory = Harnesses.factory();
  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();

  @AfterEach
  void close() {
    factory.close();
  }

  private static List<Row> rows(AgentType of) {
    return JdbcClient.create(Harnesses.dataSource())
        .sql(
            "SELECT t.*, t.trajectory::text AS json FROM nessy_agent_turn t"
                + " WHERE agent_type = ? ORDER BY agent_id, turn_id")
        .param(of.value())
        .query((row, n) ->
            new Row(
                row.getString("json"),
                row.getString("trajectory_hash"),
                row.getInt("trajectory_version"),
                row.getString("outcome"),
                row.getInt("round_count"),
                row.getInt("tool_call_count"),
                row.getString("label"),
                row.getBoolean("novel")))
        .list();
  }

  /** The rows of a type, once it has this many. */
  private static List<Row> awaitRows(AgentType of, int count) {
    await().atMost(LIMIT).until(() -> rows(of).size() >= count);
    return rows(of);
  }

  private static ScriptedModel calling(String tool) {
    return new ScriptedModel(callingThenAnswering(call("a", tool)));
  }

  private static ScriptedModel answering() {
    return new ScriptedModel(_ -> Samples.answer("done"));
  }

  @Test
  void every_turn_leaves_a_row_with_nothing_set_up() {
    var told = Harnesses.freshType();
    var asked = Harnesses.freshType();
    var child = Harnesses.freshType();
    var checker =
        factory
            .harness(child.value())
            .input(Check.class)
            .instructions("You check.")
            .inference(answering(), OPTIONS)
            .answer(String.class)
            .subagent("check_fraud", "Checks an order.")
            .build();
    var outcomes = new Outcomes<String>();
    var asking =
        factory
            .harness(asked.value())
            .input(String.class)
            .instructions("You handle returns.")
            .inference(
                new ScriptedModel(
                    callingThenAnswering(
                        new Block.ToolCall("s", "check_fraud", "{\"order\":\"A1\"}"))),
                OPTIONS)
            .tool(checker, Approver.allow())
            .deliver(Ref.class, outcomes)
            .build();
    var telling =
        factory
            .harness(told.value())
            .input(String.class)
            .instructions("You take notes.")
            .inference(answering(), OPTIONS)
            .build();

    telling.tell(agent, "note");
    ask(asking, AgentId.random(), "return");

    assertThat(awaitRows(told, 1))
        .extracting(Row::outcome, Row::rounds, Row::calls, Row::label, Row::novel)
        .containsExactly(tuple("ANSWERED", 0, 0, "String", true));
    assertThat(awaitRows(asked, 1))
        .extracting(Row::outcome, Row::rounds, Row::calls)
        .containsExactly(tuple("ANSWERED", 1, 1));
    assertThat(awaitRows(child, 1))
        .extracting(Row::outcome, Row::label)
        .containsExactly(tuple("ANSWERED", "Check"));
  }

  @Test
  void a_row_has_the_label_of_its_input() {
    factory
        .harness(type.value())
        .input(Check.class)
        .instructions("You check.")
        .inference(answering(), OPTIONS)
        .inputLabel(check -> "check:" + check.order())
        .build()
        .tell(agent, new Check("A1"));

    assertThat(awaitRows(type, 1)).extracting(Row::label).containsExactly("check:A1");
  }

  @Test
  void inputs_that_were_merged_have_the_label_of_the_merged_one() {
    var gate = new CountDownLatch(1);
    var model =
        new ScriptedModel(_ -> {
          pass(gate);
          return Samples.answer("done");
        });
    var harness =
        factory
            .harness(type.value())
            .input(Check.class)
            .instructions("You check.")
            .inference(model, OPTIONS)
            .inputLabel(Check::order)
            .backlogPolicy(
                BacklogPolicy.mergeBy(
                    check -> "all", (a, b) -> new Check(a.order() + "+" + b.order())))
            .build();
    harness.tell(agent, new Check("one"));
    await().atMost(LIMIT).until(() -> !model.shown.isEmpty());
    harness.tell(agent, new Check("two"));
    harness.tell(agent, new Check("three"));

    gate.countDown();

    assertThat(awaitRows(type, 2)).extracting(Row::label).containsExactly("one", "two+three");
  }

  @Test
  void the_row_and_the_event_say_the_same() {
    List<Trajectory> heard = new CopyOnWriteArrayList<>();
    factory
        .harness(type.value())
        .input(String.class)
        .instructions("You pay bills.")
        .inference(calling("pay"), OPTIONS)
        .tool(Harnesses.echo("pay"), Approver.allow())
        .listener((_, event) -> {
          if (event instanceof TurnEvent.TurnEnded ended) {
            heard.add(ended.trajectory());
          }
        })
        .build()
        .tell(agent, "pay it");

    var row = awaitRows(type, 1).getFirst();
    await().atMost(LIMIT).until(() -> !heard.isEmpty());

    var said = heard.getFirst();
    assertThat(row.hash()).isEqualTo(said.fingerprint().hash());
    assertThat(row.version()).isEqualTo(said.fingerprint().version());
    assertThat(row.outcome()).isEqualTo(said.outcome().name());
    assertThat(row.rounds()).isEqualTo(said.rounds().size());
    var json = JsonMapper.shared().readTree(row.json());
    assertThat(json.get("outcome").asString()).isEqualTo(said.outcome().name());
    assertThat(json.get("rounds")).hasSize(1);
    var written = json.get("rounds").get(0).get(0);
    var call = said.rounds().getFirst().calls().getFirst();
    assertThat(written.get("tool").asString()).isEqualTo(call.tool().value());
    assertThat(written.get("outcome").asString()).isEqualTo(call.outcome().name());
  }

  @Test
  void every_way_a_turn_ends_leaves_a_row() {
    TurnPolicy stops = (stats, now) -> new TurnDecision.FailTurn("enough");
    var usual = TurnPolicy.calls(20, 25);

    assertThat(endingOf(new ScriptedModel(_ -> Samples.refusal()), usual)).isEqualTo("REFUSED");
    assertThat(
            endingOf(
                new ScriptedModel(_ -> Samples.failure(InferenceResult.Failure.Kind.PERMANENT)),
                usual))
        .isEqualTo("FAILED");
    assertThat(
            endingOf(
                new ScriptedModel(_ ->
                    new InferenceResult.Truncated(List.of(new Block.Text("so f")), Samples.USAGE)),
                usual))
        .isEqualTo("TRUNCATED");
    assertThat(endingOf(calling("pay"), stops)).isEqualTo("STOPPED");
  }

  private String endingOf(ScriptedModel model, TurnPolicy policy) {
    var of = Harnesses.freshType();
    factory
        .harness(of.value())
        .input(String.class)
        .instructions("You pay bills.")
        .inference(model, OPTIONS)
        .tool(Harnesses.echo("pay"), Approver.allow())
        .turnPolicy(policy)
        .build()
        .tell(AgentId.random(), "pay it");
    return awaitRows(of, 1).getFirst().outcome();
  }

  @Test
  void an_input_that_cannot_be_used_leaves_a_row() {
    var gate = new CountDownLatch(1);
    // The input is rendered when it is asked, and again when its turn starts, which is when
    // this one cannot be used.
    var rendered = new AtomicInteger();
    InputRenderer<String> renderer =
        input -> {
          if (input.equals("two") && rendered.incrementAndGet() > 1) {
            throw new IllegalStateException("cannot");
          }
          return List.of(new Block.Text(input));
        };
    var harness =
        factory
            .harness(type.value())
            .input(String.class, renderer)
            .instructions("You answer.")
            .inference(
                new ScriptedModel(_ -> {
                  pass(gate);
                  return Samples.answer("done");
                }),
                OPTIONS)
            .deliver(Ref.class, new Outcomes<String>())
            .build();
    ask(harness, agent, "one");
    // Waits for the turn of the first, and is looked at only once that is over.
    ask(harness, agent, "two");

    gate.countDown();

    assertThat(awaitRows(type, 2))
        .extracting(Row::outcome, Row::rounds, Row::calls)
        .containsExactly(tuple("ANSWERED", 0, 0), tuple("FAILED", 0, 0));
    // The end of the second is recorded as a failed call, so it counts one, as the first does.
    assertThat(
            JdbcClient.create(Harnesses.dataSource())
                .sql(
                    "SELECT inference_call_count FROM nessy_agent_turn"
                        + " WHERE agent_type = ? ORDER BY turn_id")
                .param(type.value())
                .query(Integer.class)
                .list())
        .containsExactly(1, 1);
  }

  /** Renders what is sent, and fails when its turn begins. */
  private static InputRenderer<String> failingLater() {
    var rendered = new AtomicInteger();
    return input -> {
      if (rendered.incrementAndGet() > 1) {
        throw new IllegalStateException("cannot");
      }
      return List.of(new Block.Text(input));
    };
  }

  @Test
  void a_told_input_that_cannot_be_rendered_ends_its_turn_as_failed() {
    var harness =
        factory
            .harness(type.value())
            .input(String.class, failingLater())
            .instructions("You listen.")
            .inference(answering(), OPTIONS)
            .build();

    assertThat(harness.tell(agent, "one")).isEqualTo(new TellOutcome.Accepted());

    assertThat(awaitRows(type, 1)).extracting(Row::outcome).containsExactly("FAILED");
  }

  @Test
  void an_asked_input_that_cannot_be_rendered_ends_its_turn_as_failed() {
    var outcomes = new Outcomes<String>();
    var harness =
        factory
            .harness(type.value())
            .input(String.class, failingLater())
            .instructions("You answer.")
            .inference(answering(), OPTIONS)
            .deliver(Ref.class, outcomes)
            .build();

    var recipient = ask(harness, agent, "one");

    assertThat(outcomes.of(recipient)).isInstanceOf(AskOutcome.Failed.class);
    assertThat(awaitRows(type, 1)).extracting(Row::outcome).containsExactly("FAILED");
  }

  private static void pass(CountDownLatch gate) {
    try {
      if (!gate.await(LIMIT.toSeconds(), TimeUnit.SECONDS)) {
        throw new IllegalStateException("never let go");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }
}
