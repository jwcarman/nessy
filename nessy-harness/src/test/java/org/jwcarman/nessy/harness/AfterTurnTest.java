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
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Section;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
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

  private TellHarness<String> harness(Timing timing, Customizer<HarnessConfig<String, Void>> more) {
    var factory = Harnesses.factory(timing);
    started.add(factory);
    var model = new ScriptedModel(context -> Samples.answer("done"));
    return factory.create(
        Harnesses.freshType(),
        String.class,
        config -> {
          config.instructions("You take notes.").inference(model, OPTIONS).whenTurnEnds(turns);
          more.customize(config);
        });
  }

  private TellHarness<String> summarized(Consumer<PastTurns> work) {
    return summarized(Harnesses.QUICK, work);
  }

  private TellHarness<String> summarized(Timing timing, Consumer<PastTurns> work) {
    return harness(timing, config -> config.history(PastTurns::turns, new Working(work)));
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
        .filter(event -> event.getLoggerName().equals(AgentTasks.class.getName()))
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
        .isNotEmpty()
        .extracting(AfterTurnTest::everythingIn)
        .noneMatch(line -> line.contains("SECRET"));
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
    await().atMost(LIMIT).until(() -> calls.get() == 2);

    assertThat(returned).hasValue(0);
  }

  @Test
  void one_that_takes_longer_than_an_attempt_may_is_given_up_with_one_warning() {
    var calls = new AtomicInteger();
    var timing =
        new Timing(
            SHORT_ATTEMPT,
            Harnesses.QUICK.approvalPatience(),
            Harnesses.QUICK.retryPauses(),
            Harnesses.QUICK.pollEvery());
    var harness =
        summarized(
            timing,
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
