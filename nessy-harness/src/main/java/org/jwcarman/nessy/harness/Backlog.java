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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The inputs waiting for the turns of one kind of agent, as they were written down. Feeding an
 * agent needs a transaction and the lock.
 */
final class Backlog {

  /** The input that has its turn next. */
  record Waiting(
      long seq, byte[] input, Instant arrivedAt, String answerTo, StoredRecipient recipient) {}

  private final JdbcOperations operations;
  private final JdbcClient jdbc;
  private final DataSource dataSource;
  private final AgentType type;

  Backlog(JdbcTemplate operations, AgentType type) {
    this.operations = operations;
    this.jdbc = JdbcClient.create(operations);
    this.dataSource = bound(operations.getDataSource());
    this.type = type;
  }

  /** What a transaction manager binds its connection to. */
  private static DataSource bound(DataSource given) {
    return given instanceof TransactionAwareDataSourceProxy proxy
        ? Objects.requireNonNull(proxy.getTargetDataSource(), "targetDataSource")
        : given;
  }

  /**
   * Marks where the transaction can go back to, also after a statement has failed in it. It is done
   * in SQL, as not every transaction manager has savepoints. Needs a transaction.
   */
  void savepoint() {
    operations.execute("SAVEPOINT nessy_feed");
  }

  /** Undoes what was done since {@link #savepoint}, which stays. */
  void rollBackToSavepoint() {
    operations.execute("ROLLBACK TO SAVEPOINT nessy_feed");
  }

  void releaseSavepoint() {
    operations.execute("RELEASE SAVEPOINT nessy_feed");
  }

  /**
   * Whoever holds this is the only one feeding the agent, until their transaction ends.
   *
   * @throws IllegalStateException if there is no transaction, or it is not read committed
   */
  void lock(AgentId agentId) {
    // Without a transaction on this database each statement would commit alone, or not at all.
    // Asked before the first statement, which would itself bind a connection.
    if (!TransactionSynchronizationManager.hasResource(dataSource)
        || Boolean.TRUE.equals(operations.execute(Connection::getAutoCommit))) {
      throw new IllegalStateException(
          "the transaction manager given to HarnessFactory is not the one for its DataSource");
    }
    // At a higher level the transaction may not see that the agent's turn has ended, and would
    // leave an input that nothing will start.
    var isolation =
        jdbc.sql("SELECT current_setting('transaction_isolation')").query(String.class).single();
    if (!isolation.startsWith("read ")) {
      throw new IllegalStateException(
          "telling or answering an agent needs a read committed transaction, not " + isolation);
    }
    jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")
        .param("nessy-backlog/" + type.value() + "/" + agentId.value())
        .query(row -> {});
  }

  /**
   * @param answerTo the slot that its turn has to fill, or null if it was told
   * @param recipient who its turn owes an outcome, or null if nobody
   * @return the place in line the input was given
   */
  long add(
      AgentId agentId,
      byte[] input,
      Instant arrivedAt,
      String answerTo,
      StoredRecipient recipient) {
    return jdbc.sql(
            """
            INSERT INTO nessy_backlog
              (agent_type, agent_id, input, arrived_at, answer_to, recipient_type, recipient)
            VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING seq
            """)
        .params(
            type.value(),
            agentId.value(),
            input,
            OffsetDateTime.ofInstant(arrivedAt, ZoneOffset.UTC),
            answerTo,
            recipient == null ? null : recipient.type(),
            recipient == null ? null : recipient.body())
        .query(Long.class)
        .single();
  }

  Optional<Waiting> front(AgentId agentId) {
    return jdbc.sql(
            """
            SELECT seq, input, arrived_at, answer_to, recipient_type, recipient FROM nessy_backlog
            WHERE agent_type = ? AND agent_id = ? ORDER BY seq LIMIT 1
            """)
        .params(type.value(), agentId.value())
        .query((row, n) ->
            new Waiting(
                row.getLong("seq"),
                row.getBytes("input"),
                row.getObject("arrived_at", OffsetDateTime.class).toInstant(),
                row.getString("answer_to"),
                recipientOf(row)))
        .optional();
  }

  private static StoredRecipient recipientOf(ResultSet row) throws SQLException {
    var named = row.getString("recipient_type");
    return named == null ? null : new StoredRecipient(named, row.getBytes("recipient"));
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
