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

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Trajectory;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The rows of one kind of agent's turns that are over: what each did, and whether it took a path
 * its type had never taken before.
 */
final class TurnRows {

  /**
   * Stores a row if the path is new. Of two turns on the same new path, the second waits here until
   * the first has committed, and then stores nothing.
   */
  private static final String KNOW =
      """
      INSERT INTO nessy_known_trajectory
        (agent_type, label, trajectory_version, trajectory_hash, first_seen)
      VALUES (?, ?, ?, ?, ?)
      ON CONFLICT DO NOTHING
      """;

  /** A turn that has its row keeps it as it is. */
  private static final String ADD =
      """
      INSERT INTO nessy_agent_turn
        (agent_type, agent_id, turn_id, ending_seq, arrived_at, started_at, ended_at,
         trajectory_version, trajectory_hash, trajectory, label, novel, outcome, round_count,
         tool_call_count, tool_success_count, tool_failure_count, tool_denied_count,
         inference_call_count, inference_retry_count)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
      ON CONFLICT DO NOTHING
      """;

  private final JdbcClient jdbc;
  private final AgentType type;
  private final TransactionTemplate transactions;

  TurnRows(JdbcOperations jdbc, AgentType type, TransactionTemplate transactions) {
    this.jdbc = JdbcClient.create(jdbc);
    this.type = type;
    this.transactions = transactions;
  }

  /**
   * A row that has just been saved.
   *
   * @param novel whether its path is one that no turn of its type and label had taken
   */
  record Added(boolean novel) {}

  /**
   * Saves the row of a turn. Saving it again changes nothing.
   *
   * @return the row, once committed, or empty if the turn already had one
   */
  Optional<Added> save(AgentId agentId, EndedTurn turn) {
    var label = columnSafe(turn.label());
    var trajectory = turn.trajectory();
    var fingerprint = trajectory.fingerprint();
    var calls = trajectory.rounds().stream().flatMap(round -> round.calls().stream()).toList();
    return transactions.execute(status -> {
      var novel =
          jdbc.sql(KNOW)
                  .params(
                      type.value(),
                      label,
                      fingerprint.version(),
                      fingerprint.hash(),
                      timestamp(turn.endedAt()))
                  .update()
              == 1;
      var added =
          jdbc.sql(ADD)
              .params(
                  type.value(),
                  agentId.value(),
                  turn.turn().value(),
                  turn.endingSeq().value(),
                  timestamp(turn.arrivedAt()),
                  timestamp(turn.startedAt()),
                  timestamp(turn.endedAt()),
                  fingerprint.version(),
                  fingerprint.hash(),
                  turn.json(),
                  label,
                  novel,
                  trajectory.outcome().name(),
                  trajectory.rounds().size(),
                  calls.size(),
                  count(calls, Trajectory.CallOutcome.SUCCESS),
                  count(calls, Trajectory.CallOutcome.FAILED),
                  count(calls, Trajectory.CallOutcome.DENIED),
                  turn.modelCalls(),
                  turn.modelRetries())
              .update();
      return added == 1 ? Optional.of(new Added(novel)) : Optional.empty();
    });
  }

  private static long count(List<Trajectory.Call> calls, Trajectory.CallOutcome outcome) {
    return calls.stream().filter(call -> call.outcome() == outcome).count();
  }

  private static OffsetDateTime timestamp(Instant at) {
    return at.atOffset(ZoneOffset.UTC);
  }

  /**
   * The label as the row's text column can hold it: U+0000 and an unpaired surrogate, which the
   * database refuses, become U+FFFD. Only the row's copy changes; the event keeps what was said.
   */
  private static String columnSafe(String label) {
    var safe = new StringBuilder(label.length());
    label
        .codePoints()
        .map(point -> point == 0 || isHalf(point) ? 0xFFFD : point)
        .forEach(safe::appendCodePoint);
    return safe.toString();
  }

  /** A code point is a surrogate only when it has no other half. */
  private static boolean isHalf(int codePoint) {
    return codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE;
  }
}
