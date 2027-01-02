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

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The turns of one kind of agent that owe an outcome, and to whom. */
final class Owed {

  /** The recipient's bytes follow the turn as they were written down. */
  private static final byte PLAIN = 0;

  /** They follow it as the backlog saved them, which could not be read then. */
  private static final byte SEALED = 1;

  private static final int HEAD = Long.BYTES + 1;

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
   * @param recipient with its bytes as the backlog saved them. They are saved anew with the turn
   *     inside them, so that they are no use for another one. If they cannot be read here they go
   *     in as they are, to be read when the outcome is delivered.
   * @throws RuntimeException if they cannot be read or saved for the moment
   */
  void add(AgentId agentId, TurnId turn, UUID input, StoredRecipient recipient) {
    var saved = new Saved.Recipient(type.value(), agentId.value(), input);
    var body = ofTurn(saved, turn, recipient.body());
    jdbc.sql(
            """
            INSERT INTO nessy_owed
              (agent_type, agent_id, turn, input_id, recipient_kind, recipient)
            VALUES (?, ?, ?, ?, ?, ?)
            """)
        .params(type.value(), agentId.value(), turn.value(), input, recipient.kind(), body)
        .update();
  }

  /** The turn, a mark that says what follows, and the recipient's bytes, encrypted as one. */
  private byte[] ofTurn(Saved saved, TurnId turn, byte[] sealed) {
    byte mark = PLAIN;
    byte[] bytes;
    try {
      bytes = codecs.open(saved, sealed);
    } catch (RuntimeException e) {
      if (Failures.mayPass(e)) {
        throw e;
      }
      mark = SEALED;
      bytes = sealed;
    }
    return codecs.seal(
        saved,
        ByteBuffer.allocate(HEAD + bytes.length)
            .putLong(turn.value())
            .put(mark)
            .put(bytes)
            .array());
  }

  /**
   * @throws IllegalStateException if what is saved for this turn was saved for another
   */
  private byte[] writtenFor(Saved saved, TurnId turn, byte[] stored) {
    byte[] opened = codecs.open(saved, stored);
    var buffer = ByteBuffer.wrap(opened);
    if (opened.length < HEAD || buffer.getLong() != turn.value()) {
      throw new IllegalStateException("the recipient was not saved for this turn");
    }
    byte mark = buffer.get();
    var bytes = Arrays.copyOfRange(opened, HEAD, opened.length);
    return mark == SEALED ? codecs.open(saved, bytes) : bytes;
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
                writtenFor(
                    new Saved.Recipient(
                        type.value(), agentId.value(), row.getObject("input_id", UUID.class)),
                    turn,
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
