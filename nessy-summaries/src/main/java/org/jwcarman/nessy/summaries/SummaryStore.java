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
package org.jwcarman.nessy.summaries;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.Usage;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Where summaries are kept.
 *
 * <p>Nothing is claimed by a writer. It reads the timeline, writes its summaries, and saves them
 * over what it read; if somebody else saved in between, nothing of its own goes in. No row is ever
 * removed.
 */
final class SummaryStore {

  private final JdbcClient jdbc;
  private final TransactionTemplate transactions;

  SummaryStore(JdbcTemplate jdbc, TransactionTemplate transactions) {
    this.jdbc = JdbcClient.create(jdbc);
    this.transactions = transactions;
  }

  /** The summaries shown now and their version, both as of one moment. */
  Timeline read(AgentType type, AgentId agentId) {
    return jdbc.sql(
            """
            SELECT v.version, s.from_turn, s.through_turn, s.body, s.model, s.input_tokens,
                   s.output_tokens, s.cache_read_tokens, s.cache_write_tokens, s.reasoning_tokens
            FROM nessy_summarized v
            LEFT JOIN nessy_summary s
              ON s.agent_type = v.agent_type AND s.agent_id = v.agent_id AND s.folded_into IS NULL
            WHERE v.agent_type = ? AND v.agent_id = ?
            ORDER BY s.from_turn
            """)
        .params(type.value(), agentId.value())
        .query(SummaryStore::timeline);
  }

  private static Timeline timeline(ResultSet rows) throws SQLException {
    var summaries = new ArrayList<Written>();
    long version = 0;
    while (rows.next()) {
      version = rows.getLong("version");
      if (rows.getObject("from_turn") != null) {
        summaries.add(written(rows));
      }
    }
    return new Timeline(summaries, version);
  }

  private static Written written(ResultSet row) throws SQLException {
    return new Written(
        TurnId.of(row.getLong("from_turn")),
        TurnId.of(row.getLong("through_turn")),
        new String(row.getBytes("body"), UTF_8),
        new Usage(
            row.getString("model"),
            row.getObject("input_tokens", Integer.class),
            row.getObject("output_tokens", Integer.class),
            row.getObject("cache_read_tokens", Integer.class),
            row.getObject("cache_write_tokens", Integer.class),
            row.getObject("reasoning_tokens", Integer.class)));
  }

  /**
   * Saves what was written over the timeline it was written from, all of it or none of it.
   *
   * @param read the timeline as it was read
   * @param summaries new summaries
   * @param fold one summary in place of every summary shown that lies within its turns, those saved
   *     with it included
   * @return false, and nothing is saved, if somebody has saved since the timeline was read
   */
  boolean save(
      AgentType type,
      AgentId agentId,
      Timeline read,
      List<Written> summaries,
      Optional<Written> fold) {
    return Objects.requireNonNull(
        transactions.execute(status -> {
          // First, so that of two writers the second waits here and then changes no row.
          if (!raiseVersion(type, agentId, read.version())) {
            return false;
          }
          summaries.forEach(summary -> add(type, agentId, summary));
          fold.ifPresent(summary -> addFold(type, agentId, summary));
          return true;
        }));
  }

  private boolean raiseVersion(AgentType type, AgentId agentId, long from) {
    var raise =
        from == 0
            ? jdbc.sql(
                    """
                    INSERT INTO nessy_summarized (agent_type, agent_id, version) VALUES (?, ?, 1)
                    ON CONFLICT DO NOTHING
                    """)
                .params(type.value(), agentId.value())
            : jdbc.sql(
                    """
                    UPDATE nessy_summarized SET version = version + 1
                    WHERE agent_type = ? AND agent_id = ? AND version = ?
                    """)
                .params(type.value(), agentId.value(), from);
    return raise.update() == 1;
  }

  private UUID add(AgentType type, AgentId agentId, Written summary) {
    var usage = summary.usage();
    var id = Ids.next();
    jdbc.sql(
            """
            INSERT INTO nessy_summary (id, agent_type, agent_id, from_turn, through_turn, body, model,
              input_tokens, output_tokens, cache_read_tokens, cache_write_tokens,
              reasoning_tokens, written_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
            """)
        .params(
            id,
            type.value(),
            agentId.value(),
            summary.from().value(),
            summary.through().value(),
            summary.text().getBytes(UTF_8),
            usage.model(),
            usage.inputTokens().asReported(),
            usage.outputTokens().asReported(),
            usage.cacheReadTokens().asReported(),
            usage.cacheWriteTokens().asReported(),
            usage.reasoningTokens().asReported())
        .update();
    return id;
  }

  private void addFold(AgentType type, AgentId agentId, Written fold) {
    var id = add(type, agentId, fold);
    jdbc.sql(
            """
            UPDATE nessy_summary SET folded_into = ?
            WHERE agent_type = ? AND agent_id = ? AND folded_into IS NULL AND id <> ?
              AND from_turn >= ? AND through_turn <= ?
            """)
        .params(id, type.value(), agentId.value(), id, fold.from().value(), fold.through().value())
        .update();
  }
}
