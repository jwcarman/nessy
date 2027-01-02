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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.Trajectory;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.TurnOutcome;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.nessy.engine.core.TurnTrajectory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class TurnRowsTest {

  private static final Instant ARRIVED = Instant.parse("2026-01-05T09:00:00Z");

  /** A row as it lies in the table. */
  private record Row(
      long turn,
      long endingSeq,
      Instant arrivedAt,
      Instant startedAt,
      Instant endedAt,
      int version,
      String hash,
      String json,
      String label,
      boolean novel,
      String outcome,
      int rounds,
      int calls,
      int successes,
      int failures,
      int denials,
      int modelCalls,
      int retries) {}

  /** A path that is known. */
  private record Known(String label, int version, String hash, Instant firstSeen) {}

  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final JdbcClient database = JdbcClient.create(Harnesses.dataSource());
  private final ExecutorService threads = Executors.newFixedThreadPool(2);

  @AfterEach
  void stop() {
    threads.shutdownNow();
  }

  private static TurnRows rows(AgentType of, TransactionTemplate transactions) {
    return new TurnRows(new JdbcTemplate(Harnesses.dataSource()), of, transactions);
  }

  private static TurnRows rows(AgentType of) {
    return rows(of, Harnesses.transactions());
  }

  private static TurnTrajectory.State path(String label, ToolName... tools) {
    var state = TurnTrajectory.State.opened(ARRIVED, label);
    for (ToolName tool : tools) {
      state = state.settled(tool, TurnTrajectory.CallOutcome.SUCCESS).roundClosed();
    }
    return state;
  }

  /** A turn that took the path, and answered. Each call of it is a round of its own. */
  private static EndedTurn turn(long id, TurnTrajectory.State state) {
    var rounds =
        state.completed().stream()
            .map(round ->
                new Trajectory.Round(
                    round.entries().stream()
                        .map(entry ->
                            new Trajectory.Call(entry.tool(), Trajectory.CallOutcome.SUCCESS))
                        .toList()))
            .toList();
    return new EndedTurn(
        TurnId.of(id),
        Seq.of(id + 5),
        ARRIVED,
        ARRIVED.plusSeconds(1),
        ARRIVED.plusSeconds(id + 1),
        state.label(),
        new Trajectory(
            rounds, TurnOutcome.ANSWERED, TurnTrajectory.fingerprint(state, TurnOutcome.ANSWERED)),
        TurnTrajectory.json(state, TurnOutcome.ANSWERED),
        1,
        0);
  }

  private static EndedTurn turn(long id) {
    return turn(id, path("note", ToolName.of("read")));
  }

  private List<Row> saved(AgentType of) {
    return database
        .sql(
            "SELECT t.*, t.trajectory::text AS json FROM nessy_agent_turn t"
                + " WHERE agent_type = ? ORDER BY turn_id")
        .param(of.value())
        .query((row, n) -> read(row))
        .list();
  }

  private static Row read(ResultSet row) throws SQLException {
    return new Row(
        row.getLong("turn_id"),
        row.getLong("ending_seq"),
        instant(row, "arrived_at"),
        instant(row, "started_at"),
        instant(row, "ended_at"),
        row.getInt("trajectory_version"),
        row.getString("trajectory_hash"),
        row.getString("json"),
        row.getString("label"),
        row.getBoolean("novel"),
        row.getString("outcome"),
        row.getInt("round_count"),
        row.getInt("tool_call_count"),
        row.getInt("tool_success_count"),
        row.getInt("tool_failure_count"),
        row.getInt("tool_denied_count"),
        row.getInt("inference_call_count"),
        row.getInt("inference_retry_count"));
  }

  private static Instant instant(ResultSet row, String column) throws SQLException {
    return row.getObject(column, OffsetDateTime.class).toInstant();
  }

  private List<Known> known(AgentType of) {
    return database
        .sql("SELECT * FROM nessy_known_trajectory WHERE agent_type = ?")
        .param(of.value())
        .query((row, n) ->
            new Known(
                row.getString("label"),
                row.getInt("trajectory_version"),
                row.getString("trajectory_hash"),
                instant(row, "first_seen")))
        .list();
  }

  @Test
  void a_row_says_what_the_turn_did() {
    var send = ToolName.of("send_email");
    var days = ToolName.of("days_until");
    var state =
        TurnTrajectory.State.opened(ARRIVED, "invoice")
            .retried()
            .settled(days, TurnTrajectory.CallOutcome.SUCCESS)
            .roundClosed()
            .settled(send, TurnTrajectory.CallOutcome.FAILED)
            .settled(days, TurnTrajectory.CallOutcome.DENIED)
            .roundClosed();
    var fingerprint = TurnTrajectory.fingerprint(state, TurnOutcome.TRUNCATED);
    var trajectory =
        new Trajectory(
            List.of(
                new Trajectory.Round(
                    List.of(new Trajectory.Call(days, Trajectory.CallOutcome.SUCCESS))),
                new Trajectory.Round(
                    List.of(
                        new Trajectory.Call(days, Trajectory.CallOutcome.DENIED),
                        new Trajectory.Call(send, Trajectory.CallOutcome.FAILED)))),
            TurnOutcome.TRUNCATED,
            fingerprint);
    var ended =
        new EndedTurn(
            TurnId.of(7),
            Seq.of(19),
            ARRIVED,
            ARRIVED.plusSeconds(2),
            ARRIVED.plusSeconds(9),
            "invoice",
            trajectory,
            TurnTrajectory.json(state, TurnOutcome.TRUNCATED),
            4,
            1);

    rows(type).save(agent, ended);

    assertThat(saved(type))
        .singleElement()
        .satisfies(row -> {
          assertThat(row)
              .usingRecursiveComparison()
              .ignoringFields("json")
              .isEqualTo(
                  new Row(
                      7,
                      19,
                      ARRIVED,
                      ARRIVED.plusSeconds(2),
                      ARRIVED.plusSeconds(9),
                      1,
                      fingerprint.hash(),
                      "",
                      "invoice",
                      true,
                      "TRUNCATED",
                      2,
                      3,
                      1,
                      1,
                      1,
                      4,
                      1));
          assertThat(
                  database
                      .sql(
                          "SELECT count(*) FROM nessy_agent_turn WHERE agent_type = ?"
                              + " AND agent_id = ? AND trajectory = CAST(? AS JSONB)")
                      .params(type.value(), agent.value(), ended.json())
                      .query(Integer.class)
                      .single())
              .isOne();
        });
    assertThat(known(type))
        .containsExactly(new Known("invoice", 1, fingerprint.hash(), ARRIVED.plusSeconds(9)));
  }

  @Test
  void the_first_turn_on_a_path_is_new_and_the_next_is_not() {
    rows(type).save(agent, turn(1));
    rows(type).save(AgentId.random(), turn(2));

    assertThat(saved(type)).extracting(Row::novel).containsExactly(true, false);
    assertThat(known(type))
        .singleElement()
        .extracting(Known::firstSeen)
        .isEqualTo(ARRIVED.plusSeconds(2));
  }

  @Test
  void the_same_path_under_another_label_is_new() {
    rows(type).save(agent, turn(1));
    rows(type).save(agent, turn(2, path("invoice", ToolName.of("read"))));

    assertThat(saved(type)).extracting(Row::novel).containsExactly(true, true);
    assertThat(saved(type)).extracting(Row::hash).containsOnly(saved(type).getFirst().hash());
  }

  @Test
  void and_so_it_is_for_another_type() {
    var other = Harnesses.freshType();

    rows(type).save(agent, turn(1));
    rows(other).save(agent, turn(1));

    assertThat(saved(type)).extracting(Row::novel).containsExactly(true);
    assertThat(saved(other)).extracting(Row::novel).containsExactly(true);
  }

  @Test
  void a_turn_saved_twice_has_one_row_which_is_still_new() {
    rows(type).save(agent, turn(1));
    var first = saved(type);

    rows(type).save(agent, turn(1));

    assertThat(first).extracting(Row::novel).containsExactly(true);
    assertThat(saved(type)).isEqualTo(first);
    assertThat(known(type)).hasSize(1);
  }

  @Test
  void of_two_turns_at_once_on_a_new_path_exactly_one_is_new() {
    var atCommit = new CountDownLatch(1);
    var go = new CountDownLatch(1);
    var held =
        new DataSourceTransactionManager(Harnesses.dataSource()) {
          private static final long serialVersionUID = 1L;

          @Override
          protected void doCommit(DefaultTransactionStatus status) {
            atCommit.countDown();
            pass(go);
            super.doCommit(status);
          }
        };
    var first =
        CompletableFuture.runAsync(
            () -> rows(type, new TransactionTemplate(held)).save(agent, turn(1)), threads);
    pass(atCommit);
    var second =
        CompletableFuture.runAsync(() -> rows(type).save(AgentId.random(), turn(2)), threads);
    // The second is inside too, and waits to learn whether the first's path stays.
    await().atMost(LIMIT).until(() -> waitingForALock() > 0);
    assertThat(saved(type)).isEmpty();

    go.countDown();
    first.orTimeout(LIMIT.toSeconds(), TimeUnit.SECONDS).join();
    second.orTimeout(LIMIT.toSeconds(), TimeUnit.SECONDS).join();

    assertThat(saved(type)).extracting(Row::novel).containsExactly(true, false);
    assertThat(known(type)).hasSize(1);
  }

  @Test
  void a_row_tells_apart_the_calls_that_succeeded_failed_and_were_denied() {
    var tool = ToolName.of("read");
    var state = TurnTrajectory.State.opened(ARRIVED, "note");
    List<Trajectory.Call> calls = new ArrayList<>();
    // One that succeeded, two that failed and three that were denied.
    for (int i = 0; i < 6; i++) {
      var name = i == 0 ? "SUCCESS" : i < 3 ? "FAILED" : "DENIED";
      state = state.settled(tool, TurnTrajectory.CallOutcome.valueOf(name));
      calls.add(new Trajectory.Call(tool, Trajectory.CallOutcome.valueOf(name)));
    }
    state = state.roundClosed();
    var usual = turn(1);
    var path =
        new Trajectory(
            List.of(new Trajectory.Round(calls)),
            TurnOutcome.ANSWERED,
            TurnTrajectory.fingerprint(state, TurnOutcome.ANSWERED));

    rows(type)
        .save(
            agent,
            new EndedTurn(
                usual.turn(),
                usual.endingSeq(),
                usual.arrivedAt(),
                usual.startedAt(),
                usual.endedAt(),
                usual.label(),
                path,
                TurnTrajectory.json(state, TurnOutcome.ANSWERED),
                2,
                0));

    assertThat(saved(type))
        .extracting(Row::calls, Row::successes, Row::failures, Row::denials)
        .containsExactly(tuple(6, 1, 2, 3));
  }

  /** As when an attempt that was given up as lost is still saving while the next one saves. */
  @Test
  void a_turn_saved_twice_at_the_same_moment_has_one_row_which_is_new() {
    var atCommit = new CountDownLatch(1);
    var go = new CountDownLatch(1);
    var held =
        new DataSourceTransactionManager(Harnesses.dataSource()) {
          private static final long serialVersionUID = 1L;

          @Override
          protected void doCommit(DefaultTransactionStatus status) {
            atCommit.countDown();
            pass(go);
            super.doCommit(status);
          }
        };
    var first =
        CompletableFuture.runAsync(
            () -> rows(type, new TransactionTemplate(held)).save(agent, turn(1)), threads);
    pass(atCommit);
    var second = CompletableFuture.runAsync(() -> rows(type).save(agent, turn(1)), threads);
    await().atMost(LIMIT).until(() -> waitingForALock() > 0);

    go.countDown();
    first.orTimeout(LIMIT.toSeconds(), TimeUnit.SECONDS).join();
    second.orTimeout(LIMIT.toSeconds(), TimeUnit.SECONDS).join();

    assertThat(saved(type)).extracting(Row::novel).containsExactly(true);
    assertThat(known(type)).hasSize(1);
  }

  private static void pass(CountDownLatch gate) {
    try {
      if (!gate.await(LIMIT.toSeconds(), TimeUnit.SECONDS)) {
        throw new IllegalStateException("never let go");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private int waitingForALock() {
    return database
        .sql(
            "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database()"
                + " AND wait_event_type = 'Lock' AND query LIKE '%INSERT INTO nessy_known%'")
        .query(Integer.class)
        .single();
  }

  @Test
  void a_label_and_a_tool_name_that_postgres_cannot_hold_are_saved() {
    var nul = String.valueOf((char) 0);
    var half = String.valueOf((char) 0xD800);
    var whole = Character.toString(0x1F995);
    var label = "a" + nul + "b" + half + "c" + whole;
    var ended = turn(1, path(label, ToolName.of("read" + nul + half)));

    rows(type).save(agent, ended);

    var safe = "a\uFFFDb\uFFFDc" + whole;
    assertThat(saved(type))
        .singleElement()
        .satisfies(row -> {
          assertThat(row.label()).isEqualTo(safe);
          assertThat(row.json()).contains("\"escaped\": true");
        });
    assertThat(known(type)).extracting(Known::label).containsExactly(safe);
  }
}
