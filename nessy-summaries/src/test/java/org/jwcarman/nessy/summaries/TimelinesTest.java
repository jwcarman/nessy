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
import static org.jwcarman.nessy.summaries.Pasts.numbers;
import static org.jwcarman.nessy.summaries.Pasts.range;
import static org.jwcarman.nessy.summaries.Pasts.turn;
import static org.jwcarman.nessy.summaries.Pasts.unsized;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.harness.HistoryContributor;
import org.jwcarman.nessy.harness.PastTurn;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;

/** The rules, with a limit of 1,000: 250 is kept whole, 250 is a run and 250 is when to fold. */
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class TimelinesTest {

  private static final Section LINE =
      new Section(
          "earlier-turns", "Some turns between these summaries and what follows are not shown.");

  private static final Section NONE_SUMMARIZED =
      new Section("earlier-turns", "Earlier turns of this conversation are not shown.");

  private final Timelines rules = new Timelines(1000);

  private static Written written(long from, long through, String text) {
    return new Written(TurnId.of(from), TurnId.of(through), text, Usage.unreported());
  }

  /** One summary of the turns 1 through this one. */
  private static Timeline summarizedThrough(long through) {
    return new Timeline(List.of(written(1, through, "so far")), 1);
  }

  private static Timeline nothing() {
    return new Timeline(List.of(), 0);
  }

  private List<List<Long>> due(Pasts past, Timeline timeline) {
    return rules.due(past, timeline).stream().map(Pasts::numbers).toList();
  }

  @Nested
  class What_is_due {

    @Test
    void is_every_turn_but_the_newest_quarter_in_runs_of_a_quarter() {
      assertThat(due(Pasts.of(10, 100).called(1, 1001), nothing()))
          .containsExactly(range(1, 2), range(3, 4), range(5, 6), range(7, 8));
    }

    @Test
    void is_nothing_at_the_limit() {
      assertThat(due(Pasts.of(10, 100).called(1, 1000), nothing())).isEmpty();
    }

    @Test
    void is_nothing_for_a_call_made_before_the_newest_summaries_were_saved() {
      assertThat(due(Pasts.of(10, 100).called(1, 1001), summarizedThrough(6))).isEmpty();
    }

    @Test
    void is_the_turns_that_were_left_out_and_are_not_summarized() {
      assertThat(due(Pasts.of(10, 100).called(9, 600), summarizedThrough(6)))
          .containsExactly(range(7, 8));
    }

    @Test
    void is_every_turn_that_was_left_out_even_where_it_would_fit_in_the_newest_quarter() {
      // The newest 25 fit in 250, but only 51 through 60 are shown.
      var due = due(Pasts.of(60, 10).called(51, 300), nothing());

      assertThat(due.stream().flatMap(List::stream).toList()).containsAll(range(1, 50));
    }

    @Test
    void is_a_run_of_its_own_for_a_turn_bigger_than_a_run() {
      var past = Pasts.of(100, 100, 400, 100, 100, 100, 100).called(1, 1001);

      assertThat(due(past, nothing())).containsExactly(range(1, 2), range(3, 3), range(4, 5));
    }

    @Test
    void is_never_the_last_turn_however_big() {
      assertThat(due(Pasts.of(5000).called(1, 5001), nothing())).isEmpty();
    }

    @Test
    void is_nothing_before_the_first_call() {
      assertThat(due(Pasts.of(10, 100), nothing())).isEmpty();
    }

    @Test
    void is_nothing_where_no_size_was_reported_and_no_turn_was_left_out() {
      assertThat(due(Pasts.of(10, 100).calledUnsized(1), nothing())).isEmpty();
    }

    @Test
    void takes_in_turns_left_out_where_no_size_was_reported() {
      assertThat(due(Pasts.of(10, 100).calledUnsized(9), nothing())).hasSize(4);
    }

    /** Twenty turns whose words come to about 100 tokens each. */
    private static Pasts wordy(OptionalInt reported) {
      return Pasts.of()
          .with(
              LongStream.rangeClosed(1, 20)
                  .mapToObj(n -> worded(n, reported, Turn.of("x".repeat(400))))
                  .toList());
    }

    private static PastTurn worded(long number, OptionalInt reported, Turn turn) {
      return new Pasts.Worded(TurnId.of(number), reported, turn.ended(new Turn.Result.Failed()));
    }

    @Test
    void measures_a_turn_of_unknown_size_by_its_text() {
      var due = due(wordy(OptionalInt.empty()).called(1, 2000), nothing());

      assertThat(due).hasSize(9).allSatisfy(run -> assertThat(run).hasSize(2));
    }

    @Test
    void measures_a_turn_by_its_text_where_the_reported_size_is_smaller() {
      var due = due(wordy(OptionalInt.of(3)).called(1, 2000), nothing());

      assertThat(due).hasSize(9).allSatisfy(run -> assertThat(run).hasSize(2));
    }

    @Test
    void counts_the_arguments_and_results_of_calls_uncut() {
      var call = new Block.ToolCall("1", "read", "a".repeat(600));
      var calls =
          new Exchange(List.of(call), List.of(ToolResult.of(call, "r".repeat(600))), List.of());
      var past =
          Pasts.of()
              .with(
                  Stream.of(1L, 2L, 3L)
                      .map(n -> worded(n, OptionalInt.of(1), Turn.of("go").with(calls)))
                      .toList())
              .called(1, 1001);

      // Each is over 300 tokens, so none shares a run and only the last stays.
      assertThat(due(past, nothing())).containsExactly(List.of(1L), List.of(2L));
    }

    @Test
    void reads_no_turn_until_a_run_is_asked_for_and_none_twice() {
      var read = new ArrayList<Long>();
      var turns =
          LongStream.rangeClosed(1, 100)
              .<PastTurn>mapToObj(n -> new Pasts.Watched(turn(n, 100), () -> read.add(n)))
              .toList();
      var runs = rules.runsDue(Pasts.of().with(turns).called(1, 1001), nothing());

      assertThat(read).isEmpty();
      runs.next();
      runs.next();

      // The three newest tell what stays whole, and the fifth that the second run is full.
      assertThat(read).containsExactly(100L, 99L, 98L, 1L, 2L, 3L, 4L, 5L);
    }

    @Test
    void goes_over_a_turn_that_was_refused_without_a_word() {
      var past =
          Pasts.of()
              .with(Stream.of(1, 2, 4, 5, 9, 10, 11).map(n -> turn(n, 100)).toList())
              .called(1, 1001);

      assertThat(due(past, nothing()))
          .containsExactly(List.of(1L, 2L), List.of(4L, 5L), List.of(9L));
    }
  }

  @Nested
  class What_is_folded {

    private static Written ofTokens(long turn, int tokens) {
      return written(turn, turn, "x".repeat(tokens * 4));
    }

    @Test
    void is_the_oldest_until_they_make_up_half_and_at_least_two() {
      var summaries = List.of(ofTokens(1, 90), ofTokens(2, 90), ofTokens(3, 90));

      assertThat(rules.toFold(summaries)).isEqualTo(summaries.subList(0, 2));
    }

    @Test
    void is_two_where_the_oldest_alone_is_half() {
      var summaries = List.of(ofTokens(1, 300), ofTokens(2, 10), ofTokens(3, 10));

      assertThat(rules.toFold(summaries)).isEqualTo(summaries.subList(0, 2));
    }

    @Test
    void is_as_many_as_it_takes_to_make_half() {
      var summaries = List.of(ofTokens(1, 30), ofTokens(2, 30), ofTokens(3, 30), ofTokens(4, 180));

      assertThat(rules.toFold(summaries)).isEqualTo(summaries);
    }

    @Test
    void is_nothing_while_they_make_up_a_quarter_or_less() {
      assertThat(rules.toFold(List.of(ofTokens(1, 80), ofTokens(2, 80), ofTokens(3, 80))))
          .isEmpty();
    }

    @Test
    void is_nothing_where_there_is_one_summary() {
      assertThat(rules.toFold(List.of(ofTokens(1, 900)))).isEmpty();
    }
  }

  @Nested
  class What_is_shown {

    @Test
    void is_cut_at_twice_the_limit_and_a_line_says_so() {
      var past = Pasts.of(10, 300).called(1, 2001);
      var capped = HistoryContributor.capped(2000).history(past);

      assertThat(capped).hasSizeLessThan(10);
      assertThat(rules.history(past, nothing())).isEqualTo(capped);
      assertThat(rules.summaries(past, nothing())).containsExactly(NONE_SUMMARIZED);
    }

    @Test
    void is_not_cut_where_the_last_call_showed_a_turn_now_summarized() {
      var past = Pasts.of(10, 300).called(1, 2001);

      assertThat(numbers(rules.history(past, summarizedThrough(4)))).isEqualTo(range(5, 10));
      assertThat(rules.summaries(past, summarizedThrough(4)))
          .containsExactly(new Section("summary", "so far"));
    }

    @Test
    void has_the_line_last_among_the_summaries() {
      var past = Pasts.of(10, 300).called(5, 2001);

      assertThat(rules.summaries(past, summarizedThrough(2)))
          .containsExactly(new Section("summary", "so far"), LINE);
    }

    @Test
    void stays_left_out_while_no_summary_covers_it() {
      var past = Pasts.of(10, 100).called(5, 500);

      assertThat(numbers(rules.history(past, nothing()))).isEqualTo(range(5, 10));
      assertThat(rules.summaries(past, nothing())).containsExactly(NONE_SUMMARIZED);
    }

    @Test
    void has_no_line_where_only_refused_turns_lie_between() {
      var past =
          Pasts.of().with(Stream.of(1, 2, 5, 6).map(n -> turn(n, 100)).toList()).called(5, 500);

      assertThat(numbers(rules.history(past, summarizedThrough(2)))).containsExactly(5L, 6L);
      assertThat(rules.summaries(past, summarizedThrough(2)))
          .containsExactly(new Section("summary", "so far"));
    }

    @Test
    void is_everything_before_the_first_call() {
      var past = Pasts.of().with(List.of(unsized(1)));

      assertThat(numbers(rules.history(past, nothing()))).containsExactly(1L);
      assertThat(rules.summaries(past, nothing())).isEmpty();
    }
  }

  @Nested
  class A_limit {

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 3, Integer.MAX_VALUE / 2 + 1, Integer.MAX_VALUE})
    void that_leaves_no_quarter_or_cannot_be_doubled_is_rejected(int limit) {
      assertThatThrownBy(() -> new Timelines(limit)).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {4, Integer.MAX_VALUE / 2})
    void at_either_end_of_what_will_do_works(int limit) {
      var past = Pasts.of(3, 1).called(1, 2);

      assertThat(new Timelines(limit).history(past, nothing())).hasSize(3);
    }
  }
}
