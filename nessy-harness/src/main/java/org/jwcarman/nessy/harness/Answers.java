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
import java.util.UUID;
import java.util.function.Supplier;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.substrate.mailbox.Mailbox;
import org.jwcarman.substrate.mailbox.MailboxExpiredException;
import org.jwcarman.substrate.mailbox.MailboxFactory;
import org.jwcarman.substrate.mailbox.MailboxFullException;
import org.jwcarman.substrate.mailbox.MailboxNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The slots of one kind of agent: which of them each turn that was asked for has still to fill, and
 * the mailbox that holds each answer.
 */
final class Answers {

  private static final Logger LOG = LoggerFactory.getLogger(Answers.class);

  private final JdbcClient jdbc;
  private final AgentType type;
  private final TransactionTemplate transactions;
  private final MailboxFactory mailboxes;
  private final Duration kept;

  /**
   * @param mailboxes where the answers are, or null if this factory was given none
   * @param kept how long an answer is kept, counted from when it is asked for
   */
  Answers(
      JdbcTemplate operations,
      AgentType type,
      TransactionTemplate transactions,
      MailboxFactory mailboxes,
      Duration kept) {
    this.jdbc = JdbcClient.create(operations);
    this.type = type;
    this.transactions = transactions;
    this.mailboxes = mailboxes;
    this.kept = kept;
  }

  /**
   * Opens a slot and removes it again, so that a mailbox that cannot be made is found before a
   * question is asked.
   *
   * @throws IllegalArgumentException if the mailboxes will not keep an answer that long
   */
  void probe() {
    try {
      transactions.executeWithoutResult(status -> create("probe-" + UUID.randomUUID()).delete());
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(
          type.value()
              + " keeps answers for "
              + kept
              + ", which the mailboxes will not allow ("
              + e.getMessage()
              + "): set substrate.mailbox.max-ttl",
          e);
    }
  }

  /** A new slot, made in the caller's transaction. */
  String open() {
    var id = UUID.randomUUID().toString();
    create(id);
    return id;
  }

  /** How many questions of this type of agent are waiting for a turn or for their answer. */
  int unanswered() {
    return jdbc.sql(
            """
            SELECT (SELECT count(*) FROM nessy_backlog
                    WHERE agent_type = :type AND answer_to IS NOT NULL)
                 + (SELECT count(*) FROM nessy_asked WHERE agent_type = :type)
            """)
        .param("type", type.value())
        .query(Integer.class)
        .single();
  }

  Mailbox<String> find(String id) {
    return mailboxes().connect(name(id), String.class);
  }

  /** Notes that this turn has a slot to fill. In the transaction that starts the turn. */
  void owe(AgentId agentId, TurnId turn, String id) {
    jdbc.sql("INSERT INTO nessy_asked (agent_type, agent_id, turn, answer_to) VALUES (?, ?, ?, ?)")
        .params(type.value(), agentId.value(), turn.value(), id)
        .update();
  }

  /**
   * Fills the slot of a turn that is over. Does nothing for a turn that owes none. A second
   * delivery is dropped, and so is one that has no place to go. Anything else that fails is thrown,
   * and the turn still owes its answer.
   */
  void deliver(AgentId agentId, TurnId turn, Supplier<StoredAnswer> answer) {
    transactions.executeWithoutResult(status ->
        jdbc.sql(
                """
                DELETE FROM nessy_asked WHERE agent_type = ? AND agent_id = ? AND turn = ?
                RETURNING answer_to
                """)
            .params(type.value(), agentId.value(), turn.value())
            .query(String.class)
            .optional()
            .ifPresent(id -> fill(agentId, id, answer.get())));
  }

  private void fill(AgentId agentId, String id, StoredAnswer answer) {
    try {
      find(id).deliver(answer.written());
    } catch (MailboxFullException e) {
      LOG.debug("{}/{}: already answered", type.value(), agentId.value(), e);
    } catch (MailboxExpiredException | MailboxNotFoundException e) {
      LOG.warn(
          "{}/{}: the answer has no place to go ({})",
          type.value(),
          agentId.value(),
          e.getClass().getName());
    }
  }

  private Mailbox<String> create(String id) {
    return mailboxes().create(name(id), String.class, kept);
  }

  private MailboxFactory mailboxes() {
    if (mailboxes == null) {
      throw new IllegalStateException(type.value() + " needs a MailboxFactory to answer");
    }
    return mailboxes;
  }

  private String name(String id) {
    return "nessy-answer/" + type.value() + "/" + id;
  }
}
