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
import static org.jwcarman.nessy.harness.Harnesses.QUICK;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.TurnStats;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.harness.Harnesses.Server;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceNarrator;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.Schema;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Agents that are asked, and the slots their answers come back in. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AskHarnessTest {

  record Verdict(boolean fraud, String why, Optional<String> note) {}

  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final List<Server> servers = new ArrayList<>();
  private final List<CountDownLatch> gates = new ArrayList<>();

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

  private AskHarness<String, String> asked(Server server, ScriptedModel model) {
    return asked(server, model, Customizer.withDefaults());
  }

  private AskHarness<String, String> asked(
      Server server, ScriptedModel model, Customizer<HarnessConfig<String, Void>> more) {
    return server.factory.createAsk(
        type,
        String.class,
        String.class,
        config -> {
          config.instructions("You answer.").inference(model, OPTIONS);
          more.customize(config);
        });
  }

  private AskHarness<String, String> asked(
      Server server, Function<InferenceContext, InferenceResult> script) {
    return asked(server, new ScriptedModel(script));
  }

  private static <O> AskOutcome<O> get(PendingAnswer<O> pending) {
    try {
      return pending.await(LIMIT).orElseThrow();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static <O> Optional<AskOutcome<O>> waitFor(PendingAnswer<O> pending, Duration limit) {
    try {
      return pending.await(limit);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static <O> O value(AskOutcome<O> outcome) {
    assertThat(outcome).isInstanceOf(AskOutcome.Answered.class);
    return ((AskOutcome.Answered<O>) outcome).value();
  }

  private static <O> List<AskOutcome<O>> listening(PendingAnswer<O> pending) {
    List<AskOutcome<O>> heard = new CopyOnWriteArrayList<>();
    pending.whenAnswered(heard::add);
    return heard;
  }

  private static <O> void awaitHearing(List<AskOutcome<O>> heard) {
    await().atMost(LIMIT).until(() -> !heard.isEmpty());
  }

  private static int count(String sql, Object... params) {
    return JdbcClient.create(Harnesses.anotherDataSource())
        .sql(sql)
        .params(params)
        .query(Integer.class)
        .single();
  }

  private int mailboxes() {
    return mailboxes(JdbcClient.create(Harnesses.dataSource()));
  }

  private int mailboxes(JdbcClient database) {
    return database
        .sql("SELECT count(*) FROM substrate_mailbox WHERE key LIKE ?")
        .param("%nessy-answer/" + type.value() + "/%")
        .query(Integer.class)
        .single();
  }

  private int slotsOwed() {
    return count("SELECT count(*) FROM nessy_asked WHERE agent_id = ?", agent.value());
  }

  @Nested
  class An_answer {

    @Test
    void an_answer_comes_back_and_can_be_read_again() {
      var pending = asked(server(), saying("fine")).ask(agent, "well?");

      var first = get(pending);
      var again = get(pending);

      assertThat(value(first)).isEqualTo("fine");
      assertThat(((AskOutcome.Answered<String>) first).stats().modelCalls()).isEqualTo(1);
      assertThat(again).isEqualTo(first);
    }

    @Test
    void a_wait_that_runs_out_can_be_repeated() throws InterruptedException {
      var gate = gate();
      var model = new ScriptedModel(held(gate, saying("fine")));
      var pending = asked(server(), model).ask(agent, "well?");

      var early = pending.await(Duration.ofMillis(300));
      gate.countDown();

      assertThat(early).isEmpty();
      assertThat(value(get(pending))).isEqualTo("fine");
      assertThat(model.shown).hasSize(1);
    }

    @Test
    void an_answer_that_is_there_is_found_without_waiting() throws InterruptedException {
      var pending = asked(server(), saying("fine")).ask(agent, "well?");
      var waited = get(pending);

      var at_once = pending.await(Duration.ZERO);

      assertThat(at_once).contains(waited);
    }

    @Test
    void asks_made_at_once_each_get_their_own_answer() {
      var gate = gate();
      var harness =
          asked(server(), held(gate, context -> Samples.answer("answer to " + said(context))));
      List<PendingAnswer<String>> pending = new ArrayList<>();
      for (int i = 0; i < 10; i++) {
        pending.add(harness.ask(agent, "question " + i));
      }
      gate.countDown();

      for (int i = 0; i < 10; i++) {
        assertThat(value(get(pending.get(i)))).isEqualTo("answer to question " + i);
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

      var refused = get(harness.ask(agent, "refuse"));
      var failed = get(harness.ask(agent, "fail"));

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
              config ->
                  config.whenTurnEnds((_, _) -> {
                    throw new IllegalStateException("the callback is broken");
                  }));

      var pending = harness.ask(agent, "well?");

      assertThat(value(get(pending))).isEqualTo("fine");
    }
  }

  @Nested
  class A_transaction {

    @Test
    void an_ask_that_rolls_back_leaves_nothing() {
      var harness = asked(server(), saying("fine"));

      Harnesses.transactions()
          .executeWithoutResult(status -> {
            harness.ask(agent, "well?");
            assertThat(mailboxes()).isEqualTo(1);
            status.setRollbackOnly();
          });

      assertThat(mailboxes()).isZero();
      assertThat(Harnesses.rowsWaiting(agent)).isZero();
      assertThat(slotsOwed()).isZero();
      assertThat(Harnesses.openTasks(agent)).isZero();
    }

    @Test
    void waiting_inside_a_transaction_throws() {
      var harness = asked(server(), saying("fine"));

      var pending =
          Harnesses.transactions()
              .execute(status -> {
                var asked = harness.ask(agent, "well?");
                assertThatThrownBy(() -> asked.await(LIMIT))
                    .isInstanceOf(IllegalStateException.class);
                return asked;
              });

      assertThat(value(get(pending))).isEqualTo("fine");
    }

    @Test
    void a_listener_added_in_the_transaction_that_asks_hears_the_answer() {
      var harness = asked(server(), saying("fine"));

      var heard =
          Harnesses.transactions()
              .execute(status -> {
                var listener = listening(harness.ask(agent, "well?"));
                // The slot is not there for others yet, and that is not taken to mean it expired.
                await().during(Duration.ofMillis(500)).atMost(LIMIT).until(listener::isEmpty);
                return listener;
              });
      awaitHearing(heard);
      get(harness.ask(agent, "and?"));

      assertThat(heard).hasSize(1);
      assertThat(value(heard.getFirst())).isEqualTo("fine");
    }

    @Test
    void a_listener_added_in_a_transaction_that_rolls_back_hears_nothing() {
      var harness = asked(server(), saying("fine"));
      List<AskOutcome<String>> heard = new CopyOnWriteArrayList<>();

      Harnesses.transactions()
          .executeWithoutResult(status -> {
            harness.ask(agent, "well?").whenAnswered(heard::add);
            status.setRollbackOnly();
          });
      var later = listening(harness.ask(agent, "and?"));
      awaitHearing(later);

      assertThat(heard).isEmpty();
    }

    @Test
    void a_wait_on_another_thread_before_the_commit_is_empty_and_then_gets_the_answer() {
      var harness = asked(server(), saying("fine"));
      var early = new AtomicReference<Optional<AskOutcome<String>>>();

      var pending =
          Harnesses.transactions()
              .execute(status -> {
                var asked = harness.ask(agent, "well?");
                var elsewhere =
                    Thread.startVirtualThread(() -> early.set(waitFor(asked, Duration.ZERO)));
                await().atMost(LIMIT).until(() -> !elsewhere.isAlive());
                return asked;
              });

      assertThat(early.get()).isEmpty();
      assertThat(value(get(pending))).isEqualTo("fine");
    }

    @Test
    void a_wait_for_a_question_that_was_rolled_back_is_expired() throws InterruptedException {
      var harness = asked(server(), saying("fine"));

      var pending =
          Harnesses.transactions()
              .execute(status -> {
                status.setRollbackOnly();
                return harness.ask(agent, "well?");
              });

      assertThat(pending.await(LIMIT)).contains(new AskOutcome.Expired<>());
    }
  }

  @Nested
  class Listening_by_id_in_a_transaction {

    private final List<AskOutcome<String>> heard = new CopyOnWriteArrayList<>();
    private AskHarness<String, String> harness;
    private String id;

    @BeforeEach
    void ask() {
      harness = asked(server(), saying("fine"));
      var pending = harness.ask(agent, "well?");
      get(pending);
      id = pending.id();
    }

    private void listen() {
      harness.answer(id).whenAnswered(heard::add);
    }

    private void synchronize(TransactionSynchronization synchronization) {
      TransactionSynchronizationManager.registerSynchronization(synchronization);
    }

    private void assertHeardTheAnswer() {
      awaitHearing(heard);
      assertThat(heard).hasSize(1);
      assertThat(value(heard.getFirst())).isEqualTo("fine");
    }

    @Test
    void starts_once_it_has_committed() {
      Harnesses.transactions()
          .executeWithoutResult(status -> {
            listen();
            await().during(Duration.ofMillis(500)).atMost(LIMIT).until(heard::isEmpty);
          });

      assertHeardTheAnswer();
    }

    @Test
    void never_starts_if_it_rolls_back() {
      Harnesses.transactions()
          .executeWithoutResult(status -> {
            listen();
            status.setRollbackOnly();
          });

      await().during(Duration.ofMillis(500)).atMost(LIMIT).until(heard::isEmpty);
    }

    @Test
    void starts_when_added_from_a_commit_callback() {
      Harnesses.transactions()
          .executeWithoutResult(status ->
              synchronize(
                  new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                      listen();
                    }
                  }));

      assertHeardTheAnswer();
    }

    @Test
    void starts_though_something_else_fails_after_the_commit() {
      var transactions = Harnesses.transactions();
      Consumer<TransactionStatus> failingAfterwards =
          status -> {
            synchronize(
                new TransactionSynchronization() {
                  @Override
                  public void afterCommit() {
                    throw new IllegalStateException("somebody else's");
                  }
                });
            listen();
          };

      assertThatThrownBy(() -> transactions.executeWithoutResult(failingAfterwards))
          .hasMessage("somebody else's");

      assertHeardTheAnswer();
    }

    @Test
    void starts_at_once_when_added_as_it_completes() {
      Harnesses.transactions()
          .executeWithoutResult(status ->
              synchronize(
                  new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int outcome) {
                      listen();
                    }
                  }));

      assertHeardTheAnswer();
    }
  }

  @Nested
  class Waiting_for_an_answer {

    @Test
    void an_interrupted_wait_throws() throws InterruptedException {
      var gate = gate();
      var pending = asked(server(), held(gate, saying("fine"))).ask(agent, "well?");
      var thrown = new AtomicReference<Throwable>();
      var stillMarked = new AtomicBoolean();
      var waiting =
          Thread.ofPlatform()
              .start(() -> {
                try {
                  pending.await(LIMIT);
                } catch (InterruptedException e) {
                  thrown.set(e);
                  stillMarked.set(Thread.currentThread().isInterrupted());
                }
              });
      await().atMost(LIMIT).until(() -> waiting.getState() == Thread.State.TIMED_WAITING);

      waiting.interrupt();
      waiting.join(LIMIT);
      gate.countDown();

      assertThat(thrown.get()).isInstanceOf(InterruptedException.class);
      assertThat(stillMarked).isFalse();
      assertThat(value(get(pending))).isEqualTo("fine");
    }

    @Test
    void the_answer_is_found_by_its_id_after_a_restart() {
      var first = server();
      var id = asked(first, saying("fine")).ask(agent, "well?").id();
      stop(first);

      var harness = asked(server(), saying("fine"));

      assertThat(value(get(harness.answer(id)))).isEqualTo("fine");
    }

    @Test
    void another_server_can_wait_for_the_answer() {
      var gate = gate();
      var one = asked(server(), held(gate, saying("fine")));
      var two = asked(server(), held(gate, saying("fine")));

      var heard = listening(two.answer(one.ask(agent, "well?").id()));
      gate.countDown();
      awaitHearing(heard);

      assertThat(value(heard.getFirst())).isEqualTo("fine");
    }
  }

  @Nested
  class A_slot_that_is_not_there {

    @Test
    void an_id_nobody_knows_is_expired() throws InterruptedException {
      var pending = asked(server(), saying("fine")).answer("nobody-knows-this");

      var waited = pending.await(LIMIT);
      var heard = listening(pending);
      awaitHearing(heard);

      assertThat(waited).contains(new AskOutcome.Expired<>());
      assertThat(heard).containsExactly(new AskOutcome.Expired<>());
    }

    @Test
    void an_answer_that_ran_out_is_expired() throws InterruptedException {
      var pending = asked(server(), saying("fine")).ask(agent, "well?");
      get(pending);

      JdbcClient.create(Harnesses.dataSource())
          .sql(
              "UPDATE substrate_mailbox SET expires_at = now() - interval '1 minute'"
                  + " WHERE key LIKE ?")
          .param("%" + pending.id())
          .update();

      assertThat(pending.await(LIMIT)).contains(new AskOutcome.Expired<>());
    }

    @Test
    void a_second_delivery_is_dropped() {
      var server = server();
      var gate = gate();
      var harness = asked(server, held(gate, saying("second")));
      var pending = harness.ask(agent, "well?");
      var first =
          new StoredAnswer(StoredAnswer.Kind.ANSWERED, "first", TurnStats.opened(Instant.now()));
      server
          .mailboxes
          .connect("nessy-answer/" + type.value() + "/" + pending.id(), String.class)
          .deliver(first.written());
      gate.countDown();

      var next = harness.ask(agent, "and?");

      assertThat(value(get(next))).isEqualTo("second");
      assertThat(value(get(pending))).isEqualTo("first");
      await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);
      assertThat(slotsOwed()).isZero();
    }
  }

  @Nested
  class An_answer_that_cannot_be_read {

    @Test
    void is_logged_once_and_waiting_for_it_throws() {
      var server = server();
      var gate = gate();
      var harness = asked(server, held(gate, saying("fine")));
      var pending = harness.ask(agent, "well?");
      server
          .mailboxes
          .connect("nessy-answer/" + type.value() + "/" + pending.id(), String.class)
          .deliver("not an answer");
      gate.countDown();
      var logger = (Logger) LoggerFactory.getLogger(RunningAskHarness.class);
      var logged = new ListAppender<ILoggingEvent>();
      logged.start();
      logger.addAppender(logged);
      try {
        List<AskOutcome<String>> heard = listening(pending);
        await().atMost(LIMIT).until(() -> !loud(logged).isEmpty());
        await().during(Duration.ofMillis(500)).atMost(LIMIT).until(() -> loud(logged).size() == 1);

        var said = loud(logged).getFirst();
        assertThat(said.getLevel()).isEqualTo(Level.ERROR);
        assertThat(said.getFormattedMessage()).contains(type.value()).contains("Exception");
        assertThat(said.getFormattedMessage()).doesNotContain("not an answer", pending.id());
        assertThat(said.getThrowableProxy()).isNull();
        assertThat(heard).isEmpty();
        assertThatThrownBy(() -> pending.await(LIMIT)).isInstanceOf(IllegalStateException.class);
      } finally {
        logger.detachAppender(logged);
      }
    }

    /** What was logged at INFO or above. */
    private static List<ILoggingEvent> loud(ListAppender<ILoggingEvent> logged) {
      return List.copyOf(logged.list).stream()
          .filter(event -> event.getLevel().isGreaterOrEqual(Level.INFO))
          .toList();
    }
  }

  @Nested
  class An_agent_that_is_told {

    @Test
    void a_told_agent_leaves_no_slot() {
      var database = JdbcClient.create(Harnesses.dataSource());
      recordTasks(database);
      try {
        var server = server();
        var turns = new Turns();
        var told =
            server.factory.create(
                type,
                String.class,
                config ->
                    config
                        .instructions("You listen.")
                        .inference(new ScriptedModel(saying("ok")), OPTIONS)
                        .whenTurnEnds(turns));

        told.tell(agent, "hello");
        turns.atLeast(1);
        await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);

        assertThat(slotsOwed()).isZero();
        assertThat(tasksSeen("report-turn")).isEqualTo(1);
        assertThat(tasksSeen("deliver-answer")).isZero();
        assertThat(mailboxes()).isZero();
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

    @Test
    void a_told_agent_cannot_keep_answers() {
      var factory = server().factory;
      Customizer<HarnessConfig<String, Void>> config =
          settings ->
              settings
                  .instructions("You listen.")
                  .inference(new ScriptedModel(saying("ok")), OPTIONS)
                  .keepAnswersFor(Duration.ofDays(1));

      assertThatThrownBy(() -> factory.create(type, String.class, config))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Nested
  class Making_a_harness {

    private final Customizer<HarnessConfig<String, Void>> config =
        settings ->
            settings
                .instructions("You answer.")
                .inference(new ScriptedModel(saying("fine")), OPTIONS);

    @Test
    void an_agent_that_is_asked_needs_a_mailbox_factory() {
      try (var factory = Harnesses.factory()) {
        assertThatThrownBy(() -> factory.createAsk(type, String.class, String.class, config))
            .isInstanceOf(IllegalStateException.class);
      }
    }

    @Test
    void a_mailbox_limit_that_is_too_short_is_found_at_once() {
      var server = new Server(Duration.ofMinutes(30), QUICK);
      servers.add(server);
      var factory = server.factory;

      assertThatThrownBy(() -> factory.createAsk(type, String.class, String.class, config))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("substrate.mailbox.max-ttl");
    }

    @Test
    void a_time_to_keep_answers_must_be_positive() {
      var settings = new HarnessConfig<String, Void>();
      var none = Duration.ZERO;
      var negative = Duration.ofSeconds(-1);

      assertThatThrownBy(() -> settings.keepAnswersFor(none))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("kept for some time");
      assertThatThrownBy(() -> settings.keepAnswersFor(negative))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("kept for some time");
    }

    @Test
    void an_answer_of_a_type_with_no_value_is_refused() {
      var factory = server().factory;

      assertThatThrownBy(() -> factory.createAsk(type, String.class, Void.class, config))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Nested
  class A_typed_answer {

    private static final String FITS = "{\"fraud\":true,\"why\":\"twice\",\"note\":null}";

    private final Verdict verdict = new Verdict(true, "twice", Optional.empty());

    private AskHarness<String, Verdict> judged(
        ScriptedModel model, Customizer<HarnessConfig<String, Void>> more) {
      return server()
          .factory
          .createAsk(
              type,
              String.class,
              Verdict.class,
              config -> {
                config.instructions("You judge.").inference(model, OPTIONS);
                more.customize(config);
              });
    }

    private AskHarness<String, Verdict> judged(ScriptedModel model) {
      return judged(model, Customizer.withDefaults());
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
      Customizer<HarnessConfig<String, Void>> plain =
          config -> config.instructions("You judge.").inference(model, OPTIONS);

      assertThatThrownBy(() -> factory.createAsk(type, String.class, Verdict.class, plain))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("no schemas here");
    }

    @Test
    void a_typed_answer_comes_back() {
      var model = new ScriptedModel(saying(FITS));

      var outcome = get(judged(model).ask(agent, "well?"));

      assertThat(value(outcome)).isEqualTo(verdict);
      assertThat(model.asked)
          .isNotEmpty()
          .allSatisfy(options -> assertThat(options.answerSchema()).isEqualTo(verdictSchema()));
    }

    @Test
    void plain_text_is_asked_for_without_a_schema() {
      var model = new ScriptedModel(saying("fine"));

      get(asked(server(), model).ask(agent, "well?"));

      assertThat(model.asked)
          .isNotEmpty()
          .allSatisfy(options -> assertThat(options.answerSchema()).isEmpty());
    }

    @Test
    void an_answer_that_does_not_fit_is_failed_and_not_asked_for_again() {
      var model = new ScriptedModel(saying("{\"fraud\":true}"));
      var pending = judged(model).ask(agent, "well?");

      var outcome = get(pending);
      var heard = listening(pending);
      awaitHearing(heard);

      assertThat(outcome)
          .isInstanceOfSatisfying(
              AskOutcome.Failed.class,
              failed -> {
                assertThat(failed.reason()).startsWith("the answer did not fit: ").contains("why");
                assertThat(failed.stats().modelCalls()).isEqualTo(1);
              });
      assertThat(heard).containsExactly(outcome);
      await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);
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
      var harness = judged(model, config -> config.tools(Harnesses.echo("read"), Approver.allow()));

      var outcome = get(harness.ask(agent, "well?"));

      assertThat(value(outcome)).isEqualTo(verdict);
      assertThat(model.asked)
          .hasSize(2)
          .allSatisfy(options -> assertThat(options.answerSchema()).isEqualTo(verdictSchema()));
    }
  }
}
