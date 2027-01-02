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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.pawl.Pawl;
import org.jwcarman.pawl.postgres.PostgresBackend;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Section;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** What a summaries contributor does once a turn is over. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AfterTurnTest {

  private static final Duration SHORT_ATTEMPT = Duration.ofSeconds(2);

  private final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
  private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
  private final AgentId agent = AgentId.random();
  private final Turns turns = new Turns();
  private final CountDownLatch release = new CountDownLatch(1);
  private final List<HarnessFactory> started = new ArrayList<>();

  /** Says nothing of the past, and does what it is given to do after a turn. */
  private record Working(Consumer<PastTurns> work) implements SummariesContributor {

    @Override
    public List<Section> summaries(PastTurns past) {
      return List.of();
    }

    @Override
    public void afterTurn(PastTurns past) {
      work.accept(past);
    }
  }

  @BeforeEach
  void listen() {
    logged.list = new CopyOnWriteArrayList<>();
    logged.start();
    root.addAppender(logged);
  }

  @AfterEach
  void close() {
    // A factory waits for what is running, so nothing may be left waiting.
    release.countDown();
    started.forEach(HarnessFactory::close);
    root.detachAppender(logged);
  }

  private TellHarness<String> harness(
      Timing timing, Customizer<HarnessBuilder.Settings<String, Void>> more) {
    return harness(Harnesses.freshType(), timing, more);
  }

  private TellHarness<String> harness(
      AgentType type, Timing timing, Customizer<HarnessBuilder.Settings<String, Void>> more) {
    var factory = Harnesses.factory(timing);
    started.add(factory);
    var model = new ScriptedModel(context -> Samples.answer("done"));
    var settings =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You take notes.")
            .inference(model, OPTIONS)
            .listener(turns.of(factory, type));
    more.customize(settings);
    return settings.build();
  }

  private TellHarness<String> summarized(Consumer<PastTurns> work) {
    return summarized(Harnesses.QUICK, work);
  }

  private TellHarness<String> summarized(Timing timing, Consumer<PastTurns> work) {
    return harness(timing, config -> config.history(PastTurns::turns, new Working(work)));
  }

  private static Timing shortAttempts() {
    return new Timing(
        SHORT_ATTEMPT,
        Harnesses.QUICK.approvalPatience(),
        Harnesses.QUICK.retryPauses(),
        Harnesses.QUICK.pollEvery());
  }

  private void waitForRelease() {
    try {
      release.await();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  private static String lastInput(PastTurns past) {
    var last = past.turns().getLast().turn();
    return ((Block.Text) last.input().getFirst()).text();
  }

  /** What was logged at WARN or above about the work after a turn. */
  private List<String> warnings() {
    return logged.list.stream()
        .filter(event -> event.getLevel().isGreaterOrEqual(Level.WARN))
        .filter(event -> event.getLoggerName().equals(AfterTurnWork.class.getName()))
        .map(ILoggingEvent::getFormattedMessage)
        .toList();
  }

  private static String everythingIn(ILoggingEvent event) {
    var causes =
        Stream.iterate(event.getThrowableProxy(), cause -> cause != null, IThrowableProxy::getCause)
            .map(IThrowableProxy::getMessage);
    return Stream.concat(Stream.of(event.getFormattedMessage()), causes)
        .map(String::valueOf)
        .reduce("", String::concat);
  }

  @Test
  void it_is_given_the_turns_that_are_over_and_runs_in_no_transaction() {
    List<String> lasts = new CopyOnWriteArrayList<>();
    List<Integer> counts = new CopyOnWriteArrayList<>();
    List<Boolean> transactions = new CopyOnWriteArrayList<>();
    var harness =
        summarized(past -> {
          transactions.add(TransactionSynchronizationManager.isActualTransactionActive());
          counts.add(past.turns().size());
          lasts.add(lastInput(past));
        });

    harness.tell(agent, "one");
    await().atMost(LIMIT).until(() -> lasts.size() == 1);
    harness.tell(agent, "two");
    await().atMost(LIMIT).until(() -> lasts.size() == 2);

    assertThat(lasts).containsExactly("one", "two");
    assertThat(counts).containsExactly(1, 2);
    assertThat(transactions).containsExactly(false, false);
  }

  @Test
  void one_that_throws_disturbs_nothing_and_is_not_tried_again() {
    var calls = new AtomicInteger();
    var harness =
        summarized(past -> {
          calls.incrementAndGet();
          throw new IllegalStateException("SECRET-summary");
        });

    for (int turn = 1; turn <= 3; turn++) {
      harness.tell(agent, "input " + turn);
      int over = turn;
      turns.atLeast(over);
      await().atMost(LIMIT).until(() -> warnings().size() >= over);
    }
    await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);

    assertThat(calls).hasValue(3);
    assertThat(warnings())
        .hasSize(3)
        .allMatch(line ->
            line.contains("the summaries contributor did not finish after a turn")
                && line.contains(IllegalStateException.class.getName()));
    assertThat(logged.list)
        .filteredOn(event -> event.getLevel().isGreaterOrEqual(Level.INFO))
        .extracting(AfterTurnTest::everythingIn)
        .filteredOn(line -> line.contains("SECRET-summary"))
        .hasSize(3)
        .allMatch(line -> line.contains(agent.value().toString()));
  }

  @Test
  void one_that_hangs_does_not_hold_up_the_next_turn() {
    var calls = new AtomicInteger();
    var returned = new AtomicInteger();
    var harness =
        summarized(past -> {
          calls.incrementAndGet();
          waitForRelease();
          returned.incrementAndGet();
        });

    harness.tell(agent, "one");
    await().atMost(LIMIT).until(() -> calls.get() == 1);
    harness.tell(agent, "two");
    turns.atLeast(2);

    assertThat(returned).hasValue(0);
  }

  @Test
  void one_that_takes_longer_than_an_attempt_may_is_given_up_with_one_warning() {
    var calls = new AtomicInteger();
    var harness =
        summarized(
            shortAttempts(),
            past -> {
              calls.incrementAndGet();
              waitForRelease();
            });

    harness.tell(agent, "one");
    await().atMost(LIMIT).until(() -> !warnings().isEmpty());
    await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);

    assertThat(calls).hasValue(1);
    assertThat(warnings())
        .singleElement()
        .asString()
        .contains("the summaries contributor did not finish after a turn");
  }

  private void say(TellHarness<String> harness, AgentId to, int over) {
    harness.tell(to, "input " + over);
    turns.atLeast(over);
  }

  private static void awaitOpenTasks(AgentId of, int count) {
    await().atMost(LIMIT).until(() -> Harnesses.openTasks(of) == count);
  }

  @Test
  void many_that_hang_do_not_hold_up_any_turn() {
    var calls = new AtomicInteger();
    Set<AgentId> called = ConcurrentHashMap.newKeySet();
    var harness =
        summarized(past -> {
          calls.incrementAndGet();
          called.add(past.agentId());
          waitForRelease();
        });
    var agents = Stream.generate(AgentId::random).limit(12).toList();

    agents.forEach(each -> harness.tell(each, "one"));
    turns.atLeast(12);
    await().atMost(LIMIT).until(() -> calls.get() == 5);
    agents.forEach(each -> harness.tell(each, "two"));
    turns.atLeast(24);
    // What is left for each is its work, running or waiting for a place.
    agents.forEach(each -> awaitOpenTasks(each, 1));

    assertThat(calls).hasValue(5);
    release.countDown();
    agents.forEach(each -> awaitOpenTasks(each, 0));
    assertThat(called).containsExactlyInAnyOrderElementsOf(agents);
  }

  @Test
  void it_runs_one_at_a_time_for_an_agent_on_two_servers() {
    var type = Harnesses.freshType();
    var calls = new AtomicInteger();
    var running = new AtomicInteger();
    var most = new AtomicInteger();
    Consumer<PastTurns> work =
        past -> {
          calls.incrementAndGet();
          most.accumulateAndGet(running.incrementAndGet(), Math::max);
          waitForRelease();
          running.decrementAndGet();
        };
    Customizer<HarnessBuilder.Settings<String, Void>> summarizing =
        config -> config.history(PastTurns::turns, new Working(work));
    var servers =
        List.of(
            harness(type, Harnesses.QUICK, summarizing),
            harness(type, Harnesses.QUICK, summarizing));

    for (int turn = 1; turn <= 10; turn++) {
      say(servers.get(turn % 2), agent, turn);
    }
    // The one that waits is all that is left, so no other is there to start beside it.
    awaitOpenTasks(agent, 1);
    release.countDown();
    awaitOpenTasks(agent, 0);

    assertThat(calls).hasValue(2);
    assertThat(most).hasValue(1);
  }

  @Test
  void turns_that_end_meanwhile_cause_one_more_call() {
    List<Integer> seen = new CopyOnWriteArrayList<>();
    var harness =
        summarized(past -> {
          seen.add(past.turns().size());
          waitForRelease();
        });

    say(harness, agent, 1);
    await().atMost(LIMIT).until(() -> seen.size() == 1);
    for (int turn = 2; turn <= 4; turn++) {
      say(harness, agent, turn);
    }
    awaitOpenTasks(agent, 1);
    release.countDown();
    awaitOpenTasks(agent, 0);

    assertThat(seen).containsExactly(1, 4);
  }

  @Test
  void one_that_throws_is_followed_by_the_next() {
    var calls = new AtomicInteger();
    var harness =
        summarized(past -> {
          if (calls.incrementAndGet() == 1) {
            throw new IllegalStateException("once");
          }
        });

    say(harness, agent, 1);
    awaitOpenTasks(agent, 0);
    say(harness, agent, 2);
    awaitOpenTasks(agent, 0);

    assertThat(calls).hasValue(2);
  }

  @Test
  void one_cut_off_by_its_time_is_followed_by_the_next() {
    var calls = new AtomicInteger();
    var harness =
        summarized(
            shortAttempts(),
            past -> {
              if (calls.incrementAndGet() == 1) {
                waitForRelease();
              }
            });

    say(harness, agent, 1);
    await().atMost(LIMIT).until(() -> !warnings().isEmpty());
    awaitOpenTasks(agent, 0);
    say(harness, agent, 2);
    awaitOpenTasks(agent, 0);

    assertThat(calls).hasValue(2);
  }

  @Test
  void a_type_whose_name_could_be_taken_for_that_of_the_work_is_turned_away() {
    var factory = Harnesses.factory();
    started.add(factory);
    var type = new AgentType(Harnesses.freshType().value() + " after turns");
    var plain =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You take notes.")
            .inference(new ScriptedModel(context -> Samples.answer("done")), OPTIONS);

    assertThatThrownBy(plain::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("after turns");
  }

  /** What another run of the application has saved about the work after the agent's turns. */
  private void leaveWorkWithOneMoreTurnEnded(AgentType type) {
    var left =
        Pawl.on(
                new PostgresBackend(
                    Harnesses.dataSource(),
                    new DataSourceTransactionManager(Harnesses.dataSource())),
                StoredJson.CODECS)
            .testable()
            .stateMachine(AfterTurns.nameFor(type))
            .states(AfterTurns.State.class, AfterTurns::initial)
            .events(AfterTurns.Event.class, AfterTurns::apply)
            .tasks(
                AfterTurns.Task.class,
                new AfterTurnWork(type, new Working(past -> {}), id -> List.of(), null, LIMIT))
            .decider(new AfterTurns())
            .build();
    left.tell(agent.value().toString(), new AfterTurns.Command.TurnEnded());
    left.tell(agent.value().toString(), new AfterTurns.Command.TurnEnded());
  }

  @Test
  void one_that_died_with_its_server_is_followed_by_one_for_the_turn_that_ended_meanwhile() {
    var type = Harnesses.freshType();
    var calls = new AtomicInteger();
    leaveWorkWithOneMoreTurnEnded(type);
    int died =
        JdbcClient.create(Harnesses.dataSource())
            .sql(
                "UPDATE pawl_task SET status = 'RUNNING', attempts_made = 1, actionable_at = now()"
                    + " WHERE instance_id = ?")
            .param(agent.value().toString())
            .update();

    harness(
        type,
        Harnesses.QUICK,
        config -> config.history(PastTurns::turns, new Working(past -> calls.incrementAndGet())));
    awaitOpenTasks(agent, 0);

    assertThat(died).isEqualTo(1);
    assertThat(calls).hasValue(1);
    assertThat(warnings()).singleElement().asString().contains("It never came back.");
  }

  @Test
  void work_left_while_there_was_no_contributor_is_done_when_there_is_one_again() {
    var type = Harnesses.freshType();
    var calls = new AtomicInteger();
    leaveWorkWithOneMoreTurnEnded(type);
    var without = harness(type, Harnesses.QUICK, config -> {});
    say(without, agent, 1);
    awaitOpenTasks(agent, 1);

    harness(
        type,
        Harnesses.QUICK,
        config -> config.history(PastTurns::turns, new Working(past -> calls.incrementAndGet())));
    awaitOpenTasks(agent, 0);

    assertThat(calls).hasValue(2);
  }

  @Test
  void news_of_a_turn_left_from_a_time_with_a_contributor_is_dropped_without_one() {
    var type = Harnesses.freshType();
    var without = harness(type, Harnesses.QUICK, config -> {});
    say(without, agent, 1);
    awaitOpenTasks(agent, 0);

    JdbcClient.create(Harnesses.dataSource())
        .sql(
            """
            INSERT INTO pawl_task
              (id, state_machine, instance_id, position, body, max_attempts, attempt_timeout_ms,
               backoff_ms, backoff_multiplier, max_backoff_ms, created_at, first_due_at, deadline,
               status, attempts_made, actionable_at)
            VALUES (gen_random_uuid(), ?, ?, 0, convert_to('{"type":"after-turn"}', 'UTF8'), 100,
              30000, 1000, 2, 1000, now(), now(), now() + INTERVAL '1 day', 'PENDING', 0, now())
            """)
        .params(type.value(), agent.value().toString())
        .update();

    awaitOpenTasks(agent, 0);
    assertThat(logged.list)
        .filteredOn(event -> event.getLevel().isGreaterOrEqual(Level.WARN))
        .filteredOn(event -> event.getFormattedMessage().contains(agent.value().toString()))
        .isEmpty();
  }

  /** Every task that is saved for the agent while the work is done. */
  private List<String> tasksSavedDuring(Runnable work) {
    var database = JdbcClient.create(Harnesses.dataSource());
    var name = "seen_" + agent.value().toString().replace("-", "");
    database.sql("CREATE TABLE " + name + " (body TEXT NOT NULL)").update();
    database
        .sql(
            """
            CREATE FUNCTION %1$s() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
              INSERT INTO %1$s VALUES (convert_from(NEW.body, 'UTF8'));
              RETURN NULL;
            END $$
            """
                .formatted(name))
        .update();
    database
        .sql(
            """
            CREATE TRIGGER %1$s AFTER INSERT ON pawl_task
            FOR EACH ROW WHEN (NEW.instance_id = '%2$s') EXECUTE FUNCTION %1$s()
            """
                .formatted(name, agent.value()))
        .update();
    try {
      work.run();
      return database.sql("SELECT body FROM " + name).query(String.class).list();
    } finally {
      database.sql("DROP TRIGGER " + name + " ON pawl_task").update();
      database.sql("DROP FUNCTION " + name).update();
      database.sql("DROP TABLE " + name).update();
    }
  }

  private List<String> tasksSavedForATurnOf(TellHarness<String> harness) {
    return tasksSavedDuring(() -> {
      harness.tell(agent, "one");
      turns.atLeast(1);
      await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);
    });
  }

  @Test
  void a_harness_with_summaries_saves_a_task_for_the_work() {
    var saved = tasksSavedForATurnOf(summarized(past -> {}));

    assertThat(saved).anyMatch(body -> body.contains("after-turn"));
  }

  @Test
  void a_harness_without_summaries_plans_no_such_task() {
    var saved = tasksSavedForATurnOf(harness(Harnesses.QUICK, config -> {}));

    assertThat(saved)
        .anyMatch(body -> body.contains("take-next"))
        .noneMatch(body -> body.contains("after-turn"));
  }
}
