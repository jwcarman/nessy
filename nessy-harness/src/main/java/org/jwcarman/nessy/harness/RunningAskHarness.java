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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;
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

/** One kind of agent that is asked. Closing it stops listening and waiting for answers. */
final class RunningAskHarness<I, O> implements AskHarness<I, O>, AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(RunningAskHarness.class);

  private static final Duration SHORTEST_LOOK = Duration.ofMillis(250);
  private static final Duration LONGEST_LOOK = Duration.ofDays(365);
  private static final String CLOSING = "the application is closing";

  private final AgentType type;
  private final Class<I> inputType;
  private final RunningTellHarness<I> agents;
  private final Function<String, O> reading;
  private final Answers answers;
  private final Duration pause;
  private final CountDownLatch closed = new CountDownLatch(1);
  private final Set<BlockingSubscription<String>> listening = ConcurrentHashMap.newKeySet();
  private final Set<CompletableFuture<Boolean>> committing = ConcurrentHashMap.newKeySet();
  private JsonShape<I> inputShape;

  /**
   * @param reading makes the answer of what the model wrote, and throws {@link
   *     IllegalArgumentException} if that does not fit, saying why
   * @param pause how long a listener waits before it looks again, when looking failed
   */
  RunningAskHarness(
      AgentType type,
      Class<I> inputType,
      RunningTellHarness<I> agents,
      Function<String, O> reading,
      Answers answers,
      Duration pause) {
    this.type = type;
    this.inputType = inputType;
    this.agents = agents;
    this.reading = reading;
    this.answers = answers;
    this.pause = pause;
  }

  @Override
  public PendingAnswer<O> ask(AgentId agentId, I input) {
    var saved = agents.save(agentId, input, answers::open);
    // The thread may be in a transaction that the question never joined, such as one of another
    // database, whose end says nothing about the question.
    Optional<CompletableFuture<Boolean>> joined =
        saved.joined() ? whenCommitted() : Optional.empty();
    return new Pending(
        saved.slot(), joined.orElseGet(() -> CompletableFuture.completedFuture(true)));
  }

  @Override
  public PendingAnswer<O> answer(String id) {
    Objects.requireNonNull(id, "id");
    return new Pending(id, null);
  }

  /**
   * What a model is asked to write to ask this agent. It is worked out when first wanted, since
   * only an agent that is used as a tool needs it.
   *
   * @throws IllegalArgumentException if the input type cannot be described
   */
  synchronized JsonShape<I> inputShape() {
    if (inputShape == null) {
      inputShape = JsonShape.of(inputType);
    }
    return inputShape;
  }

  /**
   * Reads what a model wrote to ask this agent, and gives what asks it. That saves the question, in
   * the caller's transaction, and gives the slot of its answer.
   *
   * @throws IllegalArgumentException if what was written does not fit, saying what is wrong
   */
  Function<AgentId, String> question(String written) {
    I input = inputShape().read(written);
    return agentId -> agents.save(agentId, input, answers::open).slot();
  }

  RunningTellHarness<I> agents() {
    return agents;
  }

  Answers answers() {
    return answers;
  }

  AskOutcome<O> outcome(StoredAnswer stored) {
    return switch (stored.kind()) {
      case ANSWERED -> answered(stored);
      case REFUSED -> new AskOutcome.Refused<>(stored.body(), stored.stats());
      case FAILED -> new AskOutcome.Failed<>(stored.body(), stored.stats());
    };
  }

  /** The answer is read each time it is looked at, from what the model wrote. */
  private AskOutcome<O> answered(StoredAnswer stored) {
    try {
      return new AskOutcome.Answered<>(reading.apply(stored.body()), stored.stats());
    } catch (IllegalArgumentException e) {
      return new AskOutcome.Failed<>("the answer did not fit: " + e.getMessage(), stored.stats());
    }
  }

  @Override
  public void close() {
    closed.countDown();
    listening.forEach(BlockingSubscription::cancel);
    committing.forEach(wait -> wait.completeExceptionally(new IllegalStateException(CLOSING)));
  }

  /**
   * The end of the transaction this thread is in, if it is in one that can still be followed: true
   * once it has committed, or if nobody knows whether it did, and false once it has rolled back. An
   * end is heard of even after a commit callback that failed.
   */
  private static Optional<CompletableFuture<Boolean>> whenCommitted() {
    if (!TransactionSynchronizationManager.isSynchronizationActive()
        || !TransactionSynchronizationManager.isActualTransactionActive()) {
      return Optional.empty();
    }
    var committed = new CompletableFuture<Boolean>();
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            committed.complete(status != STATUS_ROLLED_BACK);
          }
        });
    return Optional.of(committed);
  }

  /** Empty if nothing came in the time. */
  private Optional<AskOutcome<O>> read(NextResult<String> result) {
    return switch (result) {
      case NextResult.Value<String>(var written) -> Optional.of(outcome(stored(written)));
      case NextResult.Timeout<String>() -> Optional.empty();
      case NextResult.Expired<String>() -> expired();
      case NextResult.Deleted<String>() -> expired();
      case NextResult.Errored<String>(var cause) ->
          throw new IllegalStateException("the answer could not be looked for", cause);
      case NextResult.Completed<String>() ->
          throw new IllegalStateException("the answer could not be looked for");
      case NextResult.Cancelled<String>() -> throw new IllegalStateException(CLOSING);
    };
  }

  private static StoredAnswer stored(String written) {
    try {
      return StoredAnswer.read(written);
    } catch (RuntimeException e) {
      throw new Unreadable(e);
    }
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
        } catch (Unreadable e) {
          // Looking again would find the same. Its message may quote what is there.
          LOG.error(
              "{}: an answer cannot be read ({}); nobody will hear it",
              type.value(),
              e.getCause().getClass().getName());
          return;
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

  /** What is in the slot is not an answer as it is written. */
  private static final class Unreadable extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    Unreadable(RuntimeException cause) {
      super("the answer cannot be read", cause);
    }
  }

  private final class Pending implements PendingAnswer<O> {

    private final String id;

    /**
     * The end of the transaction that asked, as {@link #whenCommitted} has it, or null if this was
     * found by its id.
     */
    private final CompletableFuture<Boolean> asking;

    private Pending(String id, CompletableFuture<Boolean> asking) {
      this.id = id;
      this.asking = asking;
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
      var left = limit.compareTo(LONGEST_LOOK) > 0 ? LONGEST_LOOK : limit;
      if (asking != null) {
        long started = System.nanoTime();
        var committed = committedWithin(left);
        if (committed.isEmpty()) {
          return Optional.empty();
        }
        if (!committed.get()) {
          return expired();
        }
        left = left.minusNanos(System.nanoTime() - started);
      }
      var look = left.compareTo(SHORTEST_LOOK) < 0 ? SHORTEST_LOOK : left;
      try (var subscription = answers.find(id).subscribe()) {
        listening.add(subscription);
        try {
          // Closed before this was there to be cancelled.
          if (closed.getCount() == 0) {
            throw new IllegalStateException(CLOSING);
          }
          var result = subscription.next(look);
          // An interrupted wait looks like one that ran out, with the thread still marked.
          if (result instanceof NextResult.Timeout<String> && Thread.interrupted()) {
            throw new InterruptedException();
          }
          return read(result);
        } finally {
          listening.remove(subscription);
        }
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

    /** Empty if the transaction that asked has not ended in the time. */
    private Optional<Boolean> committedWithin(Duration limit) throws InterruptedException {
      // A copy, so that closing ends this wait and says nothing of the transaction.
      var wait = asking.copy();
      committing.add(wait);
      try {
        // Closed before this was there to be ended.
        if (closed.getCount() == 0) {
          throw new IllegalStateException(CLOSING);
        }
        return Optional.of(wait.get(limit.toNanos(), TimeUnit.NANOSECONDS));
      } catch (TimeoutException e) {
        LOG.debug("{}: the question is not committed yet", type.value(), e);
        return Optional.empty();
      } catch (ExecutionException e) {
        throw new IllegalStateException(CLOSING, e);
      } finally {
        committing.remove(wait);
      }
    }

    @Override
    public void whenAnswered(Consumer<AskOutcome<O>> listener) {
      Objects.requireNonNull(listener, "listener");
      // The slot is not there for others to see until what made it has committed. An answer found
      // by its id may have been asked for in the caller's own transaction.
      var committed =
          asking != null
              ? asking
              : whenCommitted().orElseGet(() -> CompletableFuture.completedFuture(true));
      committed.thenAccept(happened -> {
        if (happened) {
          Thread.ofVirtual().name("nessy-answer-listener").start(() -> listen(id, listener));
        }
      });
    }
  }
}
