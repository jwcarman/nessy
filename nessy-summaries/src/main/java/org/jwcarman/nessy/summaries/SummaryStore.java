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

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.jwcarman.codec.BoundCodecFactory;
import org.jwcarman.codec.Codec;
import org.jwcarman.codec.jackson.JacksonCodecFactory;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.harness.Saved;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Where summaries are kept.
 *
 * <p>Nothing is claimed by a writer. It reads the timeline, writes its summaries, and saves them
 * over what it read; if somebody else saved in between, nothing of its own goes in. No row is ever
 * removed.
 */
final class SummaryStore {

  /** How a summary is written down, before it is encrypted. */
  private static final Codec<String> TEXT =
      new JacksonCodecFactory(JsonMapper.builder().build()).create(String.class);

  /** A summary as it lies in its row. */
  private record Row(UUID id, TurnId from, TurnId through, byte[] body, Usage usage) {}

  /** A summary ready to be saved, its row's id made and its text encrypted for that row. */
  private record Sealed(UUID id, Written summary, byte[] body) {}

  /** The rows of the summaries shown, and their version. */
  private record Rows(List<Row> shown, long version) {}

  private final JdbcClient jdbc;
  private final TransactionTemplate transactions;

  SummaryStore(JdbcTemplate jdbc, TransactionTemplate transactions) {
    this.jdbc = JdbcClient.create(jdbc);
    this.transactions = transactions;
  }

  /**
   * The summaries shown now and their version, both as of one moment.
   *
   * @param encryption the encryption of the agent's type
   */
  Timeline read(AgentType type, AgentId agentId, BoundCodecFactory<Saved, byte[]> encryption) {
    var rows =
        jdbc.sql(
                """
                SELECT v.version, s.id, s.from_turn, s.through_turn, s.body, s.model,
                       s.input_tokens, s.output_tokens, s.cache_read_tokens, s.cache_write_tokens,
                       s.reasoning_tokens
                FROM nessy_summarized v
                LEFT JOIN nessy_summary s
                  ON s.agent_type = v.agent_type AND s.agent_id = v.agent_id
                  AND s.folded_into IS NULL
                WHERE v.agent_type = ? AND v.agent_id = ?
                ORDER BY s.from_turn
                """)
            .params(type.value(), agentId.value())
            .query(SummaryStore::rows);
    // Decrypted once the query is over. Before a model call the harness's transaction is open, so
    // a connection is held all the same.
    var bodies = TEXT.andThenBound(encryption);
    return new Timeline(
        rows.shown().stream()
            .map(row ->
                new Written(
                    row.from(),
                    row.through(),
                    bodies.create(saved(type, agentId, row.id())).decode(row.body()),
                    row.usage()))
            .toList(),
        rows.version());
  }

  private static Saved saved(AgentType type, AgentId agentId, UUID id) {
    return new Saved.Summary(type.value(), agentId.value(), id);
  }

  private static Rows rows(ResultSet rows) throws SQLException {
    var shown = new ArrayList<Row>();
    long version = 0;
    while (rows.next()) {
      version = rows.getLong("version");
      if (rows.getObject("from_turn") != null) {
        shown.add(row(rows));
      }
    }
    return new Rows(shown, version);
  }

  private static Row row(ResultSet row) throws SQLException {
    return new Row(
        row.getObject("id", UUID.class),
        TurnId.of(row.getLong("from_turn")),
        TurnId.of(row.getLong("through_turn")),
        row.getBytes("body"),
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
   * @param encryption the encryption of the agent's type
   * @param read the timeline as it was read
   * @param summaries new summaries
   * @param fold one summary in place of every summary shown that lies within its turns, those saved
   *     with it included
   * @return false, and nothing is saved, if somebody has saved since the timeline was read
   */
  boolean save(
      AgentType type,
      AgentId agentId,
      BoundCodecFactory<Saved, byte[]> encryption,
      Timeline read,
      List<Written> summaries,
      Optional<Written> fold) {
    // Before the transaction, so that no lock is held while a key service is asked.
    var bodies = TEXT.andThenBound(encryption);
    Function<Written, Sealed> seal =
        summary -> {
          var id = Ids.next();
          return new Sealed(
              id, summary, bodies.create(saved(type, agentId, id)).encode(summary.text()));
        };
    var sealed = summaries.stream().map(seal).toList();
    var sealedFold = fold.map(seal);
    return Objects.requireNonNull(
        transactions.execute(status -> {
          // First, so that of two writers the second waits here and then changes no row.
          if (!raiseVersion(type, agentId, read.version())) {
            return false;
          }
          sealed.forEach(summary -> add(type, agentId, summary));
          sealedFold.ifPresent(summary -> addFold(type, agentId, summary));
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

  private void add(AgentType type, AgentId agentId, Sealed sealed) {
    var summary = sealed.summary();
    var usage = summary.usage();
    jdbc.sql(
            """
            INSERT INTO nessy_summary (id, agent_type, agent_id, from_turn, through_turn, body, model,
              input_tokens, output_tokens, cache_read_tokens, cache_write_tokens,
              reasoning_tokens, written_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
            """)
        .params(
            sealed.id(),
            type.value(),
            agentId.value(),
            summary.from().value(),
            summary.through().value(),
            sealed.body(),
            usage.model(),
            usage.inputTokens().asReported(),
            usage.outputTokens().asReported(),
            usage.cacheReadTokens().asReported(),
            usage.cacheWriteTokens().asReported(),
            usage.reasoningTokens().asReported())
        .update();
  }

  private void addFold(AgentType type, AgentId agentId, Sealed sealed) {
    add(type, agentId, sealed);
    var id = sealed.id();
    var fold = sealed.summary();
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
