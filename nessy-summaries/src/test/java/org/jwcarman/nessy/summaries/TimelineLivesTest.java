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

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Random;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.harness.PastTurn;

/** Whole lives of an agent under the rules, with no harness and no database. */
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class TimelineLivesTest {

  /** What the harness and the store remember between turns. */
  private static final class Life {
    Timelines rules;
    int limit;
    int instructions = 50;
    int summarySize = 20;
    long last;
    int rounds;
    final List<PastTurn> turns = new ArrayList<>();
    Timeline timeline = new Timeline(List.of(), 0);
    Optional<TurnId> shownFrom = Optional.empty();
    OptionalInt lastInput = OptionalInt.empty();

    Life(int limit) {
      limit(limit);
    }

    void limit(int tokens) {
      limit = tokens;
      rules = new Timelines(tokens);
    }

    Pasts past() {
      var any = Pasts.of();
      return new Pasts(any.agentType(), any.agentId(), List.copyOf(turns), shownFrom, lastInput);
    }

    void turn(int size, boolean refused, boolean sized) {
      var past = past();
      var shown = rules.history(past, timeline);
      var said = rules.summaries(past, timeline);
      covers(shown, said.stream().anyMatch(it -> it.kind().equals("earlier-turns")));
      last++;
      if (sized) {
        shownFrom = Optional.of(shown.isEmpty() ? TurnId.of(last) : shown.getFirst().id());
        lastInput =
            OptionalInt.of(
                instructions
                    + said.stream().mapToInt(it -> Timelines.tokens(it.text())).sum()
                    + shown.stream().mapToInt(it -> it.tokens().orElse(0)).sum()
                    + size);
      }
      if (!refused) {
        turns.add(sized ? Pasts.turn(last, size) : Pasts.unsized(last));
      }
    }

    private void covers(List<PastTurn> shown, boolean line) {
      long through = timeline.through().map(TurnId::value).orElse(0L);
      var rest = turns.stream().filter(it -> it.id().value() > through).toList();
      assertThat(shown).isEqualTo(rest.subList(rest.size() - shown.size(), rest.size()));
      assertThat(line).isEqualTo(shown.size() < rest.size());
      if (!rest.isEmpty()) {
        assertThat(shown).isNotEmpty();
      }
    }

    /** What a round that begins now will save, if it gets as far as this many runs. */
    Timeline round(int most) {
      var runs = rules.due(past(), timeline);
      var all = new ArrayList<>(timeline.summaries());
      for (var run : runs.subList(0, Math.min(most, runs.size()))) {
        all.add(written(run.getFirst().id(), run.getLast().id(), summarySize));
      }
      if (all.size() == timeline.summaries().size()) {
        return timeline;
      }
      var older = most < runs.size() ? List.<Written>of() : rules.toFold(all);
      if (!older.isEmpty()) {
        var fold = written(older.getFirst().from(), older.getLast().through(), summarySize);
        var kept = new ArrayList<>(all.subList(older.size(), all.size()));
        kept.addFirst(fold);
        all = kept;
      }
      return new Timeline(all, timeline.version() + 1);
    }

    void save(Timeline written) {
      if (written.version() > timeline.version()) {
        rounds++;
      }
      timeline = written;
    }

    private static Written written(TurnId from, TurnId through, int size) {
      return new Written(from, through, "x".repeat(size * 4), Usage.unreported());
    }
  }

  @ParameterizedTest
  @ValueSource(longs = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10})
  void cover_every_turn_once_whatever_goes_wrong(long seed) {
    var random = new Random(seed);
    for (int lives = 0; lives < 100; lives++) {
      var life = new Life(1000);
      boolean failing = false;
      for (int i = 0; i < 300; i++) {
        if (random.nextInt(20) == 0) {
          failing = !failing;
        }
        if (random.nextInt(60) == 0) {
          life.limit(List.of(400, 1000, 3000).get(random.nextInt(3)));
        }
        int size = random.nextInt(30) == 0 ? 5000 : random.nextInt(200);
        life.turn(size, random.nextInt(8) == 0, random.nextInt(15) != 0);
        var written = failing ? life.timeline : life.round(1 + random.nextInt(4));
        for (int during = random.nextInt(3); during > 0; during--) {
          life.turn(random.nextInt(200), random.nextInt(8) == 0, true);
        }
        life.save(written);
      }
      assertThat(life.timeline.version()).isPositive();
    }
  }

  @Test
  void do_not_summarize_turn_by_turn_after_the_limit_is_raised() {
    var life = new Life(1000);
    while (life.shownFrom.map(TurnId::value).orElse(1L) == 1) {
      life.turn(50, false, true);
    }
    life.limit(10_000);

    for (int i = 0; i < 60; i++) {
      life.turn(50, false, true);
      life.save(life.round(Integer.MAX_VALUE));
    }

    assertThat(life.rounds).isEqualTo(1);
  }
}
