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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.ask;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.harness.Harnesses.Outcomes;
import org.jwcarman.nessy.harness.Harnesses.Ref;
import org.jwcarman.nessy.harness.Harnesses.Server;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceNarrator;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.Schema;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Agents that are asked, and what their asks come to. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AskHarnessTest {

  record Verdict(boolean fraud, String why, Optional<String> note) {}

  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final List<Server> servers = new ArrayList<>();
  private final List<CountDownLatch> gates = new ArrayList<>();
  private final Outcomes<String> outcomes = new Outcomes<>();

  @AfterEach
  void close() {
    gates.forEach(CountDownLatch::countDown);
    servers.forEach(Server::close);
  }

  private Server server() {
    var server = Harnesses.server();
    servers.add(server);
    return server;
  }

  private void stop(Server server) {
    servers.remove(server);
    server.close();
  }

  private CountDownLatch gate() {
    var gate = new CountDownLatch(1);
    gates.add(gate);
    return gate;
  }

  /** Answers with what the script says once the gate is open. */
  private static Function<InferenceContext, InferenceResult> held(
      CountDownLatch gate, Function<InferenceContext, InferenceResult> script) {
    return context -> {
      try {
        gate.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
      return script.apply(context);
    };
  }

  private static Function<InferenceContext, InferenceResult> saying(String text) {
    return _ -> Samples.answer(text);
  }

  private static String said(InferenceContext context) {
    return ((Block.Text) context.activeTurn().input().getFirst()).text();
  }

  private AskHarness<String, String, Ref> asked(Server server, ScriptedModel model) {
    return asked(server, model, settings -> {});
  }

  private AskHarness<String, String, Ref> asked(
      Server server, ScriptedModel model, Consumer<HarnessBuilder.Settings<String, Void>> more) {
    var settings =
        server
            .factory
            .harness(type.value())
            .input(String.class)
            .instructions("You answer.")
            .inference(model, OPTIONS);
    more.accept(settings);
    return settings.deliver(Ref.class, outcomes).build();
  }

  private AskHarness<String, String, Ref> asked(
      Server server, Function<InferenceContext, InferenceResult> script) {
    return asked(server, new ScriptedModel(script));
  }

  private static <O> O value(AskOutcome<O> outcome) {
    assertThat(outcome).isInstanceOf(AskOutcome.Answered.class);
    return ((AskOutcome.Answered<O>) outcome).value();
  }

  private static int count(String sql, Object... params) {
    return JdbcClient.create(Harnesses.anotherDataSource())
        .sql(sql)
        .params(params)
        .query(Integer.class)
        .single();
  }

  private int outcomesOwed() {
    return count("SELECT count(*) FROM nessy_owed WHERE agent_id = ?", agent.value());
  }

  @Test
  void an_owed_outcome_knows_the_input_it_came_with() {
    var first = gate();
    var second = gate();
    var harness =
        asked(
            server(),
            context ->
                held(said(context).equals("one") ? first : second, saying("fine")).apply(context));
    ask(harness, agent, "one");
    ask(harness, agent, "two");
    var waiting =
        JdbcClient.create(Harnesses.anotherDataSource())
            .sql("SELECT id FROM nessy_backlog WHERE agent_id = ?")
            .param(agent.value())
            .query(UUID.class)
            .single();

    first.countDown();

    await().atMost(LIMIT).untilAsserted(() -> assertThat(inputsOwed()).containsExactly(waiting));
    assertThat(waiting.version()).isEqualTo(7);
  }

  private List<UUID> inputsOwed() {
    return JdbcClient.create(Harnesses.anotherDataSource())
        .sql("SELECT input_id FROM nessy_owed WHERE agent_id = ?")
        .param(agent.value())
        .query(UUID.class)
        .list();
  }

  @Nested
  class An_answer {

    @Test
    void an_answer_is_delivered_with_its_stats() {
      var asked = ask(asked(server(), saying("fine")), agent, "well?");

      var outcome = outcomes.of(asked);

      assertThat(value(outcome)).isEqualTo("fine");
      assertThat(((AskOutcome.Answered<String>) outcome).stats().modelCalls()).isEqualTo(1);
    }

    @Test
    void asks_made_at_once_each_get_their_own_answer() {
      var gate = gate();
      var harness =
          asked(server(), held(gate, context -> Samples.answer("answer to " + said(context))));
      List<Ref> recipients = new ArrayList<>();
      for (int i = 0; i < 10; i++) {
        recipients.add(ask(harness, agent, "question " + i));
      }
      gate.countDown();

      for (int i = 0; i < 10; i++) {
        assertThat(value(outcomes.of(recipients.get(i)))).isEqualTo("answer to question " + i);
      }
    }

    @Test
    void a_refusal_and_a_failure_are_told_apart() {
      var harness =
          asked(
              server(),
              context ->
                  said(context).equals("refuse")
                      ? Samples.refusal()
                      : Samples.failure(InferenceResult.Failure.Kind.PERMANENT));

      var refused = outcomes.of(ask(harness, agent, "refuse"));
      var failed = outcomes.of(ask(harness, agent, "fail"));

      assertThat(refused)
          .isInstanceOfSatisfying(
              AskOutcome.Refused.class, it -> assertThat(it.category()).isEqualTo("no"));
      assertThat(failed)
          .isInstanceOfSatisfying(
              AskOutcome.Failed.class,
              it -> assertThat(it.reason()).isEqualTo("the vendor is down"));
    }

    @Test
    void a_callback_that_keeps_failing_does_not_hold_up_the_answer() {
      var harness =
          asked(
              server(),
              new ScriptedModel(saying("fine")),
              settings ->
                  settings.whenTurnEnds((_, _) -> {
                    throw new IllegalStateException("the callback is broken");
                  }));

      var asked = ask(harness, agent, "well?");

      assertThat(value(outcomes.of(asked))).isEqualTo("fine");
    }

    @Test
    void the_outcome_is_delivered_by_the_next_run_of_the_application() {
      var first = Harnesses.unstartedServer();
      servers.add(first);
      var asked = ask(asked(first, saying("fine")), agent, "well?");
      stop(first);

      asked(server(), saying("fine"));

      assertThat(value(outcomes.of(asked))).isEqualTo("fine");
    }

    @Test
    void a_server_that_did_not_ask_can_deliver_the_outcome() {
      var quiet = Harnesses.unstartedServer();
      servers.add(quiet);
      var asking = asked(quiet, saying("fine"));
      asked(server(), saying("fine"));

      var asked = ask(asking, agent, "well?");

      assertThat(value(outcomes.of(asked))).isEqualTo("fine");
    }
  }

  @Nested
  class A_transaction {

    @Test
    void an_ask_that_rolls_back_leaves_nothing() {
      var harness = asked(server(), saying("fine"));

      Harnesses.transactions()
          .executeWithoutResult(status -> {
            ask(harness, agent, "well?");
            assertThat(
                    JdbcClient.create(Harnesses.dataSource())
                        .sql("SELECT count(*) FROM nessy_owed WHERE agent_id = ?")
                        .param(agent.value())
                        .query(Integer.class)
                        .single())
                .isEqualTo(1);
            status.setRollbackOnly();
          });

      assertThat(Harnesses.rowsWaiting(agent)).isZero();
      assertThat(outcomesOwed()).isZero();
      assertThat(Harnesses.openTasks(agent)).isZero();
    }
  }

  @Nested
  class An_agent_that_is_told {

    @Test
    void a_told_agent_owes_nothing() {
      var database = JdbcClient.create(Harnesses.dataSource());
      recordTasks(database);
      try {
        var server = server();
        var turns = new Turns();
        var told =
            server
                .factory
                .harness(type.value())
                .input(String.class)
                .instructions("You listen.")
                .inference(new ScriptedModel(saying("ok")), OPTIONS)
                .whenTurnEnds(turns)
                .build();

        told.tell(agent, "hello");
        turns.atLeast(1);
        await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);

        assertThat(outcomesOwed()).isZero();
        assertThat(tasksSeen("report-turn")).isEqualTo(1);
      } finally {
        database.sql("DROP TRIGGER test_record_task ON pawl_task").update();
      }
    }

    /** Pawl removes a task that is done, so each is noted as it is written. */
    private void recordTasks(JdbcClient database) {
      database
          .sql(
              "CREATE TABLE IF NOT EXISTS test_task (instance_id TEXT NOT NULL,"
                  + " body BYTEA NOT NULL)")
          .update();
      database
          .sql(
              """
              CREATE OR REPLACE FUNCTION test_record_task() RETURNS trigger LANGUAGE plpgsql AS
              'BEGIN INSERT INTO test_task VALUES (NEW.instance_id, NEW.body); RETURN NEW; END'
              """)
          .update();
      database
          .sql(
              "CREATE TRIGGER test_record_task AFTER INSERT ON pawl_task"
                  + " FOR EACH ROW EXECUTE FUNCTION test_record_task()")
          .update();
    }

    private int tasksSeen(String name) {
      return count(
          "SELECT count(*) FROM test_task WHERE instance_id = ?"
              + " AND position(convert_to(?, 'UTF8') IN body) > 0",
          agent.value().toString(),
          name);
    }
  }

  @Nested
  class Making_a_harness {

    @Test
    void an_answer_of_a_type_with_no_value_is_refused() {
      var builder =
          server()
              .factory
              .harness(type.value())
              .input(String.class)
              .instructions("You answer.")
              .inference(new ScriptedModel(saying("fine")), OPTIONS)
              .answer(Void.class)
              .deliver(Ref.class, (to, outcome) -> {});

      assertThatThrownBy(builder::build).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Nested
  class A_typed_answer {

    private static final String FITS = "{\"fraud\":true,\"why\":\"twice\",\"note\":null}";

    private final Verdict verdict = new Verdict(true, "twice", Optional.empty());

    private final Outcomes<Verdict> verdicts = new Outcomes<>();

    private HarnessBuilder.Finish<AskHarness<String, Verdict, Ref>> judging(
        HarnessFactory factory,
        InferenceProvider model,
        Consumer<HarnessBuilder.Settings<String, Void>> more) {
      var settings =
          factory
              .harness(type.value())
              .input(String.class)
              .instructions("You judge.")
              .inference(model, OPTIONS);
      more.accept(settings);
      return settings.answer(Verdict.class).deliver(Ref.class, verdicts);
    }

    private AskHarness<String, Verdict, Ref> judged(
        ScriptedModel model, Consumer<HarnessBuilder.Settings<String, Void>> more) {
      return judging(server().factory, model, more).build();
    }

    private AskHarness<String, Verdict, Ref> judged(ScriptedModel model) {
      return judged(model, settings -> {});
    }

    private Optional<Schema> verdictSchema() {
      return Optional.of(JsonShape.of(Verdict.class).schema());
    }

    @Test
    void a_model_that_will_not_take_the_schema_refuses_the_harness() {
      var factory = server().factory;
      var model =
          new InferenceProvider() {
            @Override
            public String vendor() {
              return "plain";
            }

            @Override
            public void validate(InferenceOptions options) {
              if (options.answerSchema().isPresent()) {
                throw new IllegalArgumentException("no schemas here");
              }
            }

            @Override
            public InferenceResult infer(InferenceContext context, InferenceOptions options) {
              throw new UnsupportedOperationException();
            }

            @Override
            public InferenceResult infer(
                InferenceContext context, InferenceOptions options, InferenceNarrator narrator) {
              throw new UnsupportedOperationException();
            }
          };
      var plain = judging(factory, model, settings -> {});

      assertThatThrownBy(plain::build)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("no schemas here");
    }

    @Test
    void a_typed_answer_comes_back() {
      var model = new ScriptedModel(saying(FITS));

      var outcome = verdicts.of(ask(judged(model), agent, "well?"));

      assertThat(value(outcome)).isEqualTo(verdict);
      assertThat(model.asked)
          .isNotEmpty()
          .allSatisfy(options -> assertThat(options.answerSchema()).isEqualTo(verdictSchema()));
    }

    @Test
    void plain_text_is_asked_for_without_a_schema() {
      var model = new ScriptedModel(saying("fine"));

      outcomes.of(ask(asked(server(), model), agent, "well?"));

      assertThat(model.asked)
          .isNotEmpty()
          .allSatisfy(options -> assertThat(options.answerSchema()).isEmpty());
    }

    @Test
    void an_answer_that_does_not_fit_is_failed_and_not_asked_for_again() {
      var model = new ScriptedModel(saying("{\"fraud\":true}"));
      var asked = ask(judged(model), agent, "well?");

      var outcome = verdicts.of(asked);

      assertThat(outcome)
          .isInstanceOfSatisfying(
              AskOutcome.Failed.class,
              failed -> {
                assertThat(failed.reason()).startsWith("the answer did not fit: ").contains("why");
                assertThat(failed.stats().modelCalls()).isEqualTo(1);
              });
      await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);
      assertThat(verdicts.all).hasSize(1);
      assertThat(model.shown).hasSize(1);
    }

    @Test
    void the_schema_is_given_with_tools_too() {
      var calls = new AtomicBoolean();
      var model =
          new ScriptedModel(context -> {
            if (calls.compareAndSet(false, true)) {
              return Samples.calls(Harnesses.call("a", "read"));
            }
            return Samples.answer(FITS);
          });
      var harness =
          judged(model, settings -> settings.tools(Harnesses.echo("read"), Approver.allow()));

      var outcome = verdicts.of(ask(harness, agent, "well?"));

      assertThat(value(outcome)).isEqualTo(verdict);
      assertThat(model.asked)
          .hasSize(2)
          .allSatisfy(options -> assertThat(options.answerSchema()).isEqualTo(verdictSchema()));
    }
  }
}
