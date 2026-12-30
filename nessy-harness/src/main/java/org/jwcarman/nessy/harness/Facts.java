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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.CallId;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The facts of one kind of agent. A row is added for each fact established, and ended, never
 * removed, when it is refuted or cleared.
 */
final class Facts<F> {

  /** A row that is neither refuted nor cleared. */
  private record Open<F>(long id, F fact) {}

  private final JdbcClient jdbc;
  private final AgentType type;
  private final FactFamily<F> family;

  Facts(JdbcTemplate operations, AgentType type, FactFamily<F> family) {
    this.jdbc = JdbcClient.create(operations);
    this.type = type;
    this.family = family;
  }

  /** Every row, oldest first. */
  FactLog<F> read(AgentId agentId) {
    return new FactLog<>(
        jdbc.sql(
                """
                SELECT fact_type, body, turn, established_at, refuted_at, cleared_at
                FROM nessy_fact WHERE agent_type = ? AND agent_id = ? ORDER BY id
                """)
            .params(type.value(), agentId.value())
            .query((row, n) -> row(row))
            .list());
  }

  /**
   * Makes the changes, as of the event they came with. Needs a transaction and the backlog's lock.
   *
   * @param callId the call that made them, or empty for an input
   * @throws FactFamily.UnreadableFact if a fact that is still known cannot be read, unless the
   *     changes clear it
   */
  void save(AgentId agentId, Seq at, TurnId turn, Optional<CallId> callId, Changes<F> changes) {
    if (changes.isEmpty()) {
      return;
    }
    if (changes.cleared()) {
      clear(agentId, at);
    }
    Map<F, Long> open = new HashMap<>();
    List<Open<F>> rows = open(agentId);
    rows.forEach(row -> open.put(row.fact(), row.id()));
    for (Changes.Step<F> step : changes.stepsFrom(rows.stream().map(Open::fact).toList())) {
      if (step.ends()) {
        refute(open.get(step.fact()), at);
      }
      if (step.adds()) {
        add(agentId, at, turn, callId, changes.written(step.fact()));
      }
    }
  }

  private FactLog.Row<F> row(ResultSet row) throws SQLException {
    String name = row.getString("fact_type");
    byte[] body = row.getBytes("body");
    return new FactLog.Row<>(
        () -> family.read(name, body),
        TurnId.of(row.getLong("turn")),
        Seq.of(row.getLong("established_at")),
        event(row, "refuted_at"),
        event(row, "cleared_at"));
  }

  private static Optional<Seq> event(ResultSet row, String column) throws SQLException {
    return Optional.ofNullable(row.getObject(column, Long.class)).map(Seq::of);
  }

  /** The refuted rows too, so that the model is no longer told of them. */
  private void clear(AgentId agentId, Seq at) {
    jdbc.sql(
            """
            UPDATE nessy_fact SET cleared_at = ?
            WHERE agent_type = ? AND agent_id = ? AND cleared_at IS NULL
            """)
        .params(at.value(), type.value(), agentId.value())
        .update();
  }

  /** Oldest first. */
  private List<Open<F>> open(AgentId agentId) {
    return jdbc.sql(
            """
            SELECT id, fact_type, body FROM nessy_fact
            WHERE agent_type = ? AND agent_id = ? AND refuted_at IS NULL AND cleared_at IS NULL
            ORDER BY id
            """)
        .params(type.value(), agentId.value())
        .query((row, n) ->
            new Open<>(
                row.getLong("id"), family.read(row.getString("fact_type"), row.getBytes("body"))))
        .list();
  }

  private void refute(long id, Seq at) {
    jdbc.sql("UPDATE nessy_fact SET refuted_at = ? WHERE id = ?").params(at.value(), id).update();
  }

  private void add(
      AgentId agentId, Seq at, TurnId turn, Optional<CallId> callId, Changes.Written fact) {
    jdbc.sql(
            """
            INSERT INTO nessy_fact
              (agent_type, agent_id, fact_type, body, turn, call_id, established_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """)
        .params(
            type.value(),
            agentId.value(),
            fact.name(),
            fact.body(),
            turn.value(),
            callId.map(CallId::value).orElse(null),
            at.value())
        .update();
  }
}
