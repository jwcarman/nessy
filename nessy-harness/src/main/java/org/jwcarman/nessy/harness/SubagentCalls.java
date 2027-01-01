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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.backend.effect.AgentEffect;
import org.jwcarman.nessy.engine.agent.OutstandingAction;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.substrate.BlockingSubscription;
import org.jwcarman.substrate.NextResult;
import org.jwcarman.substrate.mailbox.MailboxExpiredException;
import org.jwcarman.substrate.mailbox.MailboxNotFoundException;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.tool.Tool;
import org.jwcarman.varve.tool.ToolSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The calls of one kind of agent that wait for another agent: what they are, and who listens for
 * the answers. Every server with the harness listens for every open call.
 *
 * <p>Locks are taken in one order. A call is asked with the caller's backlog locked, and then that
 * of the agent asked, which is a new one that nobody else knows. Nobody who holds the lock of an
 * agent that was asked goes on to lock the one that asked it.
 */
final class SubagentCalls {

  /**
   * Another agent as a tool of this one. The model is shown the shape of what that agent is asked.
   *
   * <p>Its calls are never made through the toolbox.
   */
  record Subagent(String name, String description, AskHarness<?, ?> agent) implements ToolSource {

    RunningAskHarness<?, ?> running() {
      return (RunningAskHarness<?, ?>) agent;
    }

    @Override
    public List<Tool> tools() {
      var descriptor = new ToolDescriptor(name, description, running().inputShape().schema());
      return List.of(
          new Tool() {
            @Override
            public ToolDescriptor descriptor() {
              return descriptor;
            }

            @Override
            public ToolResult call(Block.ToolCall call) {
              throw new UnsupportedOperationException(
                  "a call to " + name + " is put to another agent");
            }
          });
    }
  }

  /**
   * A call that waits for an answer.
   *
   * @param answerId the slot of the other agent that the answer comes to
   */
  record Open(
      IdempotencyKey key,
      AgentId agentId,
      String taskId,
      TurnId turn,
      Seq requestSeq,
      CallId callId,
      String tool,
      String answerId) {}

  /** What was found in a slot, or null in it if nothing is there any more. */
  private record Found(StoredAnswer stored) {}

  private static final Logger LOG = LoggerFactory.getLogger(SubagentCalls.class);

  private static final Duration LONGEST_LOOK = Duration.ofDays(365);

  private static final String UNREADABLE = "its answer could not be read";

  private final JdbcClient jdbc;
  private final AgentType type;
  private final TransactionTemplate transactions;
  private final Backlog backlog;
  private final Map<String, Subagent> subagents;
  private final Function<AgentId, AgentState> states;
  private final CountDownLatch closed = new CountDownLatch(1);
  private final Map<IdempotencyKey, Thread> listening = new ConcurrentHashMap<>();
  private final Set<BlockingSubscription<String>> subscriptions = ConcurrentHashMap.newKeySet();
  private final Set<IdempotencyKey> unreadable = ConcurrentHashMap.newKeySet();
  private Thread looking;

  /** Run after a call has been asked and saved. */
  volatile Runnable afterBegin = () -> {};

  SubagentCalls(
      JdbcTemplate operations,
      AgentType type,
      TransactionTemplate transactions,
      Backlog backlog,
      Map<String, Subagent> subagents,
      Function<AgentId, AgentState> states) {
    this.jdbc = JdbcClient.create(operations);
    this.type = type;
    this.transactions = transactions;
    this.backlog = backlog;
    this.subagents = Map.copyOf(subagents);
    this.states = states;
  }

  /** The agent that a tool of this name is, if it is one. */
  Optional<Subagent> find(String tool) {
    return Optional.ofNullable(subagents.get(tool));
  }

  /**
   * Asks once, however often the call is tried, and not at all if the call is no longer waited for.
   * The question and the row are saved together or not at all.
   *
   * @param ask asks the other agent, and gives the slot its answer comes to
   */
  void begin(AgentId agentId, AgentEffect.CallTool effect, String taskId, Supplier<String> ask) {
    var key = effect.idempotencyKey().value();
    transactions.executeWithoutResult(status -> {
      backlog.lock(agentId);
      // A late attempt could otherwise ask again, once the call is finished and its row gone.
      if (!isWaitedFor(agentId, effect)) {
        return;
      }
      int added =
          jdbc.sql(
                  """
                  INSERT INTO nessy_subagent_call (idempotency_key, agent_type, agent_id, task_id,
                    turn, request_seq, call_id, tool) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                  ON CONFLICT DO NOTHING
                  """)
              .params(
                  key,
                  type.value(),
                  agentId.value(),
                  UUID.fromString(taskId),
                  effect.turn().value(),
                  effect.requestSeq().value(),
                  effect.callId().value(),
                  effect.toolName().value())
              .update();
      if (added == 1) {
        // Giving up takes no backlog lock. The insert waits for one that is removing the row, and
        // the call may be over by now.
        if (!isWaitedFor(agentId, effect)) {
          status.setRollbackOnly();
          return;
        }
        jdbc.sql("UPDATE nessy_subagent_call SET answer_id = ? WHERE idempotency_key = ?")
            .params(ask.get(), key)
            .update();
      }
    });
    afterBegin.run();
  }

  private boolean isWaitedFor(AgentId agentId, AgentEffect.CallTool effect) {
    return AgentTasks.isDue(
        states.apply(agentId),
        effect.turn(),
        effect.requestSeq(),
        effect.callId(),
        OutstandingAction.Phase.RUNNING);
  }

  /** Which call a task is waiting for another agent about, if it is. */
  Optional<IdempotencyKey> heldBy(AgentId agentId, String taskId) {
    return jdbc.sql(
            """
            SELECT idempotency_key FROM nessy_subagent_call
            WHERE agent_type = ? AND agent_id = ? AND task_id = ?
            """)
        .params(type.value(), agentId.value(), UUID.fromString(taskId))
        .query((row, n) -> IdempotencyKey.of(row.getObject("idempotency_key", UUID.class)))
        .optional();
  }

  /** Forgets a call, and says whether there was anything to forget. */
  boolean remove(IdempotencyKey key) {
    return transactions.execute(status ->
        jdbc.sql("DELETE FROM nessy_subagent_call WHERE idempotency_key = ?")
                .param(key.value())
                .update()
            > 0);
  }

  /** What an answer means, as the agent that gave it would tell whoever asked. */
  AskOutcome<?> outcome(String tool, StoredAnswer stored) {
    return subagents.get(tool).running().outcome(stored);
  }

  /**
   * Looks for open calls this often, and listens to the answer of each. Does nothing for an agent
   * that has no subagents, or if it is looking already.
   *
   * @param finish gives an answer to its call, with null if the answer is not there any more. If it
   *     leaves the call open, it is called again.
   */
  void listen(Duration every, BiConsumer<Open, StoredAnswer> finish) {
    if (subagents.isEmpty() || looking != null) {
      return;
    }
    looking = Thread.ofVirtual().name("nessy-subagent-calls").start(() -> look(every, finish));
  }

  /** How many open calls are being listened to. */
  int listening() {
    return listening.size();
  }

  /** Stops looking and listening, and waits for any answer that is being given to its call. */
  void close() {
    closed.countDown();
    // Before anything that an interrupt can cut short. One that subscribes later sees it is closed.
    subscriptions.forEach(BlockingSubscription::cancel);
    try {
      if (looking != null) {
        // First, so that no more listeners are started.
        looking.join();
      }
      for (Thread listener : List.copyOf(listening.values())) {
        listener.join();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private boolean isClosed() {
    return closed.getCount() == 0;
  }

  private void look(Duration every, BiConsumer<Open, StoredAnswer> finish) {
    try {
      do {
        try {
          open().forEach(call -> listenTo(call, finish));
        } catch (RuntimeException | Error e) {
          // Nothing else looks, so nothing may end the looking.
          failed("open calls could not be looked for", e);
        }
      } while (!closed.await(every.toNanos(), TimeUnit.NANOSECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** Only the looker's thread starts listeners, so one is started for each call. */
  private void listenTo(Open call, BiConsumer<Open, StoredAnswer> finish) {
    var subagent = subagents.get(call.tool());
    // One that this server does not have is left for one that does.
    if (subagent == null || listening.containsKey(call.key())) {
      return;
    }
    var listener =
        Thread.ofVirtual()
            .name("nessy-subagent-listener")
            .unstarted(() -> {
              try {
                hear(call, subagent.running().answers())
                    .ifPresent(found -> give(call, found, finish));
              } finally {
                listening.remove(call.key());
              }
            });
    listening.put(call.key(), listener);
    listener.start();
  }

  /** Waits for what is in a slot. Empty if it is to be looked for again. */
  private Optional<Found> hear(Open call, Answers answers) {
    try (var subscription = answers.find(call.answerId()).subscribe()) {
      subscriptions.add(subscription);
      try {
        // Closed since the call was found, so perhaps before this could be cancelled.
        if (isClosed()) {
          return Optional.empty();
        }
        return switch (subscription.next(LONGEST_LOOK)) {
          case NextResult.Value<String>(var written) -> Optional.of(read(call, written));
          case NextResult.Expired<String>() -> Optional.of(new Found(null));
          case NextResult.Deleted<String>() -> Optional.of(new Found(null));
          case NextResult.Errored<String>(var cause) ->
              throw new IllegalStateException("the answer could not be looked for", cause);
          case NextResult.Timeout<String>() -> Optional.empty();
          case NextResult.Completed<String>() -> Optional.empty();
          case NextResult.Cancelled<String>() -> Optional.empty();
        };
      } finally {
        subscriptions.remove(subscription);
      }
    } catch (MailboxNotFoundException | MailboxExpiredException e) {
      LOG.debug("{}/{}: there is no answer to listen for", type.value(), call.agentId().value(), e);
      return Optional.of(new Found(null));
    } catch (RuntimeException e) {
      failed("an answer could not be looked for", e);
      return Optional.empty();
    }
  }

  private Found read(Open call, String written) {
    try {
      return new Found(StoredAnswer.read(written));
    } catch (RuntimeException e) {
      // Its message may quote what is there.
      if (unreadable.add(call.key())) {
        LOG.error(
            "{}/{}: the answer of {} cannot be read ({}); the call fails",
            type.value(),
            call.agentId().value(),
            call.tool(),
            e.getClass().getName());
      }
      return new Found(new StoredAnswer(StoredAnswer.Kind.FAILED, UNREADABLE, null));
    }
  }

  private void give(Open call, Found found, BiConsumer<Open, StoredAnswer> finish) {
    try {
      finish.accept(call, found.stored());
    } catch (RuntimeException e) {
      failed("an answer could not be given to its call", e);
    }
  }

  /** It is tried again at the next look. */
  private void failed(String what, Throwable e) {
    if (isClosed()) {
      LOG.debug("{}: {} while closing", type.value(), what, e);
      return;
    }
    LOG.warn("{}: {} ({}); trying again", type.value(), what, e.getClass().getName());
    LOG.debug("{}: {}", type.value(), what, e);
  }

  private List<Open> open() {
    return jdbc.sql(
            """
            SELECT idempotency_key, agent_id, task_id, turn, request_seq, call_id, tool, answer_id
            FROM nessy_subagent_call WHERE agent_type = ? AND answer_id IS NOT NULL
            """)
        .param(type.value())
        .query((row, n) ->
            new Open(
                IdempotencyKey.of(row.getObject("idempotency_key", UUID.class)),
                new AgentId(row.getObject("agent_id", UUID.class)),
                row.getString("task_id"),
                new TurnId(row.getLong("turn")),
                Seq.of(row.getLong("request_seq")),
                CallId.of(row.getString("call_id")),
                row.getString("tool"),
                row.getString("answer_id")))
        .list();
  }
}
