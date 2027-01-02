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
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The inputs waiting for the turns of one kind of agent, as they were written down, each in its
 * place: the lowest has its turn next. Adding, and feeding an agent, need a transaction and the
 * lock.
 */
final class Backlog {

  private static final String IN_ORDER =
      """
      SELECT id, place, input, arrived_at, recipient_kind, recipient FROM nessy_backlog
      WHERE agent_type = ? AND agent_id = ? ORDER BY place, id\
      """;

  /** PostgreSQL's code for a statement sent after one has failed. */
  private static final String IN_FAILED_TRANSACTION = "25P02";

  /**
   * An input that waits.
   *
   * @param opened reads the input as it was written down. It is not read until it is asked for, so
   *     that one that cannot be read fails where something can be done about it.
   * @param recipient who its turn owes an outcome, with its bytes as they are saved, or null
   */
  record Waiting(
      UUID id, long place, Supplier<byte[]> opened, Instant arrivedAt, StoredRecipient recipient) {

    byte[] input() {
      return opened.get();
    }
  }

  private final JdbcOperations operations;
  private final JdbcClient jdbc;
  private final DataSource dataSource;
  private final Codecs codecs;
  private final AgentType type;

  Backlog(JdbcTemplate operations, Codecs codecs) {
    this.operations = operations;
    this.jdbc = JdbcClient.create(operations);
    this.dataSource = bound(operations.getDataSource());
    this.codecs = codecs;
    this.type = codecs.type();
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

  /** Whether a statement has failed in the transaction, so that it takes no more. */
  boolean isAborted() {
    try {
      jdbc.sql("SELECT 1").query(Integer.class).single();
      return false;
    } catch (DataAccessException e) {
      // The driver puts the statement that failed first among the causes, so each one is looked at.
      for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
        if (cause instanceof SQLException sql && IN_FAILED_TRANSACTION.equals(sql.getSQLState())) {
          return true;
        }
      }
      throw e;
    }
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
   * Puts an input behind all that wait.
   *
   * @param recipient who its turn owes an outcome, or null if nobody
   * @return the id the input was given
   */
  UUID add(AgentId agentId, byte[] input, Instant arrivedAt, StoredRecipient recipient) {
    var last = place("SELECT max(place)", agentId);
    return insert(agentId, last.map(place -> place + 1).orElse(1L), input, arrivedAt, recipient);
  }

  /**
   * Puts an input, which owes nobody, ahead of all that wait.
   *
   * @return the id the input was given
   */
  UUID addFirst(AgentId agentId, byte[] input, Instant arrivedAt) {
    var first = place("SELECT min(place)", agentId);
    return insert(agentId, first.map(place -> place - 1).orElse(1L), input, arrivedAt, null);
  }

  /** The highest or the lowest place in use, or nothing if no input waits. */
  private Optional<Long> place(String which, AgentId agentId) {
    return jdbc.sql(which + " FROM nessy_backlog WHERE agent_type = ? AND agent_id = ?")
        .params(type.value(), agentId.value())
        .query((row, n) -> Optional.ofNullable(row.getObject(1, Long.class)))
        .single();
  }

  /**
   * Puts an input in a place, which the caller has worked out under the lock.
   *
   * @return the id the input was given
   */
  UUID insert(
      AgentId agentId, long place, byte[] input, Instant arrivedAt, StoredRecipient recipient) {
    var id = Ids.next();
    jdbc.sql(
            """
            INSERT INTO nessy_backlog
              (id, agent_type, agent_id, place, input, arrived_at, recipient_kind, recipient)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """)
        .params(
            id,
            type.value(),
            agentId.value(),
            place,
            codecs.seal(new Saved.Input(type.value(), agentId.value(), id), input),
            OffsetDateTime.ofInstant(arrivedAt, ZoneOffset.UTC),
            recipient == null ? null : recipient.kind(),
            recipient == null
                ? null
                : codecs.seal(
                    new Saved.Recipient(type.value(), agentId.value(), id), recipient.body()))
        .update();
    return id;
  }

  Optional<Waiting> front(AgentId agentId) {
    return jdbc.sql(IN_ORDER + " LIMIT 1")
        .params(type.value(), agentId.value())
        .query((row, n) -> waitingOf(agentId, row))
        .optional();
  }

  /** All that wait, the next first. */
  List<Waiting> waiting(AgentId agentId) {
    return jdbc.sql(IN_ORDER)
        .params(type.value(), agentId.value())
        .query((row, n) -> waitingOf(agentId, row))
        .list();
  }

  private Waiting waitingOf(AgentId agentId, ResultSet row) throws SQLException {
    var named = row.getString("recipient_kind");
    var id = row.getObject("id", UUID.class);
    var input = row.getBytes("input");
    var saved = new Saved.Input(type.value(), agentId.value(), id);
    return new Waiting(
        id,
        row.getLong("place"),
        () -> codecs.open(saved, input),
        row.getObject("arrived_at", OffsetDateTime.class).toInstant(),
        named == null ? null : new StoredRecipient(named, row.getBytes("recipient")));
  }

  void remove(Waiting waiting) {
    jdbc.sql("DELETE FROM nessy_backlog WHERE id = ?").param(waiting.id()).update();
  }

  /** Removes as many as {@code count} of those at the front. */
  void removeOldest(AgentId agentId, int count) {
    jdbc.sql(
            """
            DELETE FROM nessy_backlog WHERE id IN (
              SELECT id FROM nessy_backlog WHERE agent_type = ? AND agent_id = ?
              ORDER BY place, id LIMIT ?)
            """)
        .params(type.value(), agentId.value(), count)
        .update();
  }

  /** Gives a row another place, and leaves the rest of it as it is. */
  void move(Waiting waiting, long place) {
    jdbc.sql("UPDATE nessy_backlog SET place = ? WHERE id = ?")
        .params(place, waiting.id())
        .update();
  }

  /** Every input that waits, as it was written down, the next first. */
  List<byte[]> all(AgentId agentId) {
    return waiting(agentId).stream().map(Waiting::input).toList();
  }

  /** How many inputs wait for this agent's turns. */
  int count(AgentId agentId) {
    return jdbc.sql("SELECT count(*) FROM nessy_backlog WHERE agent_type = ? AND agent_id = ?")
        .params(type.value(), agentId.value())
        .query(Integer.class)
        .single();
  }
}
