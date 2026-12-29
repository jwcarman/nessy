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
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Which Pawl task is asking about each call that is still to be decided, so that an answer that
 * comes later can be given to that task.
 */
final class ApprovalTasks {

  private final JdbcClient jdbc;
  private final AgentType type;

  ApprovalTasks(JdbcTemplate operations, AgentType type) {
    this.jdbc = JdbcClient.create(operations);
    this.type = type;
  }

  /** Every attempt at a task has the same id, so writing it again changes nothing. */
  void save(AgentId agentId, IdempotencyKey key, String taskId) {
    jdbc.sql(
            """
            INSERT INTO nessy_approval_task (agent_type, agent_id, idempotency_key, task_id)
            VALUES (?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """)
        .params(type.value(), agentId.value(), key.value(), UUID.fromString(taskId))
        .update();
  }

  Optional<String> find(AgentId agentId, IdempotencyKey key) {
    return jdbc.sql(
            """
            SELECT task_id FROM nessy_approval_task
            WHERE agent_type = ? AND agent_id = ? AND idempotency_key = ?
            """)
        .params(type.value(), agentId.value(), key.value())
        .query((row, n) -> row.getString("task_id"))
        .optional();
  }

  void remove(AgentId agentId, IdempotencyKey key) {
    jdbc.sql(
            """
            DELETE FROM nessy_approval_task
            WHERE agent_type = ? AND agent_id = ? AND idempotency_key = ?
            """)
        .params(type.value(), agentId.value(), key.value())
        .update();
  }
}
