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

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.substrate.BlockingSubscription;
import org.jwcarman.substrate.NextResult;
import org.jwcarman.substrate.mailbox.MailboxExpiredException;
import org.jwcarman.substrate.mailbox.MailboxNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** One kind of agent that is asked. Closing it stops listening for answers. */
final class RunningAskHarness<I, O> implements AskHarness<I, O>, AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(RunningAskHarness.class);

  private static final Duration SHORTEST_LOOK = Duration.ofMillis(250);
  private static final Duration LONGEST_LOOK = Duration.ofDays(365);

  private final AgentType type;
  private final RunningTellHarness<I> agents;
  private final Class<O> outputType;
  private final Answers answers;
  private final Duration pause;
  private final CountDownLatch closed = new CountDownLatch(1);
  private final Set<BlockingSubscription<String>> listening = ConcurrentHashMap.newKeySet();

  /**
   * @param pause how long a listener waits before it looks again, when looking failed
   */
  RunningAskHarness(
      AgentType type,
      RunningTellHarness<I> agents,
      Class<O> outputType,
      Answers answers,
      Duration pause) {
    this.type = type;
    this.agents = agents;
    this.outputType = outputType;
    this.answers = answers;
    this.pause = pause;
  }

  @Override
  public PendingAnswer<O> ask(AgentId agentId, I input) {
    return answer(agents.save(agentId, input, answers::open));
  }

  @Override
  public PendingAnswer<O> answer(String id) {
    Objects.requireNonNull(id, "id");
    return new Pending(id);
  }

  AskOutcome<O> outcome(StoredAnswer stored) {
    return switch (stored.kind()) {
      case ANSWERED -> new AskOutcome.Answered<>(outputType.cast(stored.body()), stored.stats());
      case REFUSED -> new AskOutcome.Refused<>(stored.body(), stored.stats());
      case FAILED -> new AskOutcome.Failed<>(stored.body(), stored.stats());
    };
  }

  @Override
  public void close() {
    closed.countDown();
    listening.forEach(BlockingSubscription::cancel);
  }

  /** Empty if nothing came in the time. */
  private Optional<AskOutcome<O>> read(NextResult<String> result) {
    return switch (result) {
      case NextResult.Value<String>(var written) ->
          Optional.of(outcome(StoredAnswer.read(written)));
      case NextResult.Timeout<String>() -> Optional.empty();
      case NextResult.Expired<String>() -> expired();
      case NextResult.Deleted<String>() -> expired();
      case NextResult.Errored<String>(var cause) ->
          throw new IllegalStateException("the answer could not be looked for", cause);
      case NextResult.Completed<String>() ->
          throw new IllegalStateException("the answer could not be looked for");
      case NextResult.Cancelled<String>() ->
          throw new IllegalStateException("the application is closing");
    };
  }

  private Optional<AskOutcome<O>> expired() {
    return Optional.of(new AskOutcome.Expired<>());
  }

  /** Looks until there is an outcome to give the listener, or the harness closes. */
  private void listen(String id, Consumer<AskOutcome<O>> listener) {
    try {
      while (closed.getCount() > 0) {
        Optional<AskOutcome<O>> found = Optional.empty();
        try (var subscription = answers.find(id).subscribe()) {
          listening.add(subscription);
          try {
            // Closed since the loop's test, so perhaps before this could be cancelled.
            if (closed.getCount() == 0) {
              return;
            }
            var result = subscription.next(LONGEST_LOOK);
            if (result instanceof NextResult.Cancelled<String>) {
              return;
            }
            found = read(result);
          } finally {
            listening.remove(subscription);
          }
        } catch (MailboxNotFoundException | MailboxExpiredException e) {
          LOG.debug("{}: there is no answer to listen for", type.value(), e);
          found = expired();
        } catch (RuntimeException e) {
          LOG.warn(
              "{}: an answer could not be looked for ({}); looking again",
              type.value(),
              e.getClass().getName());
          LOG.debug("{}: looking for an answer failed", type.value(), e);
          if (closed.await(pause.toNanos(), TimeUnit.NANOSECONDS)) {
            return;
          }
        }
        if (found.isPresent()) {
          hear(listener, found.get());
          return;
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private void hear(Consumer<AskOutcome<O>> listener, AskOutcome<O> outcome) {
    try {
      listener.accept(outcome);
    } catch (RuntimeException e) {
      LOG.warn("{}: a listener for an answer threw {}", type.value(), e.getClass().getName());
      LOG.debug("{}: a listener for an answer threw", type.value(), e);
    }
  }

  private final class Pending implements PendingAnswer<O> {

    private final String id;

    private Pending(String id) {
      this.id = id;
    }

    @Override
    public String id() {
      return id;
    }

    @Override
    public Optional<AskOutcome<O>> await(Duration limit) throws InterruptedException {
      Objects.requireNonNull(limit, "limit");
      if (TransactionSynchronizationManager.isActualTransactionActive()) {
        throw new IllegalStateException(
            "an answer cannot be waited for inside a transaction: the question is not asked until"
                + " it commits");
      }
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      var shortest = limit.compareTo(SHORTEST_LOOK) < 0 ? SHORTEST_LOOK : limit;
      var look = shortest.compareTo(LONGEST_LOOK) > 0 ? LONGEST_LOOK : shortest;
      try (var subscription = answers.find(id).subscribe()) {
        var result = subscription.next(look);
        // An interrupted wait looks like one that ran out, with the thread still marked.
        if (result instanceof NextResult.Timeout<String> && Thread.interrupted()) {
          throw new InterruptedException();
        }
        return read(result);
      } catch (MailboxNotFoundException | MailboxExpiredException e) {
        LOG.debug("{}: there is no answer to wait for", type.value(), e);
        return expired();
      } catch (IllegalStateException e) {
        throw e;
      } catch (RuntimeException e) {
        // A call to the database that is interrupted fails in its own way.
        if (Thread.interrupted()) {
          throw new InterruptedException();
        }
        throw new IllegalStateException("the answer could not be looked for", e);
      }
    }

    @Override
    public void whenAnswered(Consumer<AskOutcome<O>> listener) {
      Objects.requireNonNull(listener, "listener");
      Runnable start =
          () -> Thread.ofVirtual().name("nessy-answer-listener").start(() -> listen(id, listener));
      if (TransactionSynchronizationManager.isActualTransactionActive()) {
        // The slot is not there for anybody else to see until the commit.
        TransactionSynchronizationManager.registerSynchronization(
            new TransactionSynchronization() {
              @Override
              public void afterCommit() {
                start.run();
              }
            });
      } else {
        start.run();
      }
    }
  }
}
