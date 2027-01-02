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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.Usage;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class SummaryStoreTest {

  private static final Duration LIMIT = Duration.ofSeconds(30);

  private final JdbcTemplate jdbc = Database.jdbc();
  private final SummaryStore store = new SummaryStore(jdbc, Database.transactions());
  private final AgentType type = new AgentType("agent-" + UUID.randomUUID());
  private final AgentId agentId = AgentId.random();

  private static Written written(long from, long through, String text) {
    return new Written(TurnId.of(from), TurnId.of(through), text, Usage.unreported());
  }

  private Timeline read() {
    return store.read(type, agentId, Pasts.AS_WRITTEN);
  }

  private boolean save(Timeline read, Written... summaries) {
    return store.save(type, agentId, Pasts.AS_WRITTEN, read, List.of(summaries), Optional.empty());
  }

  private boolean fold(Timeline read, Written fold, Written... summaries) {
    return store.save(type, agentId, Pasts.AS_WRITTEN, read, List.of(summaries), Optional.of(fold));
  }

  private int rows() {
    return jdbc.queryForObject(
        "SELECT count(*) FROM nessy_summary WHERE agent_type = ? AND agent_id = ?",
        Integer.class,
        type.value(),
        agentId.value());
  }

  @Nested
  class Saving {

    @Test
    void an_agent_with_nothing_saved_is_empty_at_version_zero() {
      var timeline = read();

      assertThat(timeline.summaries()).isEmpty();
      assertThat(timeline.version()).isZero();
      assertThat(timeline.through()).isEmpty();
    }

    @Test
    void what_is_saved_reads_back_oldest_first_with_its_usage() {
      var counted =
          new Written(
              TurnId.of(1),
              TurnId.of(4),
              "first, caf\u00e9 \u2615",
              new Usage("some-model", 100, 20, 7, 3, 1));
      var partly =
          new Written(TurnId.of(5), TurnId.of(9), "second", Usage.of("some-model", 0, null));
      var unreported = written(10, 12, "third");

      assertThat(save(read(), unreported, counted, partly)).isTrue();

      var timeline = read();
      assertThat(timeline.summaries()).containsExactly(counted, partly, unreported);
      assertThat(timeline.through()).contains(TurnId.of(12));
    }

    @Test
    void each_save_raises_the_version_by_one() {
      save(read(), written(1, 2, "a"), written(3, 4, "b"));
      assertThat(read().version()).isEqualTo(1);

      save(read(), written(5, 6, "c"));

      assertThat(read().version()).isEqualTo(2);
      assertThat(read().summaries()).extracting(Written::text).containsExactly("a", "b", "c");
    }

    @Test
    void a_save_that_fails_part_way_leaves_nothing_behind() {
      var timeline = read();
      var tooLong =
          new Written(TurnId.of(3), TurnId.of(4), "b", Usage.unreported("m".repeat(3000)));
      var summaries = List.of(written(1, 2, "a"), tooLong);
      Optional<Written> fold = Optional.empty();

      assertThatThrownBy(
              () -> store.save(type, agentId, Pasts.AS_WRITTEN, timeline, summaries, fold))
          .isInstanceOf(DataAccessException.class);

      assertThat(read().version()).isZero();
      assertThat(rows()).isZero();
    }
  }

  @Nested
  class Folding {

    @Test
    void a_fold_replaces_the_summaries_it_covers_and_their_rows_are_kept() {
      save(read(), written(1, 2, "a"), written(3, 4, "b"), written(5, 6, "c"));

      assertThat(fold(read(), written(1, 4, "long ago"))).isTrue();

      assertThat(read().summaries()).extracting(Written::text).containsExactly("long ago", "c");
      assertThat(rows()).isEqualTo(4);
      assertThat(foldedInto("long ago")).containsExactly("a", "b");
    }

    @Test
    void a_fold_covers_summaries_saved_with_it_as_well_as_earlier_ones() {
      save(read(), written(1, 2, "a"));

      fold(read(), written(1, 4, "long ago"), written(3, 4, "b"), written(5, 6, "c"));

      var timeline = read();
      assertThat(timeline.summaries()).extracting(Written::text).containsExactly("long ago", "c");
      assertThat(timeline.through()).contains(TurnId.of(6));
      assertThat(timeline.version()).isEqualTo(2);
      assertThat(foldedInto("long ago")).containsExactly("a", "b");
    }

    @Test
    void the_next_fold_covers_the_one_before() {
      fold(read(), written(1, 4, "long ago"), written(1, 2, "a"), written(3, 4, "b"));
      save(read(), written(5, 6, "c"));

      fold(read(), written(1, 6, "longer ago"));

      assertThat(read().summaries()).extracting(Written::text).containsExactly("longer ago");
      assertThat(foldedInto("longer ago")).containsExactly("long ago", "c");
      assertThat(foldedInto("long ago")).containsExactly("a", "b");
    }

    /** Only this agent's rows are decoded: other tests leave encrypted ones in the same table. */
    private List<String> foldedInto(String fold) {
      return jdbc
          .query(
              """
              SELECT convert_from(f.body, 'UTF8')::jsonb #>> '{}', convert_from(s.body, 'UTF8')::jsonb #>> '{}'
              FROM nessy_summary s JOIN nessy_summary f ON f.id = s.folded_into
              WHERE s.agent_type = ? AND s.agent_id = ?
              ORDER BY s.from_turn
              """,
              (row, _) -> List.of(row.getString(1), row.getString(2)),
              type.value(),
              agentId.value())
          .stream()
          .filter(each -> each.getFirst().equals(fold))
          .map(List::getLast)
          .toList();
    }
  }

  @Nested
  class Two_agents_of_one_type {

    @Test
    void do_not_mix() {
      var other = AgentId.random();
      save(read(), written(1, 2, "mine"));
      store.save(
          type,
          other,
          Pasts.AS_WRITTEN,
          store.read(type, other, Pasts.AS_WRITTEN),
          List.of(written(1, 2, "theirs")),
          Optional.empty());

      fold(read(), written(1, 2, "my fold"));

      assertThat(read().summaries()).extracting(Written::text).containsExactly("my fold");
      assertThat(read().version()).isEqualTo(2);
      assertThat(store.read(type, other, Pasts.AS_WRITTEN).summaries())
          .extracting(Written::text)
          .containsExactly("theirs");
      assertThat(store.read(type, other, Pasts.AS_WRITTEN).version()).isEqualTo(1);
    }
  }

  @Nested
  class A_fold_that_starts_after_the_first_turn {

    @Test
    void leaves_the_summaries_before_it_and_one_that_straddles_its_end_shown() {
      save(read(), written(1, 2, "a"), written(3, 4, "b"), written(5, 8, "c"));

      fold(read(), written(3, 6, "fold"));

      assertThat(read().summaries()).extracting(Written::text).containsExactly("a", "fold", "c");
    }
  }

  @Nested
  class A_save_over_somebody_elses {

    @Test
    void is_refused_and_adds_nothing_when_it_is_the_first() {
      var stale = read();
      save(read(), written(1, 2, "theirs"));

      assertThat(save(stale, written(1, 2, "mine"))).isFalse();

      assertThat(read().summaries()).extracting(Written::text).containsExactly("theirs");
      assertThat(read().version()).isEqualTo(1);
      assertThat(rows()).isEqualTo(1);
    }

    @Test
    void is_refused_and_adds_nothing_when_it_is_a_later_one() {
      save(read(), written(1, 2, "a"));
      var stale = read();
      save(read(), written(3, 4, "theirs"));

      assertThat(save(stale, written(3, 4, "mine"))).isFalse();

      assertThat(read().summaries()).extracting(Written::text).containsExactly("a", "theirs");
      assertThat(read().version()).isEqualTo(2);
      assertThat(rows()).isEqualTo(2);
    }

    @Test
    void is_refused_and_folds_nothing_when_it_is_a_fold_alone() {
      save(read(), written(1, 2, "a"));
      var stale = read();
      save(read(), written(3, 4, "theirs"));

      assertThat(fold(stale, written(1, 2, "mine"))).isFalse();

      assertThat(read().summaries()).extracting(Written::text).containsExactly("a", "theirs");
      assertThat(rows()).isEqualTo(2);
    }

    @Test
    void leaves_one_winner_of_twenty_over_the_same_timeline() throws Exception {
      for (var round = 0; round < 2; round++) {
        var timeline = read();
        var start = new CountDownLatch(1);
        var turn = round + 1;
        var saves = new ArrayList<Callable<Boolean>>();
        for (var i = 0; i < 20; i++) {
          var mine = written(turn, turn, "writer " + i);
          saves.add(() -> {
            start.await();
            return save(timeline, mine);
          });
        }

        assertThat(together(start, saves)).containsOnlyOnce(true);

        assertThat(read().version()).isEqualTo(turn);
        assertThat(rows()).isEqualTo(turn);
      }
    }

    private List<Boolean> together(CountDownLatch start, List<Callable<Boolean>> saves)
        throws InterruptedException, ExecutionException, TimeoutException {
      try (var threads = Executors.newFixedThreadPool(saves.size())) {
        var running = saves.stream().map(threads::submit).toList();
        start.countDown();
        var answers = new ArrayList<Boolean>();
        for (var one : running) {
          answers.add(one.get(LIMIT.toSeconds(), TimeUnit.SECONDS));
        }
        return answers;
      }
    }
  }

  @Nested
  class Reading_beside_a_writer {

    @Test
    void never_sees_the_summaries_of_one_version_with_the_number_of_another() throws Exception {
      var writer =
          CompletableFuture.runAsync(() -> {
            for (var turn = 1; turn <= 200; turn++) {
              save(read(), written(turn, turn, "turn " + turn));
            }
          });
      var seen = new ArrayList<Timeline>();
      while (!writer.isDone()) {
        seen.add(read());
      }
      writer.get(LIMIT.toSeconds(), TimeUnit.SECONDS);

      assertThat(seen)
          .isNotEmpty()
          .allSatisfy(timeline ->
              assertThat((long) timeline.summaries().size()).isEqualTo(timeline.version()));
    }
  }

  @Nested
  class Two_agent_types_with_one_agent_id {

    @Test
    void do_not_mix() {
      var other = new AgentType("agent-" + UUID.randomUUID());
      save(read(), written(1, 2, "mine"));
      store.save(
          other,
          agentId,
          Pasts.AS_WRITTEN,
          store.read(other, agentId, Pasts.AS_WRITTEN),
          List.of(written(1, 2, "theirs")),
          Optional.empty());

      fold(read(), written(1, 2, "my fold"));

      assertThat(read().summaries()).extracting(Written::text).containsExactly("my fold");
      assertThat(read().version()).isEqualTo(2);
      assertThat(store.read(other, agentId, Pasts.AS_WRITTEN).summaries())
          .extracting(Written::text)
          .containsExactly("theirs");
      assertThat(store.read(other, agentId, Pasts.AS_WRITTEN).version()).isEqualTo(1);
    }
  }
}
