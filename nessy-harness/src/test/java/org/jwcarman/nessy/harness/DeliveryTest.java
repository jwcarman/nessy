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
import static org.jwcarman.nessy.harness.Harnesses.ask;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.assertj.core.util.Throwables;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.jwcarman.codec.TransientCodecException;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.TurnOutcome;
import org.jwcarman.nessy.api.TurnPolicy;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.nessy.harness.Harnesses.Outcomes;
import org.jwcarman.nessy.harness.Harnesses.Ref;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.Turn;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** How the outcome of an ask gets to the application that asked. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class DeliveryTest {

  record Verdict(boolean fraud) {}

  /** What an input of another type is read as. */
  record Numbered(int number) {}

  /** What the agents that have facts are told. */
  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface Seen {
    @JsonTypeName("heard")
    record Heard(String what) implements Seen {}
  }

  private static final String NOTE = "(This input could not be used.)";
  private static final String UNUSABLE = "the input could not be used: ";

  /** A recipient type that cannot read what a Ref was saved as. */
  record Elsewhere(String where) {}

  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final Outcomes<String> outcomes = new Outcomes<>();
  private final List<HarnessFactory> factories = new ArrayList<>();
  private final List<CountDownLatch> gates = new ArrayList<>();
  private final ScriptedModel model = new ScriptedModel(DeliveryTest::answering);

  @AfterEach
  void close() {
    gates.forEach(CountDownLatch::countDown);
    factories.forEach(HarnessFactory::close);
  }

  private CountDownLatch gate() {
    var gate = new CountDownLatch(1);
    gates.add(gate);
    return gate;
  }

  private static void pass(CountDownLatch gate) {
    try {
      gate.await(LIMIT.toSeconds(), TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static String said(InferenceContext context) {
    return ((Block.Text) context.activeTurn().input().getFirst()).text();
  }

  private static InferenceResult answering(InferenceContext context) {
    return Samples.answer("answer to " + said(context));
  }

  private HarnessFactory keep(HarnessFactory factory) {
    factories.add(factory);
    return factory;
  }

  private HarnessFactory started() {
    return keep(Harnesses.factory());
  }

  private HarnessFactory unstarted() {
    return keep(
        HarnessFactory.of(
            Harnesses.dataSource(), Harnesses.transactions().getTransactionManager(), QUICK));
  }

  private void stop(HarnessFactory factory) {
    factories.remove(factory);
    factory.close();
  }

  private AskHarness<String, String, Ref> asked(
      HarnessFactory factory, ScriptedModel of, OutcomeHandler<Ref, String> handler) {
    return factory
        .harness(type.value())
        .input(String.class)
        .instructions("You answer.")
        .inference(of, OPTIONS)
        .deliver(Ref.class, handler)
        .build();
  }

  private AskHarness<String, String, Ref> asked(
      HarnessFactory factory, OutcomeHandler<Ref, String> handler) {
    return asked(factory, model, handler);
  }

  private int owed() {
    return JdbcClient.create(Harnesses.anotherDataSource())
        .sql("SELECT count(*) FROM nessy_owed WHERE agent_type = ?")
        .param(type.value())
        .query(Integer.class)
        .single();
  }

  private void awaitNothingLeft(AgentId of) {
    await().atMost(LIMIT).until(() -> owed() == 0 && Harnesses.openTasks(of) == 0);
  }

  @Test
  void each_way_a_turn_can_end_is_delivered_once() {
    var script =
        new ScriptedModel(context ->
            switch (said(context)) {
              case "refuse" -> Samples.refusal();
              case "fail" -> Samples.failure(InferenceResult.Failure.Kind.PERMANENT);
              case "stop" -> Samples.calls(Harnesses.call(UUID.randomUUID().toString(), "read"));
              case "cut" ->
                  new InferenceResult.Truncated(List.of(new Block.Text("so f")), Samples.USAGE);
              default -> Samples.answer("fine");
            });
    var factory = started();
    var harness =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You answer.")
            .inference(script, OPTIONS)
            .tool(Harnesses.echo("read"), Approver.allow())
            .turnPolicy(TurnPolicy.calls(1, 2))
            .deliver(Ref.class, outcomes)
            .build();
    var verdicts = new Outcomes<Verdict>();
    var judging = Harnesses.freshType();
    var judge =
        factory
            .harness(judging.value())
            .input(String.class)
            .instructions("You judge.")
            .inference(new ScriptedModel(_ -> Samples.answer("{}")), OPTIONS)
            .answer(Verdict.class)
            .deliver(Ref.class, verdicts)
            .build();
    var agents =
        List.of(
            AgentId.random(),
            AgentId.random(),
            AgentId.random(),
            AgentId.random(),
            AgentId.random(),
            AgentId.random());

    var answered = ask(harness, agents.get(0), "answer");
    var refused = ask(harness, agents.get(1), "refuse");
    var failed = ask(harness, agents.get(2), "fail");
    var stopped = ask(harness, agents.get(3), "stop");
    var cut = ask(harness, agents.get(4), "cut");
    var unfit = ask(judge, agents.get(5), "well?");

    assertThat(outcomes.of(answered))
        .isInstanceOfSatisfying(
            AskOutcome.Answered.class, it -> assertThat(it.value()).isEqualTo("fine"));
    assertThat(outcomes.of(refused))
        .isInstanceOfSatisfying(
            AskOutcome.Refused.class, it -> assertThat(it.category()).isEqualTo("no"));
    assertThat(outcomes.of(failed))
        .isInstanceOfSatisfying(
            AskOutcome.Failed.class, it -> assertThat(it.reason()).isEqualTo("the vendor is down"));
    assertThat(outcomes.of(stopped)).isInstanceOf(AskOutcome.Failed.class);
    assertThat(outcomes.of(cut))
        .isInstanceOfSatisfying(
            AskOutcome.Failed.class,
            it -> assertThat(it.reason()).isEqualTo("the answer was cut off"));
    assertThat(verdicts.of(unfit))
        .isInstanceOfSatisfying(
            AskOutcome.Failed.class,
            it -> assertThat(it.reason()).startsWith("the answer did not fit: "));
    agents.forEach(one -> await().atMost(LIMIT).until(() -> Harnesses.openTasks(one) == 0));
    assertThat(outcomes.all).hasSize(5);
    assertThat(verdicts.all).hasSize(1);
    assertThat(owed()).isZero();
  }

  @Test
  void three_asks_are_answered_in_order_each_to_its_own_recipient() {
    var held = gate();
    var harness =
        asked(
            started(),
            new ScriptedModel(context -> {
              pass(held);
              return answering(context);
            }),
            outcomes);
    var recipients = new ArrayList<Ref>();
    for (int i = 0; i < 3; i++) {
      recipients.add(ask(harness, agent, "question " + i));
    }

    held.countDown();

    var turns = new ArrayList<Long>();
    for (int i = 0; i < 3; i++) {
      var answer = "answer to question " + i;
      assertThat(outcomes.of(recipients.get(i)))
          .isInstanceOfSatisfying(
              AskOutcome.Answered.class, it -> assertThat(it.value()).isEqualTo(answer));
      var delivery = outcomes.to(recipients.get(i)).getFirst().delivery();
      assertThat(delivery.agentId()).isEqualTo(agent);
      assertThat(delivery.key())
          .isEqualTo(type.value() + "/" + agent.value() + "/" + delivery.turn().value());
      turns.add(delivery.turn().value());
    }
    assertThat(turns).isSorted().doesNotHaveDuplicates();
    awaitNothingLeft(agent);
    assertThat(outcomes.all).hasSize(3);
  }

  @Test
  void a_handler_that_fails_twice_is_called_again_with_the_same_key() {
    var keys = new CopyOnWriteArrayList<String>();
    var harness =
        asked(
            started(),
            (recipient, outcome, delivery) -> {
              keys.add(delivery.key());
              if (keys.size() < 3) {
                throw new IllegalStateException("the mail is away");
              }
              outcomes.deliver(recipient, outcome, delivery);
            });

    var recipient = ask(harness, agent, "one");

    outcomes.of(recipient);
    awaitNothingLeft(agent);
    assertThat(keys).hasSize(3);
    assertThat(keys).containsOnly(keys.getFirst());
  }

  @Test
  void the_next_input_starts_while_a_delivery_keeps_failing() {
    var tries = new AtomicInteger();
    var first = Ref.fresh();
    var harness =
        asked(
            started(),
            (recipient, outcome, delivery) -> {
              if (recipient.equals(first)) {
                tries.incrementAndGet();
                throw new IllegalStateException("the mail is away");
              }
              outcomes.deliver(recipient, outcome, delivery);
            });

    harness.ask(agent, "one", first);
    var second = ask(harness, agent, "two");

    outcomes.of(second);
    assertThat(tries).hasPositiveValue();
    await().atMost(LIMIT).until(() -> owed() == 1);
  }

  /** Keeps count of the connections each thread has open. */
  private static final class ThreadConnections extends DelegatingDataSource {

    private final ThreadLocal<AtomicInteger> held = ThreadLocal.withInitial(AtomicInteger::new);

    private ThreadConnections(DataSource target) {
      super(target);
    }

    int heldByThisThread() {
      return held.get().get();
    }

    @Override
    public Connection getConnection() throws SQLException {
      var real = super.getConnection();
      var count = held.get();
      count.incrementAndGet();
      var open = new AtomicBoolean(true);
      return (Connection)
          Proxy.newProxyInstance(
              Connection.class.getClassLoader(),
              new Class<?>[] {Connection.class},
              (proxy, method, args) -> {
                if (method.getName().equals("close") && open.getAndSet(false)) {
                  count.decrementAndGet();
                }
                try {
                  return method.invoke(real, args);
                } catch (InvocationTargetException e) {
                  throw e.getCause();
                }
              });
    }
  }

  @Test
  void no_transaction_is_open_while_the_handler_runs() {
    var source = new ThreadConnections(Harnesses.dataSource());
    var factory = keep(HarnessFactory.of(source, new DataSourceTransactionManager(source), QUICK));
    factory.start();
    var inTransaction = new CopyOnWriteArrayList<Boolean>();
    var bound = new CopyOnWriteArrayList<Boolean>();
    var held = new CopyOnWriteArrayList<Integer>();
    var harness =
        asked(
            factory,
            (recipient, outcome, delivery) -> {
              inTransaction.add(TransactionSynchronizationManager.isActualTransactionActive());
              bound.add(TransactionSynchronizationManager.hasResource(source));
              held.add(source.heldByThisThread());
              outcomes.deliver(recipient, outcome, delivery);
            });

    outcomes.of(ask(harness, agent, "one"));

    assertThat(inTransaction).containsExactly(false);
    assertThat(bound).containsExactly(false);
    assertThat(held).containsExactly(0);
    awaitNothingLeft(agent);
  }

  /** Fails the commit that follows a handler on its thread, as if the server had died there. */
  private static final class DyingTransactions extends DataSourceTransactionManager {
    private static final long serialVersionUID = 1L;

    private final transient ThreadLocal<Boolean> handled = ThreadLocal.withInitial(() -> false);

    private DyingTransactions(DataSource source) {
      super(source);
    }

    void handled() {
      handled.set(true);
    }

    @Override
    protected void doCommit(DefaultTransactionStatus status) {
      if (handled.get()) {
        handled.set(false);
        super.doRollback(status);
        throw new TransactionSystemException("the server died");
      }
      super.doCommit(status);
    }
  }

  @Test
  void a_handler_called_before_its_row_was_removed_is_called_again_after_a_restart() {
    var transactions = new DyingTransactions(Harnesses.dataSource());
    var first = keep(HarnessFactory.of(Harnesses.dataSource(), transactions, QUICK));
    first.start();
    var before = new Outcomes<String>();
    var harness =
        asked(
            first,
            (recipient, outcome, delivery) -> {
              before.deliver(recipient, outcome, delivery);
              transactions.handled();
            });
    var recipient = ask(harness, agent, "one");
    before.of(recipient);
    stop(first);
    assertThat(owed()).isEqualTo(1);

    asked(started(), outcomes);

    assertThat(outcomes.of(recipient)).isEqualTo(before.of(recipient));
    assertThat(outcomes.to(recipient).getFirst().delivery())
        .isEqualTo(before.to(recipient).getFirst().delivery());
    awaitNothingLeft(agent);
    assertThat(model.shown).hasSize(1);
  }

  @Test
  void a_second_try_that_finds_no_row_does_nothing() {
    var calls = new AtomicInteger();
    var harness =
        asked(
            started(),
            (recipient, outcome, delivery) -> {
              calls.incrementAndGet();
              // As if another attempt had delivered and removed it while this one ran.
              JdbcClient.create(Harnesses.anotherDataSource())
                  .sql("DELETE FROM nessy_owed WHERE agent_type = ?")
                  .param(type.value())
                  .update();
              throw new IllegalStateException("this attempt is lost");
            });

    ask(harness, agent, "one");

    await().atMost(LIMIT).until(() -> calls.get() == 1);
    awaitNothingLeft(agent);
    assertThat(calls).hasValue(1);
  }

  @Test
  void an_ask_that_is_rolled_back_runs_and_delivers_nothing() {
    var harness = asked(started(), outcomes);
    var first = Ref.fresh();

    Harnesses.transactions()
        .executeWithoutResult(status -> {
          harness.ask(agent, "one", first);
          status.setRollbackOnly();
        });

    assertThat(Harnesses.rowsWaiting(agent)).isZero();
    assertThat(owed()).isZero();
    assertThat(Harnesses.openTasks(agent)).isZero();
    var second = ask(harness, agent, "two");
    outcomes.of(second);
    awaitNothingLeft(agent);
    assertThat(outcomes.to(first)).isEmpty();
    assertThat(model.shown).hasSize(1);
  }

  @Test
  void an_ask_with_an_idle_agent_and_its_recipient_join_the_callers_transaction() {
    var harness = asked(started(), outcomes);
    var recipient = Ref.fresh();

    Harnesses.transactions()
        .executeWithoutResult(status -> {
          harness.ask(agent, "one", recipient);
          assertThat(
                  JdbcClient.create(Harnesses.dataSource())
                      .sql("SELECT count(*) FROM nessy_owed WHERE agent_type = ?")
                      .param(type.value())
                      .query(Integer.class)
                      .single())
              .isEqualTo(1);
          // Seen by nobody else until the caller commits.
          assertThat(owed()).isZero();
        });

    outcomes.of(recipient);
    awaitNothingLeft(agent);
  }

  @Test
  void a_recipient_that_cannot_be_read_waits_for_a_harness_that_can() {
    var first = unstarted();
    var recipient = ask(asked(first, outcomes), agent, "one");
    stop(first);
    var elsewhere = new CopyOnWriteArrayList<Elsewhere>();
    var logged = listen(OutcomeDelivery.class.getName());
    var second = started();
    second
        .harness(type.value())
        .input(String.class)
        .instructions("You answer.")
        .inference(model, OPTIONS)
        .deliver(Elsewhere.class, (to, outcome) -> elsewhere.add(to))
        .build();
    await()
        .atMost(LIMIT)
        .until(() ->
            List.copyOf(logged.list).stream()
                .anyMatch(event -> event.getLevel().equals(Level.ERROR)));
    var said = List.copyOf(logged.list).getFirst().getFormattedMessage();
    assertThat(said).contains(type.value(), "Elsewhere").doesNotContain(recipient.name());
    stop(second);
    assertThat(owed()).isEqualTo(1);
    assertThat(elsewhere).isEmpty();

    asked(started(), outcomes);

    assertThat(outcomes.of(recipient)).isInstanceOf(AskOutcome.Answered.class);
    awaitNothingLeft(agent);
  }

  private static ListAppender<ILoggingEvent> listen(String logger) {
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    ((Logger) LoggerFactory.getLogger(logger)).addAppender(appender);
    return appender;
  }

  private static void forget(String logger, ListAppender<ILoggingEvent> appender) {
    ((Logger) LoggerFactory.getLogger(logger)).detachAppender(appender);
  }

  /** The rows of every table that hold the text, as it is or as bytes. */
  private static List<String> tablesHolding(String text) {
    var database = JdbcClient.create(Harnesses.anotherDataSource());
    var hex = HexFormat.of().formatHex(text.getBytes(StandardCharsets.UTF_8));
    var tables =
        database
            .sql("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'")
            .query(String.class)
            .list();
    assertThat(tables).contains("nessy_backlog", "nessy_owed", "nessy_content", "pawl_task");
    return tables.stream()
        .filter(table ->
            database
                    .sql(
                        "SELECT count(*) FROM "
                            + table
                            + " AS r WHERE position(? in r::text) > 0"
                            + " OR position(? in r::text) > 0")
                    .params(text, hex)
                    .query(Integer.class)
                    .single()
                > 0)
        .toList();
  }

  @Test
  void a_delivered_recipient_is_in_no_table() {
    var held = gate();
    var entered = new CountDownLatch(1);
    var harness =
        asked(
            started(),
            (recipient, outcome, delivery) -> {
              entered.countDown();
              pass(held);
              outcomes.deliver(recipient, outcome, delivery);
            });
    var first = ask(harness, agent, "one");
    var second = ask(harness, agent, "two");
    pass(entered);
    assertThat(tablesHolding(first.name())).containsExactly("nessy_owed");

    held.countDown();

    outcomes.of(first);
    outcomes.of(second);
    awaitNothingLeft(agent);
    assertThat(tablesHolding(first.name())).isEmpty();
    assertThat(tablesHolding(second.name())).isEmpty();
  }

  /** Everything an event would print. */
  private static String everything(ILoggingEvent event) {
    var text = new StringBuilder(event.getFormattedMessage());
    for (IThrowableProxy thrown = event.getThrowableProxy();
        thrown != null;
        thrown = thrown.getCause()) {
      text.append(' ').append(thrown.getClassName()).append(' ').append(thrown.getMessage());
    }
    return text.toString();
  }

  @Test
  void no_recipient_is_in_a_log() {
    var root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    var level = root.getLevel();
    root.setLevel(Level.DEBUG);
    var logged = listen(Logger.ROOT_LOGGER_NAME);
    try {
      var first = unstarted();
      var recipient = ask(asked(first, outcomes), agent, "one");
      stop(first);
      var second = started();
      second
          .harness(type.value())
          .input(String.class)
          .instructions("You answer.")
          .inference(model, OPTIONS)
          .deliver(Elsewhere.class, (to, outcome) -> {})
          .build();
      await().atMost(LIMIT).until(() -> saidOf(logged, "cannot be read"));
      stop(second);
      var tries = new AtomicInteger();
      asked(
          started(),
          (to, outcome, delivery) -> {
            switch (tries.incrementAndGet()) {
              case 1 -> throw new IllegalStateException("cannot mail " + to.name());
              case 2 -> throw new AssertionError("cannot mail " + to.name());
              default -> outcomes.deliver(to, outcome, delivery);
            }
          });

      outcomes.of(recipient);
      awaitNothingLeft(agent);

      var said = List.copyOf(logged.list);
      assertThat(said).isNotEmpty();
      assertThat(said).noneMatch(event -> everything(event).contains(recipient.name()));
      assertThat(saidOf(logged, "AssertionError")).isTrue();
    } finally {
      forget(Logger.ROOT_LOGGER_NAME, logged);
      root.setLevel(level);
    }
  }

  private static boolean saidOf(ListAppender<ILoggingEvent> logged, String text) {
    return List.copyOf(logged.list).stream().anyMatch(event -> everything(event).contains(text));
  }

  private AgentId owingOnce() {
    var first = started();
    var failing =
        asked(
            first,
            (recipient, outcome, delivery) -> {
              throw new IllegalStateException("the mail is away");
            });
    ask(failing, agent, "one");
    await().atMost(LIMIT).until(() -> owed() == 1);
    stop(first);
    return agent;
  }

  @Test
  void a_told_harness_is_refused_while_an_outcome_is_owed() {
    owingOnce();
    var factory = started();
    var settings =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You listen.")
            .inference(model, OPTIONS);
    var subagent = settings.answer(String.class).subagent("listen", "Listens.");

    assertThatThrownBy(settings::build)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(type.value())
        .hasMessageContaining("its agents were asked and 1 outcome is still to be delivered");
    assertThatThrownBy(subagent::build)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(type.value())
        .hasMessageContaining("its agents were asked and 1 outcome is still to be delivered");
  }

  @Test
  void nothing_is_delivered_before_the_factory_is_started() {
    owingOnce();
    var factory = unstarted();
    asked(factory, outcomes);

    await()
        .during(Duration.ofSeconds(3))
        .atMost(LIMIT)
        .until(() -> outcomes.all.isEmpty() && owed() == 1);

    factory.start();

    await().atMost(LIMIT).until(() -> !outcomes.all.isEmpty());
    awaitNothingLeft(agent);
  }

  @Test
  void an_outcome_is_delivered_though_its_turn_ended_on_a_server_that_runs_the_type_as_told() {
    // Made while nothing was owed, as when servers are replaced one by one.
    var telling = started();
    var told =
        telling
            .harness(type.value())
            .input(String.class)
            .instructions("You listen.")
            .inference(model, OPTIONS)
            .build();
    var asking = unstarted();
    var recipient = ask(asked(asking, outcomes), agent, "one");
    await()
        .atMost(LIMIT)
        .until(() ->
            model.shown.size() == 1
                && Harnesses.running(told).state(agent) instanceof AgentState.Idle);
    stop(telling);
    stop(asking);
    assertThat(owed()).isEqualTo(1);

    asked(started(), outcomes);

    assertThat(outcomes.of(recipient)).isInstanceOf(AskOutcome.Answered.class);
    awaitNothingLeft(agent);
  }

  @Test
  void a_type_whose_name_could_be_taken_for_that_of_the_deliveries_is_turned_away() {
    var builder =
        unstarted()
            .harness(type.value() + " deliveries")
            .input(String.class)
            .instructions("You listen.")
            .inference(model, OPTIONS);

    assertThatThrownBy(builder::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("may not end in");
  }

  @Test
  void agents_go_on_while_many_handlers_hang() {
    var held = gate();
    var entered = new CountDownLatch(10);
    var harness =
        asked(
            started(),
            (recipient, outcome, delivery) -> {
              entered.countDown();
              pass(held);
            });
    for (int i = 0; i < 10; i++) {
      harness.ask(AgentId.random(), "slow " + i, Ref.fresh());
    }
    pass(entered);
    assertThat(entered.getCount()).isZero();

    harness.ask(agent, "next", Ref.fresh());

    await()
        .atMost(Duration.ofSeconds(10))
        .until(() -> model.shown.stream().anyMatch(context -> said(context).equals("next")));
  }

  @Test
  void no_input_that_waited_is_in_a_log() {
    var root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    var level = root.getLevel();
    root.setLevel(Level.DEBUG);
    var logged = listen(Logger.ROOT_LOGGER_NAME);
    var held = gate();
    var broken = new AtomicBoolean();
    try {
      var harness =
          started()
              .harness(type.value())
              .input(
                  String.class,
                  input -> {
                    if (broken.get()) {
                      throw new IllegalStateException("cannot show " + input);
                    }
                    return List.of(new Block.Text(input));
                  })
              .instructions("You answer.")
              .inference(
                  new ScriptedModel(context -> {
                    pass(held);
                    return Samples.answer("fine");
                  }),
                  OPTIONS)
              .build();
      harness.tell(agent, "first");
      harness.tell(agent, "the-secret-input");
      broken.set(true);

      held.countDown();

      await().atMost(LIMIT).until(() -> saidOf(logged, "an attempt failed"));
      assertThat(List.copyOf(logged.list))
          .filteredOn(event -> everything(event).contains("the-secret-input"))
          .extracting(ILoggingEvent::getLoggerName)
          .isEmpty();
    } finally {
      forget(Logger.ROOT_LOGGER_NAME, logged);
      root.setLevel(level);
    }
  }

  @Test
  void no_input_whose_turn_could_not_begin_is_in_a_log() {
    var root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    var level = root.getLevel();
    root.setLevel(Level.DEBUG);
    var logged = listen(Logger.ROOT_LOGGER_NAME);
    var rendered = new AtomicInteger();
    try {
      var harness =
          started()
              .harness(type.value())
              .input(
                  String.class,
                  input -> {
                    // The first rendering is the check made for the teller.
                    if (rendered.incrementAndGet() > 1) {
                      throw new IllegalStateException("cannot show " + input);
                    }
                    return List.of(new Block.Text(input));
                  })
              .instructions("You answer.")
              .inference(model, OPTIONS)
              .build();

      assertThatThrownBy(() -> harness.tell(agent, "the-secret-input"))
          .isInstanceOf(IllegalStateException.class);

      assertThat(Harnesses.rowsWaiting(agent)).isZero();
      assertThat(logged.list).isNotEmpty();
      assertThat(List.copyOf(logged.list))
          .filteredOn(event -> everything(event).contains("the-secret-input"))
          .extracting(ILoggingEvent::getLoggerName)
          .isEmpty();
    } finally {
      forget(Logger.ROOT_LOGGER_NAME, logged);
      root.setLevel(level);
    }
  }

  /** As when a server dies once the outcome was handed over and before that task was done. */
  @Test
  void an_outcome_handed_over_again_while_its_handler_runs_is_not_delivered_from_two_places() {
    var held = gate();
    var entered = new CountDownLatch(1);
    var calls = new AtomicInteger();
    var harness =
        asked(
            started(),
            (recipient, outcome, delivery) -> {
              calls.incrementAndGet();
              entered.countDown();
              pass(held);
              outcomes.deliver(recipient, outcome, delivery);
            });
    var recipient = ask(harness, agent, "one");
    pass(entered);
    await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 1);
    var database = JdbcClient.create(Harnesses.anotherDataSource());
    var turn =
        new TurnId(
            database
                .sql("SELECT turn FROM nessy_owed WHERE agent_type = ?")
                .param(type.value())
                .query(Long.class)
                .single());
    var again = UUID.randomUUID();
    int added =
        database
            .sql(
                """
                INSERT INTO pawl_task
                  (id, state_machine, instance_id, position, body, max_attempts,
                   attempt_timeout_ms, backoff_ms, backoff_multiplier, max_backoff_ms, created_at,
                   first_due_at, deadline, status, attempts_made, actionable_at)
                SELECT ?, ?, instance_id, position, ?, 100,
                   attempt_timeout_ms, backoff_ms, backoff_multiplier, max_backoff_ms, created_at,
                   first_due_at, now() + interval '2 days', 'PENDING', 0, now()
                FROM pawl_task WHERE instance_id = ?
                """)
            .params(
                again,
                type.value(),
                StoredJson.CODECS
                    .create(AgentTask.class)
                    .encode(new AgentTask.DeliverOutcome(turn)),
                agent.value().toString())
            .update();
    assertThat(added).isEqualTo(1);

    await()
        .atMost(LIMIT)
        .until(() ->
            database
                    .sql("SELECT count(*) FROM pawl_task WHERE id = ?")
                    .param(again)
                    .query(Integer.class)
                    .single()
                == 0);

    assertThat(Harnesses.openTasks(agent)).isEqualTo(1);
    held.countDown();
    outcomes.of(recipient);
    awaitNothingLeft(agent);
    assertThat(calls).hasValue(1);
  }

  @Test
  void an_agent_takes_its_next_input_while_many_handlers_hang() {
    var held = gate();
    var entered = new CountDownLatch(10);
    var harness =
        asked(
            started(),
            (recipient, outcome, delivery) -> {
              entered.countDown();
              pass(held);
            });
    for (int i = 0; i < 10; i++) {
      harness.ask(AgentId.random(), "slow " + i, Ref.fresh());
    }
    pass(entered);
    assertThat(entered.getCount()).isZero();

    harness.ask(agent, "next", Ref.fresh());
    harness.ask(agent, "and the next", Ref.fresh());

    await()
        .atMost(Duration.ofSeconds(10))
        .until(
            () -> model.shown.stream().anyMatch(context -> said(context).equals("and the next")));
  }

  /** The task that hands over is done only once what it handed over is saved. */
  @Test
  void an_outcome_whose_hand_over_cannot_be_saved_is_handed_over_later() {
    var database = JdbcClient.create(Harnesses.anotherDataSource());
    var name = "test_refuse_" + agent.value().toString().replace('-', '_');
    database
        .sql(
            """
            CREATE FUNCTION %s() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN RAISE EXCEPTION 'no room'; END $$
            """
                .formatted(name))
        .update();
    database
        .sql(
            """
            CREATE TRIGGER %1$s BEFORE INSERT ON pawl_task FOR EACH ROW
            WHEN (NEW.state_machine = '%2$s') EXECUTE FUNCTION %1$s()
            """
                .formatted(name, Deliveries.nameFor(type)))
        .update();
    var logged = listen(Logger.ROOT_LOGGER_NAME);
    Ref recipient;
    try {
      recipient = ask(asked(started(), outcomes), agent, "one");
      await()
          .atMost(LIMIT)
          .until(() ->
              List.copyOf(logged.list).stream()
                  .anyMatch(event ->
                      event.getFormattedMessage().contains(agent.value().toString())
                          && event.getFormattedMessage().contains("trying again")));
      assertThat(outcomes.all).isEmpty();
      assertThat(Harnesses.openTasks(agent)).isPositive();
    } finally {
      forget(Logger.ROOT_LOGGER_NAME, logged);
      database.sql("DROP FUNCTION " + name + " CASCADE").update();
    }

    outcomes.of(recipient);
    awaitNothingLeft(agent);
    assertThat(outcomes.all).hasSize(1);
  }

  /** The row is saved by a task of its own, which nothing waits for. */
  @Test
  void a_row_that_cannot_be_saved_holds_up_neither_the_outcome_nor_the_next_input() {
    var refused = new AtomicInteger();
    var source = refusingRows(refused);
    var factory = keep(HarnessFactory.of(source, new DataSourceTransactionManager(source), QUICK));
    factory.start();
    var harness = asked(factory, outcomes);

    var first = ask(harness, agent, "one");
    var second = ask(harness, agent, "two");

    assertThat(outcomes.of(first)).isInstanceOf(AskOutcome.Answered.class);
    assertThat(outcomes.of(second)).isInstanceOf(AskOutcome.Answered.class);
    // Tried for both turns, and tried again, while both are delivered.
    await().atMost(LIMIT).until(() -> refused.get() > 2);
    var database = JdbcClient.create(Harnesses.anotherDataSource());
    // Neither table: a path is not known until its row is saved.
    for (String table : List.of("nessy_agent_turn", "nessy_known_trajectory")) {
      assertThat(
              database
                  .sql("SELECT count(*) FROM " + table + " WHERE agent_type = ?")
                  .param(type.value())
                  .query(Integer.class)
                  .single())
          .as(table)
          .isZero();
    }
    assertThat(Harnesses.openTasks(agent)).isPositive();
  }

  /** The shared database, which will not take the row of a turn. */
  private static DataSource refusingRows(AtomicInteger refused) {
    return new DelegatingDataSource(Harnesses.dataSource()) {
      @Override
      public Connection getConnection() throws SQLException {
        var connection = super.getConnection();
        return (Connection)
            Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (self, method, args) -> {
                  if (method.getName().equals("prepareStatement")
                      && ((String) args[0]).contains("INSERT INTO nessy_agent_turn")) {
                    refused.incrementAndGet();
                    throw new SQLException("no room");
                  }
                  try {
                    return method.invoke(connection, args);
                  } catch (InvocationTargetException e) {
                    throw e.getCause();
                  }
                });
      }
    };
  }

  private static InputRenderer<String> text() {
    return input -> List.of(new Block.Text(input));
  }

  private static InputRenderer<String> failingFor(
      String bad, Supplier<? extends RuntimeException> failure) {
    return input -> {
      if (input.equals(bad)) {
        throw failure.get();
      }
      return List.of(new Block.Text(input));
    };
  }

  private AskHarness<String, String, Ref> rendering(
      HarnessFactory factory, InputRenderer<String> renderer) {
    return factory
        .harness(type.value())
        .input(String.class, renderer)
        .instructions("You answer.")
        .inference(model, OPTIONS)
        .deliver(Ref.class, outcomes)
        .build();
  }

  /** Asks these on a server that performs nothing, so that all but the first wait. */
  private List<Ref> waiting(AgentId of, String... inputs) {
    var first = unstarted();
    var harness = asked(first, outcomes);
    var recipients = Stream.of(inputs).map(input -> ask(harness, of, input)).toList();
    stop(first);
    return recipients;
  }

  private List<String> modelWasAsked() {
    return List.copyOf(model.shown).stream().map(DeliveryTest::said).toList();
  }

  private static String reasonOf(AskOutcome<?> outcome) {
    assertThat(outcome).isInstanceOf(AskOutcome.Failed.class);
    return ((AskOutcome.Failed<?>) outcome).reason();
  }

  @Test
  void an_asked_input_that_can_no_longer_be_read_is_delivered_as_failed() {
    var recipients = waiting(agent, "one", "two");
    var numbered = new Outcomes<String>();

    started()
        .harness(type.value())
        .input(Numbered.class)
        .instructions("You answer.")
        .inference(model, OPTIONS)
        .deliver(Ref.class, numbered)
        .build();

    assertThat(reasonOf(numbered.of(recipients.get(1)))).startsWith(UNUSABLE).endsWith("Exception");
    assertThat(numbered.of(recipients.get(0))).isInstanceOf(AskOutcome.Answered.class);
    awaitNothingLeft(agent);
    assertThat(Harnesses.rowsWaiting(agent)).isZero();
    assertThat(numbered.all).hasSize(2);
  }

  @Test
  void no_model_is_called_for_it_and_the_one_behind_it_runs() {
    var recipients = waiting(agent, "one", "two", "three");

    rendering(started(), failingFor("two", IllegalStateException::new));

    assertThat(reasonOf(outcomes.of(recipients.get(1))))
        .isEqualTo(UNUSABLE + IllegalStateException.class.getName());
    assertThat(outcomes.of(recipients.get(2)))
        .isInstanceOfSatisfying(
            AskOutcome.Answered.class, it -> assertThat(it.value()).isEqualTo("answer to three"));
    awaitNothingLeft(agent);
    assertThat(modelWasAsked()).containsExactly("one", "three");
    assertThat(outcomes.all).hasSize(3);
  }

  @Test
  void one_ahead_of_an_ask_is_ended_in_the_transaction_that_saves_the_ask() {
    var recipients = waiting(agent, "one", "two");
    var down = new CountDownLatch(1);
    var first = started();
    rendering(
        first,
        input -> {
          if (input.equals("two")) {
            down.countDown();
            throw new QueryTimeoutException("the database is away");
          }
          return List.of(new Block.Text(input));
        });
    outcomes.of(recipients.getFirst());
    pass(down);
    // Its row goes once the handler has returned.
    await().atMost(LIMIT).until(() -> owed() == 0);
    stop(first);
    // Performs nothing yet, so only the ask can have found the one at the front.
    var second = unstarted();
    var harness = rendering(second, failingFor("two", IllegalStateException::new));

    var third = ask(harness, agent, "three");

    assertThat(owed()).isEqualTo(1);
    assertThat(Harnesses.rowsWaiting(agent)).isEqualTo(1);
    second.start();
    assertThat(reasonOf(outcomes.of(recipients.get(1)))).startsWith(UNUSABLE);
    assertThat(outcomes.of(third)).isInstanceOf(AskOutcome.Answered.class);
    awaitNothingLeft(agent);
    assertThat(modelWasAsked()).containsExactly("one", "three");
  }

  @Test
  void the_same_goes_for_one_that_cannot_be_rendered_or_made_into_facts() {
    var recipients = waiting(agent, "one", "two", "three", "four");

    started()
        .harness(type.value())
        .input(
            String.class,
            input -> input.equals("two") ? List.<Block.InputContent>of() : text().render(input))
        .facts(
            Seen.class,
            facts ->
                facts
                    .fromInput((input, context) -> {
                      if (input.equals("three")) {
                        throw new UnsupportedOperationException();
                      }
                      context.establish(new Seen.Heard(input));
                    })
                    .shownAs(KnowledgeRenderer.eachFact(Object::toString)))
        .instructions("You answer.")
        .inference(model, OPTIONS)
        .deliver(Ref.class, outcomes)
        .build();

    assertThat(reasonOf(outcomes.of(recipients.get(1))))
        .isEqualTo(UNUSABLE + IllegalArgumentException.class.getName());
    assertThat(reasonOf(outcomes.of(recipients.get(2))))
        .isEqualTo(UNUSABLE + UnsupportedOperationException.class.getName());
    assertThat(outcomes.of(recipients.get(3))).isInstanceOf(AskOutcome.Answered.class);
    awaitNothingLeft(agent);
    assertThat(modelWasAsked()).containsExactly("one", "four");
  }

  @Test
  void a_told_input_that_cannot_be_read_stays_at_the_front() {
    var first = unstarted();
    var told =
        first
            .harness(type.value())
            .input(String.class)
            .instructions("You listen.")
            .inference(model, OPTIONS)
            .build();
    told.tell(agent, "one");
    told.tell(agent, "two");
    stop(first);
    var logged = listen(RunningTellHarness.class.getName());
    try {
      var again =
          started()
              .harness(type.value())
              .input(String.class, failingFor("two", IllegalStateException::new))
              .instructions("You listen.")
              .inference(model, OPTIONS)
              .build();

      await().atMost(LIMIT).until(() -> saidOf(logged, "it stays there"));

      assertThat(Harnesses.running(again).waiting(agent)).containsExactly("two");
      assertThat(modelWasAsked()).containsExactly("one");
    } finally {
      forget(RunningTellHarness.class.getName(), logged);
    }
  }

  static Stream<Named<Function<JdbcClient, RuntimeException>>> databaseFailures() {
    return Stream.of(
        Named.of(
            "a statement that fails",
            database -> {
              database.sql("SELECT 1/0").query(Integer.class).single();
              throw new AssertionError("the statement did not fail");
            }),
        Named.of("a query that times out", database -> new QueryTimeoutException("slow")),
        Named.of(
            "a transaction that cannot be opened",
            database -> new CannotCreateTransactionException("no connection")),
        Named.of(
            "a failure that has the database's inside",
            database -> new IllegalStateException(new QueryTimeoutException("slow"))),
        Named.of(
            "a codec that may work next time",
            database -> new TransientCodecException("the key is away")));
  }

  @ParameterizedTest
  @MethodSource("databaseFailures")
  void a_database_that_fails_meanwhile_does_not_fail_the_ask(
      Function<JdbcClient, RuntimeException> failure) {
    var recipients = waiting(agent, "one", "two");
    var tries = new AtomicInteger();
    var database = JdbcClient.create(Harnesses.dataSource());

    rendering(
        started(),
        input -> {
          if (input.equals("two") && tries.incrementAndGet() == 1) {
            throw failure.apply(database);
          }
          return List.of(new Block.Text(input));
        });

    assertThat(outcomes.of(recipients.get(1)))
        .isInstanceOfSatisfying(
            AskOutcome.Answered.class, it -> assertThat(it.value()).isEqualTo("answer to two"));
    awaitNothingLeft(agent);
    assertThat(tries).hasValue(2);
  }

  @Test
  void an_ask_that_meets_a_failing_database_ahead_of_it_says_so_and_saves_nothing() {
    var recipients = waiting(agent, "one", "two");
    var down = new CountDownLatch(1);
    var first = started();
    rendering(
        first,
        input -> {
          if (input.equals("two")) {
            down.countDown();
            throw new QueryTimeoutException("the database is away");
          }
          return List.of(new Block.Text(input));
        });
    outcomes.of(recipients.getFirst());
    pass(down);
    // Its row goes once the handler has returned.
    await().atMost(LIMIT).until(() -> owed() == 0);
    stop(first);
    var harness =
        rendering(unstarted(), failingFor("two", () -> new QueryTimeoutException("still away")));
    var third = Ref.fresh();

    assertThatThrownBy(() -> harness.ask(agent, "three", third))
        .isInstanceOf(DataAccessResourceFailureException.class)
        .hasMessage(
            "the database failed on an input ahead of this one: "
                + QueryTimeoutException.class.getName())
        .hasNoCause();

    assertThat(Harnesses.rowsWaiting(agent)).isEqualTo(1);
    assertThat(owed()).isZero();
  }

  @Test
  void its_reason_does_not_quote_the_input() {
    var root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    var level = root.getLevel();
    root.setLevel(Level.DEBUG);
    var logged = listen(Logger.ROOT_LOGGER_NAME);
    try {
      var recipients = waiting(agent, "one", "the-secret-input");

      rendering(
          started(),
          input -> {
            if (input.equals("the-secret-input")) {
              throw new IllegalStateException("cannot show " + input);
            }
            return List.of(new Block.Text(input));
          });

      assertThat(reasonOf(outcomes.of(recipients.get(1))))
          .isEqualTo(UNUSABLE + IllegalStateException.class.getName());
      awaitNothingLeft(agent);
      assertThat(logged.list).isNotEmpty();
      assertThat(List.copyOf(logged.list))
          .filteredOn(event -> everything(event).contains("the-secret-input"))
          .extracting(ILoggingEvent::getLoggerName)
          .isEmpty();
    } finally {
      forget(Logger.ROOT_LOGGER_NAME, logged);
      root.setLevel(level);
    }
  }

  @Test
  void the_history_after_it_can_still_be_shown_to_a_model() {
    var recipients = waiting(agent, "one", "two");
    var harness = rendering(started(), failingFor("two", IllegalStateException::new));
    outcomes.of(recipients.get(1));

    outcomes.of(ask(harness, agent, "three"));

    var history = model.shown.getLast().history();
    assertThat(history).hasSize(2);
    var unusable = history.get(1);
    assertThat(unusable.input()).containsExactly(new Block.Text(NOTE));
    assertThat(unusable.exchanges()).isEmpty();
    assertThat(unusable.result()).contains(new Turn.Result.Failed());
  }

  /** Runs the work with every logger heard, and gives what was logged that holds the text. */
  private static List<String> loggersQuoting(String text, Runnable work) {
    var root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    var level = root.getLevel();
    root.setLevel(Level.DEBUG);
    var logged = listen(Logger.ROOT_LOGGER_NAME);
    try {
      work.run();
      assertThat(logged.list).isNotEmpty();
      return List.copyOf(logged.list).stream()
          .filter(event -> everything(event).contains(text))
          .map(ILoggingEvent::getLoggerName)
          .toList();
    } finally {
      forget(Logger.ROOT_LOGGER_NAME, logged);
      root.setLevel(level);
    }
  }

  /** Renders once, which is the check made for whoever sends, and raises an error after that. */
  private static InputRenderer<String> raisingOnTheSecondLook() {
    var looks = new AtomicInteger();
    return input -> {
      if (looks.incrementAndGet() > 1) {
        throw new AssertionError("cannot show " + input);
      }
      return List.of(new Block.Text(input));
    };
  }

  @Test
  void no_input_of_a_told_agent_whose_renderer_raises_an_error_is_in_a_log() {
    var harness =
        started()
            .harness(type.value())
            .input(String.class, raisingOnTheSecondLook())
            .instructions("You listen.")
            .inference(model, OPTIONS)
            .build();

    assertThat(
            loggersQuoting(
                "the-secret-input",
                () ->
                    assertThatThrownBy(() -> harness.tell(agent, "the-secret-input"))
                        .isInstanceOf(AssertionError.class)))
        .isEmpty();
    assertThat(Harnesses.rowsWaiting(agent)).isZero();
  }

  @Test
  void no_input_of_an_asked_agent_whose_renderer_raises_an_error_is_in_a_log() {
    var harness = rendering(started(), raisingOnTheSecondLook());
    var recipient = Ref.fresh();

    assertThat(
            loggersQuoting(
                "the-secret-input",
                () ->
                    assertThatThrownBy(() -> harness.ask(agent, "the-secret-input", recipient))
                        .isInstanceOf(AssertionError.class)))
        .isEmpty();
    assertThat(Harnesses.rowsWaiting(agent)).isZero();
    assertThat(owed()).isZero();
  }

  @Test
  void no_input_that_waited_and_raises_an_error_is_in_a_log_and_it_stays() {
    var recipients = waiting(agent, "one", "the-secret-input");
    var tries = new AtomicInteger();

    var quoting =
        loggersQuoting(
            "cannot show the-secret-input",
            () -> {
              var first = started();
              rendering(
                  first,
                  input -> {
                    if (input.equals("the-secret-input")) {
                      tries.incrementAndGet();
                      throw new AssertionError("cannot show " + input);
                    }
                    return List.of(new Block.Text(input));
                  });
              outcomes.of(recipients.getFirst());
              await().atMost(LIMIT).until(() -> tries.get() >= 2);
              stop(first);
            });

    assertThat(quoting).isEmpty();
    assertThat(Harnesses.rowsWaiting(agent)).isEqualTo(1);
    assertThat(outcomes.to(recipients.get(1))).isEmpty();
  }

  @Test
  void no_input_whose_facts_raise_an_error_is_in_a_log() {
    var harness =
        started()
            .harness(type.value())
            .input(String.class)
            .facts(
                Seen.class,
                facts ->
                    facts
                        .fromInput((input, context) -> {
                          throw new AssertionError("cannot note " + input);
                        })
                        .shownAs(KnowledgeRenderer.eachFact(Object::toString)))
            .instructions("You answer.")
            .inference(model, OPTIONS)
            .deliver(Ref.class, outcomes)
            .build();
    var recipient = Ref.fresh();

    assertThat(
            loggersQuoting(
                "the-secret-input",
                () ->
                    assertThatThrownBy(() -> harness.ask(agent, "the-secret-input", recipient))
                        .isInstanceOf(AssertionError.class)))
        .isEmpty();
  }

  @Test
  void one_whose_renderer_fails_in_a_transaction_of_the_application_is_delivered_as_failed() {
    var recipients = waiting(agent, "one", "two", "three");

    rendering(
        started(),
        input ->
            // As a renderer does that calls a @Transactional method, which joins Nessy's.
            Harnesses.transactions()
                .execute(status -> {
                  if (input.equals("two")) {
                    throw new IllegalStateException("no such order");
                  }
                  return List.of(new Block.Text(input));
                }));

    assertThat(reasonOf(outcomes.of(recipients.get(1))))
        .isEqualTo(UNUSABLE + IllegalStateException.class.getName());
    assertThat(outcomes.of(recipients.get(2))).isInstanceOf(AskOutcome.Answered.class);
    awaitNothingLeft(agent);
    assertThat(modelWasAsked()).containsExactly("one", "three");
    assertThat(outcomes.all).hasSize(3);
  }

  @Test
  void a_stored_fact_that_cannot_be_read_does_not_fail_the_ask() {
    var recipients = waiting(agent, "one", "two");
    var database = JdbcClient.create(Harnesses.anotherDataSource());
    database
        .sql(
            """
            INSERT INTO nessy_fact (id, agent_type, agent_id, body, turn, established_at)
            VALUES (?, ?, ?, convert_to('{"type":"gone"}', 'UTF8'), 1, 1)
            """)
        .params(UUID.randomUUID(), type.value(), agent.value())
        .update();
    var tries = new AtomicInteger();
    started()
        .harness(type.value())
        .input(String.class)
        .facts(
            Seen.class,
            facts ->
                facts.fromInput((input, context) -> {
                  tries.incrementAndGet();
                  context.establish(new Seen.Heard(input));
                }))
        .instructions("You answer.")
        .inference(model, OPTIONS)
        .deliver(Ref.class, outcomes)
        .build();

    await()
        .atMost(LIMIT)
        .until(() -> tries.get() >= 2 || !outcomes.to(recipients.get(1)).isEmpty());

    assertThat(outcomes.to(recipients.get(1))).isEmpty();
    assertThat(Harnesses.rowsWaiting(agent)).isEqualTo(1);
    // As once a deploy can read it.
    database.sql("DELETE FROM nessy_fact WHERE agent_id = ?").param(agent.value()).update();
    assertThat(outcomes.of(recipients.get(1))).isInstanceOf(AskOutcome.Answered.class);
  }

  @Test
  void a_sender_that_is_interrupted_does_not_fail_the_ask_ahead_of_it() throws Exception {
    var recipients = waiting(agent, "one", "two");
    var down = new CountDownLatch(1);
    var first = started();
    rendering(
        first,
        input -> {
          if (input.equals("two")) {
            down.countDown();
            throw new QueryTimeoutException("the database is away");
          }
          return List.of(new Block.Text(input));
        });
    outcomes.of(recipients.getFirst());
    pass(down);
    // Its row goes once the handler has returned.
    await().atMost(LIMIT).until(() -> owed() == 0);
    stop(first);
    var looking = new CountDownLatch(1);
    var harness =
        rendering(
            unstarted(),
            input -> {
              if (input.equals("two")) {
                looking.countDown();
                try {
                  Thread.sleep(LIMIT);
                } catch (InterruptedException e) {
                  throw new IllegalStateException("stopped while rendering", e);
                }
              }
              return List.of(new Block.Text(input));
            });
    var sender =
        Thread.ofPlatform()
            .start(() -> {
              try {
                harness.ask(agent, "three", Ref.fresh());
              } catch (RuntimeException _) {
                // Whether it is told of this is not what is asked here.
              }
            });
    pass(looking);

    sender.interrupt();
    sender.join();

    assertThat(owed()).isZero();
  }

  @Test
  void one_whose_renderer_hides_a_statement_that_failed_is_still_delivered_as_failed() {
    var recipients = waiting(agent, "one", "two");
    var database = JdbcClient.create(Harnesses.dataSource());

    rendering(
        started(),
        input -> {
          if (input.equals("two")) {
            try {
              database.sql("SELECT 1/0").query(Integer.class).single();
            } catch (RuntimeException _) {
              // The transaction takes no more statements, and nothing says why.
              throw new IllegalStateException("no such order");
            }
          }
          return List.of(new Block.Text(input));
        });

    assertThat(reasonOf(outcomes.of(recipients.get(1))))
        .isEqualTo(UNUSABLE + IllegalStateException.class.getName());
    awaitNothingLeft(agent);
  }

  /**
   * Fails in a transaction that joins the one that is open, as a call of a @Transactional method
   * does, and goes on without what it wanted.
   */
  private static void failAndCarryOn() {
    try {
      Harnesses.transactions()
          .executeWithoutResult(status -> {
            throw new IllegalStateException("no such order");
          });
    } catch (IllegalStateException _) {
      // The transaction it joined can no longer commit.
    }
  }

  /** Has a statement fail, and goes on without what it wanted. */
  private static void queryAndCarryOn() {
    try {
      JdbcClient.create(Harnesses.dataSource()).sql("SELECT 1/0").query(Integer.class).single();
    } catch (DataAccessException _) {
      // The transaction takes no more statements.
    }
  }

  static Stream<Named<Runnable>> hiddenFailures() {
    return Stream.of(
        Named.of("in a transaction it joined", DeliveryTest::failAndCarryOn),
        Named.of("of a statement", DeliveryTest::queryAndCarryOn));
  }

  private static InputRenderer<String> hiding(String bad, Runnable failure) {
    return input -> {
      if (input.equals(bad)) {
        failure.run();
      }
      return List.of(new Block.Text(input));
    };
  }

  @ParameterizedTest
  @MethodSource("hiddenFailures")
  void one_whose_renderer_hides_a_failure_that_spoils_the_transaction_is_delivered_as_failed(
      Runnable failure) {
    var recipients = waiting(agent, "one", "two", "three");

    rendering(started(), hiding("two", failure));

    assertThat(reasonOf(outcomes.of(recipients.get(1))))
        .isEqualTo(UNUSABLE + UnexpectedRollbackException.class.getName());
    assertThat(outcomes.of(recipients.get(2))).isInstanceOf(AskOutcome.Answered.class);
    awaitNothingLeft(agent);
    assertThat(modelWasAsked()).containsExactly("one", "three");
  }

  @ParameterizedTest
  @MethodSource("hiddenFailures")
  void a_label_that_spoils_the_transaction_ends_the_turn_as_the_renderer_does(Runnable failure) {
    var recipients = waiting(agent, "one", "two", "three");

    started()
        .harness(type.value())
        .input(String.class)
        .instructions("You answer.")
        .inference(model, OPTIONS)
        .inputLabel(input -> {
          if (input.equals("two")) {
            failure.run();
          }
          return "note";
        })
        .deliver(Ref.class, outcomes)
        .build();

    assertThat(reasonOf(outcomes.of(recipients.get(1))))
        .isEqualTo(UNUSABLE + UnexpectedRollbackException.class.getName());
    assertThat(outcomes.of(recipients.get(2))).isInstanceOf(AskOutcome.Answered.class);
    awaitNothingLeft(agent);
    assertThat(modelWasAsked()).containsExactly("one", "three");
  }

  @ParameterizedTest
  @MethodSource("hiddenFailures")
  void an_ask_whose_own_input_spoils_the_transaction_says_so_and_saves_nothing(Runnable failure) {
    var looks = new AtomicInteger();
    var harness =
        rendering(
            started(),
            input -> {
              // The first look is the one before anything is saved.
              if (looks.incrementAndGet() > 1) {
                failure.run();
              }
              return List.of(new Block.Text(input));
            });
    var recipient = Ref.fresh();

    assertThatThrownBy(() -> harness.ask(agent, "one", recipient))
        .isInstanceOf(UnexpectedRollbackException.class);

    assertThat(Harnesses.rowsWaiting(agent)).isZero();
    assertThat(owed()).isZero();
  }

  /**
   * Leaves the agent idle with the second of these at the front, and gives the recipients. The
   * database fails whenever it is looked at.
   */
  private List<Ref> leftAtTheFront(String first, String second) {
    var recipients = waiting(agent, first, second);
    var down = new CountDownLatch(1);
    var server = started();
    rendering(
        server,
        input -> {
          if (input.equals(second)) {
            down.countDown();
            throw new QueryTimeoutException("the database is away");
          }
          return List.of(new Block.Text(input));
        });
    outcomes.of(recipients.getFirst());
    pass(down);
    // Its row goes once the handler has returned.
    await().atMost(LIMIT).until(() -> owed() == 0);
    stop(server);
    return recipients;
  }

  static Stream<Named<Runnable>> spoilingFailures() {
    return Stream.of(
        Named.of(
            "in a transaction it joined",
            () ->
                Harnesses.transactions()
                    .executeWithoutResult(status -> {
                      throw new IllegalStateException("no such order");
                    })),
        Named.of(
            "after a statement that failed",
            () -> {
              queryAndCarryOn();
              throw new IllegalStateException("no such order");
            }));
  }

  @ParameterizedTest
  @MethodSource("spoilingFailures")
  void one_ahead_of_an_ask_that_spoils_the_transaction_is_ended_and_the_ask_is_saved(
      Runnable failure) {
    var recipients = leftAtTheFront("one", "two");
    var server = unstarted();
    var harness = rendering(server, hiding("two", failure));

    var third = ask(harness, agent, "three");

    // One outcome is owed already, of the one that was ahead; the other is this ask's, which waits
    // or has its turn.
    assertThat(owed()).isPositive();
    assertThat(owed() + Harnesses.rowsWaiting(agent)).isEqualTo(2);
    server.start();
    assertThat(reasonOf(outcomes.of(recipients.get(1))))
        .isEqualTo(UNUSABLE + IllegalStateException.class.getName());
    assertThat(outcomes.of(third)).isInstanceOf(AskOutcome.Answered.class);
    awaitNothingLeft(agent);
    assertThat(modelWasAsked()).containsExactly("one", "three");
  }

  @Test
  void listeners_hear_that_one_began_and_ended_with_no_model_called() {
    var recipients = waiting(agent, "one", "two");
    var heard = new CopyOnWriteArrayList<TurnEvent>();

    started()
        .harness(type.value())
        .input(String.class, failingFor("two", IllegalStateException::new))
        .instructions("You answer.")
        .inference(model, OPTIONS)
        .listener((of, event) -> heard.add(event))
        .deliver(Ref.class, outcomes)
        .build();

    outcomes.of(recipients.get(1));
    // Of the first turn, which began before this server, and of the one that failed, whose end
    // may be told twice.
    await()
        .atMost(LIMIT)
        .until(() ->
            heard.stream()
                    .filter(TurnEvent.TurnEnded.class::isInstance)
                    .map(TurnEvent::turnId)
                    .distinct()
                    .count()
                == 2);
    var called = heard.stream().filter(TurnEvent.ModelCalled.class::isInstance).toList();
    assertThat(called).hasSize(1);
    var unusable =
        heard.stream().filter(event -> !event.turnId().equals(called.getFirst().turnId())).toList();
    assertThat(unusable).isNotEmpty();
    var turn = unusable.getFirst().turnId();
    assertThat(unusable)
        .containsSubsequence(
            new TurnEvent.TurnStarted(turn),
            new TurnEvent.TurnEnded(turn, EndedTurn.withoutCalls(TurnOutcome.FAILED)));
  }

  /** What a renderer throws that quotes its input, in a transaction that joins the open one. */
  private static InputRenderer<String> spoilingAndQuoting(String bad) {
    return input -> {
      if (input.equals(bad)) {
        Harnesses.transactions()
            .executeWithoutResult(status -> {
              throw new IllegalStateException("cannot show " + input);
            });
      }
      return List.of(new Block.Text(input));
    };
  }

  @Test
  void one_ahead_that_spoils_the_callers_transaction_is_left_to_be_ended_later() {
    var recipients = leftAtTheFront("one", "two");
    var server = unstarted();
    var harness = rendering(server, spoilingAndQuoting("two"));
    var third = Ref.fresh();
    var inTheCallers = Harnesses.transactions();

    assertThatThrownBy(
            () -> inTheCallers.executeWithoutResult(status -> harness.ask(agent, "three", third)))
        .isInstanceOf(RuntimeException.class);

    assertThat(Harnesses.rowsWaiting(agent)).isEqualTo(1);
    assertThat(owed()).isZero();
    server.start();
    assertThat(reasonOf(outcomes.of(recipients.get(1))))
        .isEqualTo(UNUSABLE + IllegalStateException.class.getName());
    awaitNothingLeft(agent);
    assertThat(outcomes.to(third)).isEmpty();
  }

  @Test
  void a_sender_is_not_thrown_what_quotes_the_input_of_another() {
    leftAtTheFront("one", "the-secret-input");
    var harness = rendering(unstarted(), spoilingAndQuoting("the-secret-input"));
    var thrown = new ArrayList<Throwable>();

    Harnesses.transactions()
        .executeWithoutResult(status -> {
          try {
            harness.ask(agent, "three", Ref.fresh());
          } catch (RuntimeException e) {
            thrown.add(e);
          }
          status.setRollbackOnly();
        });

    assertThat(thrown).hasSize(1);
    assertThat(Throwables.getStackTrace(thrown.getFirst())).doesNotContain("the-secret-input");
  }

  @Test
  void a_sender_is_thrown_an_error_of_an_input_ahead_by_its_class_alone() {
    leftAtTheFront("one", "the-secret-input");
    var harness =
        rendering(
            unstarted(),
            input -> {
              if (input.equals("the-secret-input")) {
                throw new AssertionError("cannot show " + input);
              }
              return List.of(new Block.Text(input));
            });
    var third = Ref.fresh();

    assertThatThrownBy(() -> harness.ask(agent, "three", third))
        .isExactlyInstanceOf(Error.class)
        .hasMessage(AssertionError.class.getName())
        .hasNoCause();

    assertThat(owed()).isZero();
  }

  @Test
  void only_the_one_that_was_looked_at_is_ended_when_another_server_was_faster() {
    var recipients = leftAtTheFront("one", "two");
    var faster = rendering(unstarted(), failingFor("two", IllegalStateException::new));
    var asked = new ArrayList<Ref>();
    var between =
        new DataSourceTransactionManager(Harnesses.dataSource()) {
          private transient boolean rolledBack;

          @Override
          protected void doRollback(DefaultTransactionStatus status) {
            super.doRollback(status);
            rolledBack = true;
          }

          @Override
          protected void doCleanupAfterCompletion(Object transaction) {
            super.doCleanupAfterCompletion(transaction);
            if (rolledBack && asked.isEmpty()) {
              // Ends the one at the front itself, and leaves its own there.
              asked.add(ask(faster, agent, "good"));
            }
          }
        };
    var server = keep(HarnessFactory.of(Harnesses.dataSource(), between, QUICK));
    var harness = rendering(server, spoilingAndQuoting("two"));

    var third = ask(harness, agent, "three");

    assertThat(asked).hasSize(1);
    server.start();
    assertThat(reasonOf(outcomes.of(recipients.get(1)))).startsWith(UNUSABLE);
    assertThat(outcomes.of(asked.getFirst())).isInstanceOf(AskOutcome.Answered.class);
    assertThat(outcomes.of(third)).isInstanceOf(AskOutcome.Answered.class);
    awaitNothingLeft(agent);
    assertThat(outcomes.to(recipients.get(1))).hasSize(1);
  }
}
