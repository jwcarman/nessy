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

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.harness.Harnesses.Outcomes;
import org.jwcarman.nessy.harness.Harnesses.Ref;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.Turn;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;

/** What is logged, refused and kept where several parts of the harness meet. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class FinalReviewTest {

  private static final String SECRET = "SECRET-input";

  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final HarnessFactory factory = Harnesses.factory();
  private final Outcomes<String> outcomes = new Outcomes<>();
  private final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
  private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

  @AfterEach
  void close() {
    root.detachAppender(logged);
    factory.close();
  }

  private void listen() {
    logged.start();
    root.addAppender(logged);
  }

  private static String everythingIn(ILoggingEvent event) {
    var causes =
        Stream.iterate(event.getThrowableProxy(), cause -> cause != null, IThrowableProxy::getCause)
            .map(IThrowableProxy::getMessage);
    return Stream.concat(Stream.of(event.getFormattedMessage()), causes)
        .map(String::valueOf)
        .reduce("", String::concat);
  }

  private static BiFunction<AgentId, Turn, String> failingOnceQuotingTheTurn() {
    var calls = new AtomicInteger();
    return (id, turn) -> {
      if (calls.incrementAndGet() == 1) {
        throw new AssertionError("cannot show " + turn.input());
      }
      return "shown";
    };
  }

  private void askHoldingASecret(HarnessBuilder.Settings<String, Void> settings) {
    askAndBeAnswered(settings);
    assertLoggedOnceWhole("cannot show ");
  }

  private void askAndBeAnswered(HarnessBuilder.Settings<String, Void> settings) {
    listen();
    var recipient = Harnesses.ask(settings.deliver(Ref.class, outcomes).build(), agent, SECRET);

    assertThat(outcomes.of(recipient)).isInstanceOf(AskOutcome.Answered.class);
  }

  /** One line has what was thrown, what it quotes included, and says which agent it was. */
  private void assertLoggedOnceWhole(String thrown) {
    assertThat(List.copyOf(logged.list))
        .extracting(FinalReviewTest::everythingIn)
        .filteredOn(line -> line.contains(thrown))
        .singleElement()
        .asString()
        .contains(SECRET, type.value(), agent.value().toString());
  }

  private HarnessBuilder.Settings<String, Void> settings() {
    return factory
        .harness(type.value())
        .input(String.class)
        .instructions("You answer.")
        .inference(new ScriptedModel(context -> Samples.answer("done")), OPTIONS);
  }

  @Test
  void an_error_from_a_source_of_memory_is_logged_whole() {
    askHoldingASecret(settings().memory("similar", failingOnceQuotingTheTurn()));
  }

  @Test
  void an_error_from_a_source_of_state_is_logged_whole() {
    askHoldingASecret(settings().state("standing", failingOnceQuotingTheTurn()));
  }

  @Test
  void an_error_from_the_work_after_a_turn_is_logged_whole() {
    var calls = new AtomicInteger();
    var summaries =
        new SummariesContributor() {
          @Override
          public List<Section> summaries(PastTurns past) {
            return List.of();
          }

          @Override
          public void afterTurn(PastTurns past) {
            calls.incrementAndGet();
            throw new AssertionError("cannot summarize " + past.turns().getLast().turn().input());
          }
        };
    askAndBeAnswered(settings().history(HistoryContributor.capped(1000), summaries));
    await().atMost(LIMIT).until(() -> calls.get() > 0 && Harnesses.openTasks(agent) == 0);

    assertLoggedOnceWhole("cannot summarize ");
  }

  /** Not a sealed family of records. */
  record NotAFamily(String word) {}

  @Test
  void facts_that_are_no_family_are_refused_where_they_are_named() {
    var builder = factory.harness(type.value()).input(String.class);

    assertThatThrownBy(() -> builder.facts(NotAFamily.class, Customizer.withDefaults()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void two_applications_that_tell_two_agents_the_other_way_round_lose_nothing() throws Exception {
    var other = AgentId.random();
    var model = new ScriptedModel(context -> Samples.answer("done"));
    var harness =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You answer.")
            .inference(model, OPTIONS)
            .deliver(Ref.class, outcomes)
            .build();
    var bothHaveOne = new CyclicBarrier(2);
    var kept = new CopyOnWriteArrayList<Ref>();
    var turnedAway = new CopyOnWriteArrayList<RuntimeException>();
    try (var pool = Executors.newFixedThreadPool(2)) {
      for (var order : List.of(List.of(agent, other), List.of(other, agent))) {
        pool.submit(() -> {
          var mine = List.of(Ref.fresh(), Ref.fresh());
          try {
            Harnesses.transactions()
                .executeWithoutResult(status -> {
                  harness.ask(order.get(0), "first", mine.get(0));
                  meet(bothHaveOne);
                  harness.ask(order.get(1), "second", mine.get(1));
                });
            kept.addAll(mine);
          } catch (RuntimeException e) {
            turnedAway.add(e);
          }
        });
      }
    }

    assertThat(turnedAway).hasSize(1);
    assertThat(turnedAway.getFirst()).isInstanceOf(PessimisticLockingFailureException.class);
    assertThat(kept).hasSize(2);
    kept.forEach(ref -> assertThat(outcomes.of(ref)).isInstanceOf(AskOutcome.Answered.class));
    await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) + Harnesses.openTasks(other) == 0);
    assertThat(outcomes.all).hasSize(2);
  }

  private static void meet(CyclicBarrier barrier) {
    try {
      barrier.await(20, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    } catch (BrokenBarrierException | TimeoutException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void a_handler_can_ask_the_same_agent_again() {
    var harness = new AtomicReference<AskHarness<String, String, Ref>>();
    var model = new ScriptedModel(context -> Samples.answer("done"));
    harness.set(
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You answer.")
            .inference(model, OPTIONS)
            .deliver(
                Ref.class,
                (to, outcome, delivery) -> {
                  outcomes.deliver(to, outcome, delivery);
                  int asked = outcomes.all.size();
                  if (asked < 5) {
                    harness.get().ask(delivery.agentId(), "again", new Ref("again-" + asked));
                  }
                })
            .build());

    harness.get().ask(agent, "first", new Ref("first"));

    outcomes.of(new Ref("again-4"));
    await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);
    assertThat(outcomes.all)
        .extracting(one -> one.recipient().name())
        .containsExactly("first", "again-1", "again-2", "again-3", "again-4");
    assertThat(model.shown.getLast().history()).hasSize(4);
  }
}
