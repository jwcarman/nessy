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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.varve.Turn;
import org.slf4j.LoggerFactory;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class CappedHistoryTest {

  private record FakeTurn(TurnId id, OptionalInt tokens) implements PastTurn {

    @Override
    public Turn turn() {
      return Turn.of("turn " + id);
    }

    @Override
    public PastTurn showing(Turn instead) {
      throw new UnsupportedOperationException();
    }
  }

  private record FakePast(List<PastTurn> turns, Optional<TurnId> shownFrom, OptionalInt lastInput)
      implements PastTurns {

    @Override
    public AgentType agentType() {
      return new AgentType("fake");
    }

    @Override
    public AgentId agentId() {
      return AgentId.random();
    }

    @Override
    public List<PastTurn> last(int count) {
      return turns.subList(Math.max(0, turns.size() - count), turns.size());
    }
  }

  /** Turns 1 to {@code count}, of 100 tokens each. */
  private static List<PastTurn> turns(int count) {
    return IntStream.rangeClosed(1, count)
        .<PastTurn>mapToObj(id -> new FakeTurn(TurnId.of(id), OptionalInt.of(100)))
        .toList();
  }

  private static PastTurns past(int count, int shownFrom, int lastInput) {
    return new FakePast(turns(count), Optional.of(TurnId.of(shownFrom)), OptionalInt.of(lastInput));
  }

  private static PastTurns unsized(int count, int shownFrom) {
    return new FakePast(turns(count), Optional.of(TurnId.of(shownFrom)), OptionalInt.empty());
  }

  private static List<Integer> ids(List<PastTurn> turns) {
    return turns.stream().map(turn -> (int) turn.id().value()).toList();
  }

  private static HistoryContributor capped(int tokens) {
    return HistoryContributor.capped(tokens);
  }

  private static List<Integer> range(int from, int through) {
    return IntStream.rangeClosed(from, through).boxed().toList();
  }

  @Nested
  class The_cap {

    @Test
    void below_the_cap_the_past_goes_on_from_where_it_began() {
      assertThat(ids(capped(1_000).history(past(10, 3, 900))))
          .containsExactly(3, 4, 5, 6, 7, 8, 9, 10);
    }

    @Test
    void past_the_cap_it_is_cut_to_about_half() {
      assertThat(ids(capped(1_000).history(past(10, 1, 1_050)))).containsExactly(7, 8, 9, 10);
    }

    @Test
    void exactly_at_the_cap_nothing_is_cut() {
      assertThat(ids(capped(1_000).history(past(10, 1, 1_000)))).isEqualTo(range(1, 10));
    }

    @Test
    void the_last_turn_stays_when_it_alone_passes_the_cap() {
      var past =
          new FakePast(
              List.of(
                  new FakeTurn(TurnId.of(1), OptionalInt.of(100)),
                  new FakeTurn(TurnId.of(2), OptionalInt.of(5_000))),
              Optional.of(TurnId.of(1)),
              OptionalInt.of(5_200));

      assertThat(ids(capped(1_000).history(past))).containsExactly(2);
    }

    @Test
    void no_turns_gives_no_turns() {
      var past = new FakePast(List.of(), Optional.empty(), OptionalInt.empty());

      assertThat(capped(1_000).history(past)).isEmpty();
    }

    @Test
    void with_nothing_shown_before_all_of_them_are_shown() {
      var past = new FakePast(turns(3), Optional.empty(), OptionalInt.empty());

      assertThat(ids(capped(1_000).history(past))).containsExactly(1, 2, 3);
    }

    @Test
    void a_cap_of_0_is_refused() {
      assertThatThrownBy(() -> HistoryContributor.capped(0))
          .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void says_what_it_is() {
      assertThat(capped(1_000)).hasToString("HistoryContributor.capped(1000)");
    }
  }

  @Nested
  class With_no_size_reported {

    @Test
    void forty_turns_stay_forty() {
      assertThat(ids(capped(1_000).history(unsized(40, 1)))).isEqualTo(range(1, 40));
    }

    @Test
    void forty_one_become_the_newest_twenty() {
      assertThat(ids(capped(1_000).history(unsized(41, 1)))).isEqualTo(range(22, 41));
    }

    @Test
    void a_cut_followed_by_a_failed_call_without_a_size_begins_at_the_same_turn_again() {
      // The failed call showed from turn 7, and the last size is the one that brought the cut on.
      var cut = capped(1_000).history(past(10, 1, 1_050));
      var again = capped(1_000).history(past(11, 1, 1_050));

      assertThat(ids(cut)).first().isEqualTo(7);
      assertThat(ids(again)).first().isEqualTo(7);
    }
  }

  @Nested
  class A_cap_too_small_for_everything_else {

    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(CappedHistory.class);

    @BeforeEach
    void listen() {
      logged.start();
      logger.addAppender(logged);
    }

    @AfterEach
    void stop() {
      logger.detachAppender(logged);
    }

    @Test
    void is_warned_about_with_the_cap_in_the_warning() {
      capped(1_000).history(past(3, 1, 1_500));

      assertThat(logged.list)
          .singleElement()
          .satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage()).contains("1000");
          });
    }

    @Test
    void is_not_warned_about_when_a_shown_turn_has_no_size() {
      var past =
          new FakePast(
              List.of(
                  new FakeTurn(TurnId.of(1), OptionalInt.empty()),
                  new FakeTurn(TurnId.of(2), OptionalInt.of(100))),
              Optional.of(TurnId.of(1)),
              OptionalInt.of(1_200));

      capped(1_000).history(past);

      assertThat(logged.list).isEmpty();
    }

    @Test
    void is_not_warned_about_when_the_turns_make_up_the_difference() {
      capped(1_000).history(past(10, 1, 1_050));

      assertThat(logged.list).isEmpty();
    }
  }
}
