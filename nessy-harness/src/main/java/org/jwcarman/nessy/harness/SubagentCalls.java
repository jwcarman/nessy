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

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.backend.effect.AgentEffect;
import org.jwcarman.nessy.engine.agent.OutstandingAction;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.tool.Tool;
import org.jwcarman.varve.tool.ToolSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The calls of one kind of agent that wait for another agent, which delivers its outcome to them.
 *
 * <p>Locks are taken in one order. A call is asked with the caller's backlog locked, and then that
 * of the agent asked, which is a new one that nobody else knows. An outcome is delivered with only
 * the caller's backlog locked, never that of the agent that was asked. So nobody who holds the lock
 * of an agent that was asked goes on to lock the one that asked it.
 */
final class SubagentCalls {

  /**
   * A subagent as a tool of this agent.
   *
   * <p>Its calls are never made through the toolbox.
   */
  record Subagent(SubagentHarness<?, ?> agent) implements ToolSource {

    RunningSubagentHarness<?, ?> running() {
      return (RunningSubagentHarness<?, ?>) agent;
    }

    String name() {
      return running().descriptor().name();
    }

    @Override
    public List<Tool> tools() {
      ToolDescriptor descriptor = running().descriptor();
      return List.of(
          new Tool() {
            @Override
            public ToolDescriptor descriptor() {
              return descriptor;
            }

            @Override
            public ToolResult call(Block.ToolCall call) {
              throw new UnsupportedOperationException(
                  "a call to " + descriptor.name() + " is put to another agent");
            }
          });
    }
  }

  /** A call that waits for an outcome. */
  record Open(AgentId agentId, String taskId, TurnId turn, Seq requestSeq, CallId callId) {}

  private final JdbcClient jdbc;
  private final AgentType type;
  private final TransactionTemplate transactions;
  private final Backlog backlog;
  private final Map<String, Subagent> subagents;
  private final Function<AgentId, AgentState> states;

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
   * @param ask asks the other agent, and saves who is owed its outcome
   */
  void begin(AgentId agentId, AgentEffect.CallTool effect, String taskId, Runnable ask) {
    var key = effect.idempotencyKey().value();
    var failed =
        transactions.<RuntimeException>execute(status -> {
          backlog.lock(agentId);
          // A late attempt could otherwise ask again, once the call is finished and its row gone.
          if (!isWaitedFor(agentId, effect)) {
            return null;
          }
          int added =
              jdbc.sql(
                      """
                      INSERT INTO nessy_subagent_call (idempotency_key, agent_type, agent_id, task_id,
                        turn, request_seq, call_id) VALUES (?, ?, ?, ?, ?, ?, ?)
                      ON CONFLICT DO NOTHING
                      """)
                  .params(
                      key,
                      type.value(),
                      agentId.value(),
                      UUID.fromString(taskId),
                      effect.turn().value(),
                      effect.requestSeq().value(),
                      effect.callId().value())
                  .update();
          if (added == 1) {
            // Giving up takes no backlog lock. The insert waits for one that is removing the row,
            // and
            // the call may be over by now.
            if (!isWaitedFor(agentId, effect)) {
              status.setRollbackOnly();
              return null;
            }
            try {
              ask.run();
            } catch (RuntimeException e) {
              status.setRollbackOnly();
              return e;
            }
          }
          return null;
        });
    // Thrown out here, as Spring logs what is thrown inside, and it may quote the input.
    if (failed != null) {
      throw failed;
    }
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

  /** The call with this key of this type of agent, if it still waits for an outcome. */
  Optional<Open> waiting(IdempotencyKey key) {
    return jdbc.sql(
            """
            SELECT agent_id, task_id, turn, request_seq, call_id FROM nessy_subagent_call
            WHERE agent_type = ? AND idempotency_key = ?
            """)
        .params(type.value(), key.value())
        .query((row, n) ->
            new Open(
                new AgentId(row.getObject("agent_id", UUID.class)),
                row.getString("task_id"),
                new TurnId(row.getLong("turn")),
                Seq.of(row.getLong("request_seq")),
                CallId.of(row.getString("call_id"))))
        .optional();
  }
}
