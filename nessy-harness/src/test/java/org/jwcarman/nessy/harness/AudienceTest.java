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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.InvalidPayloadException;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.CallId;
import org.slf4j.LoggerFactory;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AudienceTest {

  private static final TurnId TURN = TurnId.of(1);

  private static final AgentType TYPE = new AgentType("clerk");
  private static final AgentId AGENT = AgentId.random();

  private final Logger logger = (Logger) LoggerFactory.getLogger(Audience.class);
  private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
  private final CountDownLatch gate = new CountDownLatch(1);

  @BeforeEach
  void watch() {
    logged.start();
    logger.addAppender(logged);
  }

  @AfterEach
  void stop() {
    gate.countDown();
    logger.detachAppender(logged);
  }

  private List<ILoggingEvent> loud() {
    return logged.list.stream()
        .filter(event -> event.getLevel().isGreaterOrEqual(Level.WARN))
        .toList();
  }

  /** Never returns, and does not mind being interrupted, until the test is over. */
  private void stick() {
    boolean interrupted = false;
    while (gate.getCount() > 0) {
      try {
        gate.await();
      } catch (InterruptedException e) {
        interrupted = true;
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static Audience started(List<TurnListener> listeners) {
    var audience = new Audience(TYPE, listeners);
    audience.start();
    return audience;
  }

  private static void tell(Audience audience, int events) {
    for (int i = 0; i < events; i++) {
      audience.tell(AGENT, new TurnEvent.TextDelta(TURN, Integer.toString(i)));
    }
  }

  @Test
  void events_are_told_in_the_order_they_were_given() {
    List<TurnEvent> heard = new CopyOnWriteArrayList<>();
    try (var audience = started(List.of((agentId, event) -> heard.add(event)))) {
      tell(audience, 100);

      await().atMost(LIMIT).until(() -> heard.size() == 100);
    }
    assertThat(heard)
        .extracting(event -> ((TurnEvent.TextDelta) event).text())
        .containsExactlyElementsOf(IntStream.range(0, 100).mapToObj(Integer::toString).toList());
  }

  @Test
  void a_listener_that_is_stuck_has_no_more_than_its_bound_kept_for_it() {
    var heard = new AtomicInteger();
    var started = new CountDownLatch(1);
    var last = new CountDownLatch(1);
    TurnListener stuck =
        (agentId, event) -> {
          started.countDown();
          stick();
          heard.incrementAndGet();
          if (event.equals(new TurnEvent.TextDelta(TURN, "last"))) {
            last.countDown();
          }
        };
    try (var audience = started(List.of(stuck))) {
      tell(audience, 1);
      await().atMost(LIMIT).until(() -> started.getCount() == 0);

      tell(audience, Audience.CAPACITY + 50);
      gate.countDown();

      await().atMost(LIMIT).until(() -> heard.get() == Audience.CAPACITY + 1);
      audience.tell(AGENT, new TurnEvent.TextDelta(TURN, "last"));
      await().atMost(LIMIT).until(() -> last.getCount() == 0);
    }
    assertThat(heard).hasValue(Audience.CAPACITY + 2);
    assertThat(loud()).hasSize(1);
  }

  @Test
  void an_async_listener_that_is_stuck_has_no_more_than_its_bound_at_once() {
    var running = new Semaphore(0);
    TurnListener stuck =
        (agentId, event) -> {
          running.release();
          stick();
        };
    try (var audience = started(List.of(stuck.async()))) {
      tell(audience, Audience.CAPACITY + 50);

      await().atMost(LIMIT).until(() -> running.availablePermits() == Audience.CAPACITY);
      await().atMost(LIMIT).until(() -> !loud().isEmpty());
    }
    assertThat(running.availablePermits()).isEqualTo(Audience.CAPACITY);
    assertThat(loud()).hasSize(1);
  }

  @Test
  void closing_does_not_wait_for_a_listener_that_never_returns() {
    var started = new CountDownLatch(1);
    var audience =
        started(
            List.of((agentId, event) -> {
              started.countDown();
              stick();
            }));
    tell(audience, 3);
    await().atMost(LIMIT).until(() -> started.getCount() == 0);

    audience.close();

    assertThatCode(() -> tell(audience, 1)).doesNotThrowAnyException();
    assertThat(loud()).isEmpty();
  }

  @Test
  void a_listener_interrupted_by_closing_is_not_warned_about() {
    var started = new CountDownLatch(1);
    var ended = new CountDownLatch(1);
    var audience =
        started(
            List.of((agentId, event) -> {
              started.countDown();
              try {
                gate.await();
              } catch (InterruptedException e) {
                ended.countDown();
                throw new IllegalStateException("interrupted", e);
              }
            }));
    tell(audience, 1);
    await().atMost(LIMIT).until(() -> started.getCount() == 0);

    audience.close();

    await().atMost(LIMIT).until(() -> ended.getCount() == 0);
    assertThat(loud()).isEmpty();
  }

  @Test
  void a_listener_that_throws_is_logged_with_what_it_threw() {
    List<TurnEvent> heard = new CopyOnWriteArrayList<>();
    TurnListener broken =
        (agentId, event) -> {
          throw new AssertionError("a secret");
        };
    try (var audience =
        started(List.of(broken, broken.async(), (agentId, event) -> heard.add(event)))) {
      tell(audience, 1);

      await().atMost(LIMIT).until(() -> heard.size() == 1 && loud().size() == 2);
    }
    assertThat(loud())
        .allSatisfy(event -> {
          assertThat(event.getThrowableProxy().getClassName())
              .isEqualTo(AssertionError.class.getName());
          assertThat(event.getThrowableProxy().getMessage()).isEqualTo("a secret");
        });
  }

  @Test
  void review_after_closing_no_further_listener_is_called() throws InterruptedException {
    var teller = new AtomicReference<Thread>();
    var started = new CountDownLatch(1);
    TurnListener waiting =
        (agentId, event) -> {
          teller.set(Thread.currentThread());
          started.countDown();
          try {
            gate.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        };
    TurnListener next = (agentId, event) -> stick();
    var audience = started(List.of(waiting, next));
    tell(audience, 1);
    await().atMost(LIMIT).until(() -> started.getCount() == 0);

    audience.close();

    assertThat(teller.get().join(Duration.ofSeconds(5)))
        .as("the telling thread ends after close")
        .isTrue();
  }

  @Test
  void review_a_listener_that_throws_an_error_does_not_end_the_telling() {
    List<TurnEvent> heard = new CopyOnWriteArrayList<>();
    var first = new AtomicBoolean(true);
    TurnListener broken =
        (agentId, event) -> {
          if (first.getAndSet(false)) {
            throw new Error("boom");
          }
        };
    try (var audience = started(List.of(broken, (agentId, event) -> heard.add(event)))) {
      tell(audience, 2);

      await().atMost(Duration.ofSeconds(5)).until(() -> heard.size() == 2);
    }
  }

  @Test
  void review_closing_interrupts_an_async_listener_that_is_waiting() {
    var started = new CountDownLatch(1);
    var thread = new AtomicReference<Thread>();
    TurnListener waiting =
        (agentId, event) -> {
          thread.set(Thread.currentThread());
          started.countDown();
          try {
            gate.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        };
    var audience = started(List.of(waiting.async()));
    tell(audience, 1);
    await().atMost(LIMIT).until(() -> started.getCount() == 0);

    audience.close();

    await().atMost(Duration.ofSeconds(5)).until(() -> !thread.get().isAlive());
  }

  @Test
  void review_a_stuck_async_listener_does_not_starve_another() {
    var healthy = new AtomicInteger();
    TurnListener stuck = (agentId, event) -> stick();
    TurnListener fine = (agentId, event) -> healthy.incrementAndGet();
    try (var audience = started(List.of(stuck.async(), fine.async()))) {
      for (int i = 0; i < Audience.CAPACITY; i++) {
        tell(audience, 1);
        int told = i + 1;
        if (told % 1000 == 0) {
          await().atMost(LIMIT).until(() -> healthy.get() >= Math.min(told, 4000));
        }
      }
      tell(audience, 1);
      await().atMost(Duration.ofSeconds(5)).until(() -> healthy.get() == Audience.CAPACITY + 1);
    }
  }

  @Test
  void an_agent_nobody_listens_to_is_not_looked_for() {
    var lookups = new AtomicInteger();
    try (var parent = started(List.of());
        var child = started(List.of())) {
      child.under(
          new Audience.Parent(
              parent,
              id -> {
                lookups.incrementAndGet();
                return Optional.empty();
              }));

      child.voice(AGENT).tell(new TurnEvent.TurnStarted(TURN));

      assertThat(child.listening()).isFalse();
    }
    assertThat(lookups).hasValue(0);
  }

  @Test
  void the_call_that_waits_is_found_once_however_much_is_told() {
    var lookups = new AtomicInteger();
    var call = CallId.of("s");
    var asker = AgentId.random();
    List<TurnEvent> heard = new CopyOnWriteArrayList<>();
    try (var parent = owning(List.of((agentId, event) -> heard.add(event)));
        var child = started(List.of())) {
      child.under(
          new Audience.Parent(
              parent,
              id -> {
                lookups.incrementAndGet();
                return Optional.of(new Audience.Caller(asker, TurnId.of(7), call));
              }));

      var voice = child.voice(AGENT);
      IntStream.range(0, 100)
          .forEach(i -> voice.tell(new TurnEvent.TextDelta(TURN, Integer.toString(i))));

      await().atMost(LIMIT).until(() -> heard.size() == 100);
    }
    // The wrapper names the parent's turn, and what is inside the subagent's.
    assertThat(heard)
        .isNotEmpty()
        .allMatch(event ->
            event instanceof TurnEvent.SubagentEvent(var turn, _, var inside)
                && turn.equals(TurnId.of(7))
                && inside.turnId().equals(TURN));
    assertThat(lookups).hasValue(1);
  }

  @Test
  void a_call_that_cannot_be_looked_for_is_logged_and_the_agents_own_listeners_hear() {
    List<TurnEvent> heard = new CopyOnWriteArrayList<>();
    try (var parent = owning(List.of((agentId, event) -> {}));
        var child = started(List.of((agentId, event) -> heard.add(event)))) {
      child.under(
          new Audience.Parent(
              parent,
              id -> {
                throw new IllegalStateException("a secret");
              }));

      child.voice(AGENT).tell(new TurnEvent.TurnStarted(TURN));

      await().atMost(LIMIT).until(() -> heard.size() == 1);
    }
    assertThat(loud())
        .singleElement()
        .satisfies(event -> {
          assertThat(event.getFormattedMessage()).contains(AGENT.value().toString());
          assertThat(event.getThrowableProxy().getMessage()).isEqualTo("a secret");
        });
  }

  @Test
  void what_a_listener_throws_is_logged_once_with_what_it_says() {
    var logger = (Logger) LoggerFactory.getLogger(Audience.class);
    var level = logger.getLevel();
    var lines = new ListAppender<ILoggingEvent>();
    lines.start();
    logger.addAppender(lines);
    logger.setLevel(Level.DEBUG);
    try (var audience =
        started(
            List.of((_, event) -> {
              throw new IllegalStateException("could not write " + event);
            }))) {
      audience.tell(AGENT, new TurnEvent.TextDelta(TURN, "the secret words"));

      await().atMost(LIMIT).until(() -> !lines.list.isEmpty());
    } finally {
      logger.setLevel(level);
      logger.detachAppender(lines);
    }
    assertThat(lines.list)
        .singleElement()
        .satisfies(line -> {
          assertThat(line.getLevel()).isEqualTo(Level.WARN);
          assertThat(line.getThrowableProxy().getMessage()).contains("the secret words");
        });
  }

  @Test
  void what_cannot_be_read_for_an_event_is_logged_by_its_kind_alone() {
    try (var audience = started(List.of((agentId, event) -> {}))) {
      audience.tellAfterCommit(
          AGENT,
          () -> {
            throw new InvalidPayloadException(
                "Unable to decode JSON", new IllegalStateException("a secret"));
          });
    }

    assertThat(loud())
        .singleElement()
        .satisfies(event -> {
          assertThat(event.getFormattedMessage())
              .contains(InvalidPayloadException.class.getName())
              .doesNotContain("a secret");
          assertThat(event.getThrowableProxy()).isNull();
        });
  }

  @Test
  void what_a_codec_says_of_an_event_it_cannot_read_for_is_logged_without_its_causes() {
    try (var audience = started(List.of((agentId, event) -> {}))) {
      audience.tellAfterCommit(
          AGENT,
          () -> {
            throw new IllegalStateException(
                "wrapped: a secret",
                new InvalidPayloadException(
                    "the key of kms-7 is gone", new IllegalStateException("a secret")));
          });
    }

    assertThat(loud())
        .singleElement()
        .satisfies(event -> {
          assertThat(event.getFormattedMessage())
              .contains("the key of kms-7 is gone")
              .doesNotContain("a secret");
          assertThat(event.getThrowableProxy()).isNull();
        });
  }

  private static Audience owning(List<TurnListener> own) {
    var audience = new Audience(TYPE, List.of(), own);
    audience.start();
    return audience;
  }
}
