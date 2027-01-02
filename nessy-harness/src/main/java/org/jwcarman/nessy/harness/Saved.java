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

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * One thing that is saved: whose it is and what tells its row from any other, and not what is in
 * it. An application's encryption is given one for each value it encrypts or decrypts, so that what
 * was encrypted for one place is refused in any other.
 *
 * <p>With {@code EnvelopeCodec} from {@code codec-crypto}:
 *
 * <pre>{@code
 * EnvelopeCodec.builder(keys).buildBoundFactory(Saved::toBytes)
 * }</pre>
 */
public sealed interface Saved {

  /** The agent type it belongs to. */
  String agentType();

  /** The agent it belongs to. */
  UUID agentId();

  /** An input that waits for its turn. */
  record Input(String agentType, UUID agentId, UUID inputId) implements Saved {}

  /**
   * Who is owed the outcome of a turn.
   *
   * @param inputId the id of the input it came with, which stays the same when the turn begins
   */
  record Recipient(String agentType, UUID agentId, UUID inputId) implements Saved {}

  /**
   * What an agent was told, said, was given back or was shown.
   *
   * @param hash the hash it is filed under, which is of the content before it is encrypted
   */
  record Content(String agentType, UUID agentId, String hash) implements Saved {}

  /** One fact about an agent. */
  record Fact(String agentType, UUID agentId, UUID factId) implements Saved {}

  /**
   * The evidence an approver is asked with.
   *
   * @param key the idempotency key of the call that waits for approval
   */
  record Evidence(String agentType, UUID agentId, UUID key) implements Saved {}

  /** A summary of an agent's older turns. */
  record Summary(String agentType, UUID agentId, UUID summaryId) implements Saved {}

  /**
   * What took one of the agent's state machines to this version.
   *
   * @param stateMachine the name of the state machine
   */
  record Event(String agentType, UUID agentId, String stateMachine, int version) implements Saved {}

  /**
   * Where one of the agent's state machines was at this version.
   *
   * @param stateMachine the name of the state machine
   */
  record Snapshot(String agentType, UUID agentId, String stateMachine, int version)
      implements Saved {}

  /**
   * Work that one of the agent's state machines asked to have done.
   *
   * @param stateMachine the name of the state machine
   */
  record Task(String agentType, UUID agentId, String stateMachine, UUID taskId) implements Saved {}

  /**
   * All of this in bytes, for encryption to check. No two things that are saved have the same
   * bytes. They do not change, because what was encrypted with them is only read with them.
   */
  default byte[] toBytes() {
    return switch (this) {
      case Input(var type, var agent, var input) -> joined("nessy.input", type, agent, input);
      case Recipient(var type, var agent, var input) ->
          joined("nessy.recipient", type, agent, input);
      case Content(var type, var agent, var hash) -> joined("nessy.content", type, agent, hash);
      case Fact(var type, var agent, var fact) -> joined("nessy.fact", type, agent, fact);
      case Evidence(var type, var agent, var key) -> joined("nessy.evidence", type, agent, key);
      case Summary(var type, var agent, var summary) ->
          joined("nessy.summary", type, agent, summary);
      case Event(var type, var agent, var machine, var version) ->
          joined("nessy.event", type, agent, machine, version);
      case Snapshot(var type, var agent, var machine, var version) ->
          joined("nessy.snapshot", type, agent, machine, version);
      case Task(var type, var agent, var machine, var task) ->
          joined("nessy.task", type, agent, machine, task);
    };
  }

  /** Each part after its length, or "a" and "bc" would be the same as "ab" and "c". */
  private static byte[] joined(Object... parts) {
    var joined = new ByteArrayOutputStream();
    for (Object part : parts) {
      byte[] bytes = part.toString().getBytes(StandardCharsets.UTF_8);
      joined.writeBytes(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
      joined.writeBytes(bytes);
    }
    return joined.toByteArray();
  }
}
