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

import java.util.Optional;
import java.util.UUID;
import org.jwcarman.codec.Codec;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.ObjectNode;

/**
 * Which Pawl task is asking about each call that is still to be decided, and the evidence it asks
 * with, so that an answer that comes later can be given to that task and saved with that evidence.
 */
final class ApprovalTasks {

  private static final Codec<ObjectNode> EVIDENCE = StoredJson.CODECS.create(ObjectNode.class);

  /** What was saved of a call that is still to be decided. */
  record Asking(String taskId, ObjectNode evidence) {}

  private final JdbcClient jdbc;
  private final AgentType type;
  private final TransactionTemplate transactions;

  ApprovalTasks(JdbcTemplate operations, AgentType type, TransactionTemplate transactions) {
    this.jdbc = JdbcClient.create(operations);
    this.type = type;
    this.transactions = transactions;
  }

  /**
   * Saves the evidence that a task is about to ask with, unless an earlier attempt has already
   * saved some, and returns what is saved. Every attempt at a task has the same id.
   */
  ObjectNode save(AgentId agentId, IdempotencyKey key, String taskId, ObjectNode evidence) {
    return transactions.execute(status ->
        jdbc.sql(
                """
                INSERT INTO nessy_approval_task
                  (agent_type, agent_id, idempotency_key, task_id, evidence)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (agent_type, agent_id, idempotency_key)
                DO UPDATE SET task_id = EXCLUDED.task_id
                RETURNING evidence
                """)
            .params(
                type.value(),
                agentId.value(),
                key.value(),
                UUID.fromString(taskId),
                EVIDENCE.encode(evidence))
            .query((row, n) -> EVIDENCE.decode(row.getBytes("evidence")))
            .single());
  }

  /**
   * Marks the call as put off by its approver, and says whether there was a call to mark. A call
   * that was answered has no row.
   */
  boolean putOff(AgentId agentId, IdempotencyKey key) {
    return transactions.execute(status ->
        jdbc.sql(
                    """
                    UPDATE nessy_approval_task SET put_off = TRUE
                    WHERE agent_type = ? AND agent_id = ? AND idempotency_key = ?
                    """)
                .params(type.value(), agentId.value(), key.value())
                .update()
            > 0);
  }

  Optional<Asking> find(AgentId agentId, IdempotencyKey key) {
    return jdbc.sql(
            """
            SELECT task_id, evidence FROM nessy_approval_task
            WHERE agent_type = ? AND agent_id = ? AND idempotency_key = ?
            """)
        .params(type.value(), agentId.value(), key.value())
        .query((row, n) ->
            new Asking(row.getString("task_id"), EVIDENCE.decode(row.getBytes("evidence"))))
        .optional();
  }

  /** Which call a task is asking about, if it is asking about one. */
  Optional<IdempotencyKey> askedBy(AgentId agentId, String taskId) {
    return jdbc.sql(
            """
            SELECT idempotency_key FROM nessy_approval_task
            WHERE agent_type = ? AND agent_id = ? AND task_id = ?
            """)
        .params(type.value(), agentId.value(), UUID.fromString(taskId))
        .query((row, n) -> IdempotencyKey.of(row.getObject("idempotency_key", UUID.class)))
        .optional();
  }

  void remove(AgentId agentId, IdempotencyKey key) {
    transactions.executeWithoutResult(status ->
        jdbc.sql(
                """
                DELETE FROM nessy_approval_task
                WHERE agent_type = ? AND agent_id = ? AND idempotency_key = ?
                """)
            .params(type.value(), agentId.value(), key.value())
            .update());
  }
}
