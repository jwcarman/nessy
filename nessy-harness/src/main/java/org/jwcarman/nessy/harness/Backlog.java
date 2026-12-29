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

import java.sql.Connection;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The inputs waiting for the turns of one kind of agent, as they were written down. Feeding an
 * agent needs a transaction and the lock.
 */
final class Backlog {

  /** The input that has its turn next. */
  record Waiting(long seq, byte[] input) {}

  private final JdbcOperations operations;
  private final JdbcClient jdbc;
  private final AgentType type;

  Backlog(JdbcTemplate operations, AgentType type) {
    this.operations = operations;
    this.jdbc = JdbcClient.create(operations);
    this.type = type;
  }

  /** Whoever holds this is the only one feeding the agent, until their transaction ends. */
  void lock(AgentId agentId) {
    // Without a transaction on this database each statement would commit alone.
    if (Boolean.TRUE.equals(operations.execute(Connection::getAutoCommit))) {
      throw new IllegalStateException(
          "the transaction manager given to TellHarnessFactory is not the one for its DataSource");
    }
    jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")
        .param("nessy-backlog/" + type.value() + "/" + agentId.value())
        .query(row -> {});
  }

  void add(AgentId agentId, byte[] input) {
    jdbc.sql("INSERT INTO nessy_backlog (agent_type, agent_id, input) VALUES (?, ?, ?)")
        .params(type.value(), agentId.value(), input)
        .update();
  }

  Optional<Waiting> front(AgentId agentId) {
    return jdbc.sql(
            """
            SELECT seq, input FROM nessy_backlog
            WHERE agent_type = ? AND agent_id = ? ORDER BY seq LIMIT 1
            """)
        .params(type.value(), agentId.value())
        .query((row, n) -> new Waiting(row.getLong("seq"), row.getBytes("input")))
        .optional();
  }

  void remove(Waiting waiting) {
    jdbc.sql("DELETE FROM nessy_backlog WHERE seq = ?").param(waiting.seq()).update();
  }

  /** Oldest first. */
  List<byte[]> all(AgentId agentId) {
    return jdbc.sql(
            "SELECT input FROM nessy_backlog WHERE agent_type = ? AND agent_id = ? ORDER BY seq")
        .params(type.value(), agentId.value())
        .query((row, n) -> row.getBytes("input"))
        .list();
  }
}
