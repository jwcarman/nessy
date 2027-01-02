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
import org.jwcarman.nessy.api.TurnId;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The turns of one kind of agent that owe an outcome, and to whom. */
final class Owed {

  private final JdbcClient jdbc;
  private final Codecs codecs;
  private final AgentType type;

  Owed(JdbcOperations operations, Codecs codecs) {
    this.jdbc = JdbcClient.create(operations);
    this.codecs = codecs;
    this.type = codecs.type();
  }

  /**
   * Notes that this turn owes its outcome. In the transaction that starts the turn.
   *
   * @param input the id of the input the recipient came with
   * @param recipient with its bytes as the backlog saved them, which stay as they are
   */
  void add(AgentId agentId, TurnId turn, UUID input, StoredRecipient recipient) {
    jdbc.sql(
            """
            INSERT INTO nessy_owed
              (agent_type, agent_id, turn, input_id, recipient_kind, recipient)
            VALUES (?, ?, ?, ?, ?, ?)
            """)
        .params(
            type.value(), agentId.value(), turn.value(), input, recipient.kind(), recipient.body())
        .update();
  }

  /** Who is owed the outcome of this turn, with its bytes as they were written down. */
  Optional<StoredRecipient> find(AgentId agentId, TurnId turn) {
    return jdbc.sql(
            """
            SELECT input_id, recipient_kind, recipient FROM nessy_owed
            WHERE agent_type = ? AND agent_id = ? AND turn = ?
            """)
        .params(type.value(), agentId.value(), turn.value())
        .query((row, n) ->
            new StoredRecipient(
                row.getString("recipient_kind"),
                codecs.open(
                    new Saved.Recipient(
                        type.value(), agentId.value(), row.getObject("input_id", UUID.class)),
                    row.getBytes("recipient"))))
        .optional();
  }

  boolean remove(AgentId agentId, TurnId turn) {
    return jdbc.sql("DELETE FROM nessy_owed WHERE agent_type = ? AND agent_id = ? AND turn = ?")
            .params(type.value(), agentId.value(), turn.value())
            .update()
        > 0;
  }

  /** How many outcomes that the application is to be handed are still owed, or to be owed. */
  int owedToApplication() {
    return outstanding(StoredRecipient.APPLICATION);
  }

  /** How many outcomes that calls of other agents are to be given are still owed, or to be owed. */
  int owedToCalls() {
    return outstanding(StoredRecipient.CALL);
  }

  private int outstanding(String kind) {
    return jdbc.sql(
            """
            SELECT (SELECT count(*) FROM nessy_backlog
                    WHERE agent_type = :type AND recipient_kind = :kind)
                 + (SELECT count(*) FROM nessy_owed
                    WHERE agent_type = :type AND recipient_kind = :kind)
            """)
        .param("type", type.value())
        .param("kind", kind)
        .query(Integer.class)
        .single();
  }
}
