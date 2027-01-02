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
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.QUICK;
import static org.jwcarman.nessy.harness.Harnesses.running;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TellOutcome;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Turn;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Many callers telling one agent at once, and many agents told at once. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class CrowdTest {

  private static final int THREADS = 6;
  private static final int EACH = 20;
  private static final int ALL = THREADS * EACH;

  /** For every turn of a crowd to be taken, one after another. */
  private static final Duration ALL_TURNS = Duration.ofSeconds(60);

  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final Turns turns = new Turns();
  private final ScriptedModel model = new ScriptedModel(context -> Samples.answer("done"));
  private final List<AutoCloseable> opened = new ArrayList<>();

  @AfterEach
  void close() throws Exception {
    for (AutoCloseable resource : opened.reversed()) {
      resource.close();
    }
  }

  @Test
  void every_input_is_handled_once_and_each_callers_stay_in_order() {
    var factory = Harnesses.factory();
    opened.add(factory);

    crowd(List.of(harness(factory)));
  }

  @Test
  void every_input_is_handled_once_and_in_order_when_two_servers_share_the_database() {
    var here = Harnesses.factory();
    opened.add(here);
    HikariDataSource pool = Harnesses.pool();
    opened.add(pool);
    var there = HarnessFactory.of(pool, new DataSourceTransactionManager(pool), QUICK);
    there.start();
    opened.add(there);

    crowd(List.of(harness(here), harness(there)));
  }

  /**
   * The moment a crowd seldom hits: a caller has found the agent busy, and has not committed yet,
   * when the turn ends and the next input is looked for.
   */
  @Test
  void an_input_told_while_the_turn_before_it_ends_is_not_left_behind() {
    var go = new CountDownLatch(1);
    var held =
        new ScriptedModel(context -> {
          waitFor(go);
          return Samples.answer("done");
        });
    var here = Harnesses.factory();
    opened.add(here);
    HikariDataSource pool = Harnesses.pool();
    opened.add(pool);
    var theirTransactions = new DataSourceTransactionManager(pool);
    var there = HarnessFactory.of(pool, theirTransactions, QUICK);
    there.start();
    opened.add(there);
    var first = harness(here, held);
    first.tell(agent, "one");
    await().atMost(ALL_TURNS).until(() -> !held.shown.isEmpty());
    var second = harness(there, held);
    var watcher = JdbcClient.create(Harnesses.anotherDataSource());

    new TransactionTemplate(theirTransactions)
        .executeWithoutResult(status -> {
          second.tell(agent, "two");
          go.countDown();
          turns.atLeast(1);
          // Whoever looks for the next input either waits for this transaction, or has looked
          // already and finished.
          await()
              .atMost(ALL_TURNS)
              .until(() -> waitingForALock(watcher) > 0 || Harnesses.openTasks(agent) == 0);
        });

    assertThat(turns.atLeast(2).getLast().input()).isEqualTo(List.of(new Block.Text("two")));
    assertThat(Harnesses.rowsWaiting(agent)).isZero();
  }

  /** Pawl by itself performs ten tasks of a state machine at a time. */
  @Test
  void more_than_ten_agents_of_one_type_have_their_models_called_at_once() {
    int agents = 20;
    var go = new CountDownLatch(1);
    var held =
        new ScriptedModel(context -> {
          waitFor(go);
          return Samples.answer("done");
        });
    var factory = Harnesses.factory();
    opened.add(factory);
    var harness = harness(factory, held);
    try {
      IntStream.range(0, agents).forEach(n -> harness.tell(AgentId.random(), "one"));

      // None of the calls returns until the gate is opened, so all of these are open together.
      await().atMost(Harnesses.LIMIT).until(() -> held.shown.size() == agents);
    } finally {
      go.countDown();
    }
    turns.atLeast(agents);
  }

  private static int waitingForALock(JdbcClient watcher) {
    return watcher
        .sql("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted")
        .query(Integer.class)
        .single();
  }

  private static void waitFor(CountDownLatch latch) {
    try {
      if (!latch.await(ALL_TURNS.toSeconds(), TimeUnit.SECONDS)) {
        throw new IllegalStateException("never let go");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private TellHarness<String> harness(HarnessFactory factory) {
    return harness(factory, model);
  }

  private TellHarness<String> harness(HarnessFactory factory, ScriptedModel model) {
    return factory
        .harness(type.value())
        .input(String.class)
        .instructions("You take notes.")
        .inference(model, OPTIONS)
        .listener(turns.of(factory, type))
        // Every turn, so that the last call says the order of them all.
        .history(PastTurns::turns)
        .build();
  }

  /** The callers are dealt out over the servers, and all start together. */
  private void crowd(List<TellHarness<String>> servers) {
    var go = new CountDownLatch(1);
    try (ExecutorService callers = Executors.newFixedThreadPool(THREADS)) {
      var told =
          IntStream.range(0, THREADS)
              .mapToObj(caller ->
                  CompletableFuture.supplyAsync(
                      () -> tellAll(servers.get(caller % servers.size()), caller, go), callers))
              .toList();
      go.countDown();
      for (var caller : told) {
        assertThat(caller)
            .succeedsWithin(ALL_TURNS)
            .isEqualTo(IntStream.range(0, EACH).mapToObj(n -> new TellOutcome.Accepted()).toList());
      }
    }
    var first = running(servers.getFirst());
    await()
        .atMost(ALL_TURNS)
        .until(() ->
            turns.heard.size() >= ALL
                && first.state(agent) instanceof AgentState.Idle
                && Harnesses.rowsWaiting(agent) == 0);

    assertThat(first.events(agent))
        .filteredOn(AgentEvent.TurnStarted.class::isInstance)
        .hasSize(ALL);
    assertThat(first.events(agent))
        .filteredOn(AgentEvent.InferenceAnswered.class::isInstance)
        .hasSize(ALL);
    var inputs = inputsInTurnOrder();
    assertThat(inputs).hasSize(ALL).doesNotHaveDuplicates();
    for (int caller = 0; caller < THREADS; caller++) {
      var prefix = caller + ":";
      assertThat(inputs)
          .filteredOn(input -> input.startsWith(prefix))
          .containsExactlyElementsOf(IntStream.range(0, EACH).mapToObj(n -> prefix + n).toList());
    }
  }

  private List<TellOutcome> tellAll(TellHarness<String> server, int caller, CountDownLatch go) {
    try {
      go.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
    return IntStream.range(0, EACH).mapToObj(n -> server.tell(agent, caller + ":" + n)).toList();
  }

  /** As the model was shown them when the last turn was taken: the turns before it, then it. */
  private List<String> inputsInTurnOrder() {
    var last =
        model.shown.stream()
            .filter(context -> context.history().size() == ALL - 1)
            .findFirst()
            .orElseThrow();
    var all = new ArrayList<>(last.history());
    all.add(last.activeTurn());
    return all.stream().map(Turn::input).map(CrowdTest::text).toList();
  }

  private static String text(List<Block.InputContent> input) {
    return ((Block.Text) input.getFirst()).text();
  }
}
