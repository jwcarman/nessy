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

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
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

  /**
   * A call that its approver has put off, and that is not out of time. Its evidence is decoded when
   * it is asked for, so that evidence that cannot be read fails its own call alone.
   */
  record PutOff(
      AgentId agentId,
      IdempotencyKey key,
      Instant askedAt,
      Instant deadline,
      Supplier<ObjectNode> evidence) {}

  private static final String SELECT_PUT_OFF =
      """
      SELECT agent_id, idempotency_key, asked_at, deadline, evidence FROM nessy_approval_task
      WHERE agent_type = ? AND put_off AND deadline > ?
      """;

  private final JdbcClient jdbc;
  private final Codecs codecs;
  private final AgentType type;
  private final TransactionTemplate transactions;

  ApprovalTasks(JdbcTemplate operations, Codecs codecs, TransactionTemplate transactions) {
    this.jdbc = JdbcClient.create(operations);
    this.codecs = codecs;
    this.type = codecs.type();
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
                codecs.seal(saved(agentId, key), EVIDENCE.encode(evidence)))
            .query((row, n) -> read(agentId, key, row.getBytes("evidence")))
            .single());
  }

  /**
   * Marks the call as put off by its approver, and says whether there was a call to mark. A call
   * that was answered has no row.
   *
   * @param askedAt when it was put off, which the first mark of a call keeps
   * @param deadline when the request stops standing
   */
  boolean putOff(AgentId agentId, IdempotencyKey key, Instant askedAt, Instant deadline) {
    return transactions.execute(status ->
        jdbc.sql(
                    """
                    UPDATE nessy_approval_task
                    SET put_off = TRUE, asked_at = COALESCE(asked_at, ?), deadline = ?
                    WHERE agent_type = ? AND agent_id = ? AND idempotency_key = ?
                    """)
                .params(atUtc(askedAt), atUtc(deadline), type.value(), agentId.value(), key.value())
                .update()
            > 0);
  }

  /**
   * Some of the calls of every agent of this type that wait for a person, the longest waiting
   * first.
   *
   * @param after the last of those read before, if any
   * @param limit how many at most
   */
  List<PutOff> putOff(Instant now, Optional<PutOff> after, int limit) {
    var from = after.isPresent() ? " AND (asked_at, idempotency_key) > (?, ?)" : "";
    var params = new ArrayList<Object>(List.of(type.value(), atUtc(now)));
    after.ifPresent(last -> {
      params.add(atUtc(last.askedAt()));
      params.add(last.key().value());
    });
    params.add(limit);
    return jdbc.sql(SELECT_PUT_OFF + from + " ORDER BY asked_at, idempotency_key LIMIT ?")
        .params(params)
        .query((row, n) -> putOffOf(row))
        .list();
  }

  /** The calls of this agent that wait for a person. */
  List<PutOff> putOff(AgentId agentId, Instant now) {
    return jdbc.sql(SELECT_PUT_OFF + " AND agent_id = ?")
        .params(type.value(), atUtc(now), agentId.value())
        .query((row, n) -> putOffOf(row))
        .list();
  }

  private PutOff putOffOf(ResultSet row) throws SQLException {
    var evidence = row.getBytes("evidence");
    var agentId = new AgentId(row.getObject("agent_id", UUID.class));
    var key = IdempotencyKey.of(row.getObject("idempotency_key", UUID.class));
    return new PutOff(
        agentId,
        key,
        row.getObject("asked_at", OffsetDateTime.class).toInstant(),
        row.getObject("deadline", OffsetDateTime.class).toInstant(),
        () -> read(agentId, key, evidence));
  }

  private Saved saved(AgentId agentId, IdempotencyKey key) {
    return new Saved.Evidence(type.value(), agentId.value(), key.value());
  }

  private ObjectNode read(AgentId agentId, IdempotencyKey key, byte[] sealed) {
    return EVIDENCE.decode(codecs.open(saved(agentId, key), sealed));
  }

  private static OffsetDateTime atUtc(Instant instant) {
    return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
  }

  Optional<Asking> find(AgentId agentId, IdempotencyKey key) {
    return jdbc.sql(
            """
            SELECT task_id, evidence FROM nessy_approval_task
            WHERE agent_type = ? AND agent_id = ? AND idempotency_key = ?
            """)
        .params(type.value(), agentId.value(), key.value())
        .query((row, n) ->
            new Asking(row.getString("task_id"), read(agentId, key, row.getBytes("evidence"))))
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
