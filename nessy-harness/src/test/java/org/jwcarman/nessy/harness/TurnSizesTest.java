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

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.backend.event.ActionRequest;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest.Section;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest.ShownTurns;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest.TurnRange;
import org.jwcarman.nessy.inference.Failure;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class TurnSizesTest {

  private static final PayloadRef REF = PayloadRef.of("ref");

  private static InferenceRequestManifest showing(List<Section> summaries, ShownTurns... history) {
    return new InferenceRequestManifest(
        "1",
        REF,
        REF,
        Optional.empty(),
        REF,
        Optional.empty(),
        Optional.empty(),
        List.of(),
        List.of(),
        List.of(),
        summaries,
        List.of(history));
  }

  private static InferenceRequestManifest showing(ShownTurns... history) {
    return showing(List.of(), history);
  }

  private static ShownTurns run(long from, long through) {
    return new ShownTurns(new TurnRange(TurnId.of(from), TurnId.of(through)), Optional.empty());
  }

  private static ShownTurns differently(long turn) {
    return new ShownTurns(
        new TurnRange(TurnId.of(turn), TurnId.of(turn)), Optional.of(PayloadRef.of("other")));
  }

  private static Usage input(int tokens) {
    return Usage.of("script", tokens, 50);
  }

  private static AgentEvent started(long turn) {
    return new AgentEvent.TurnStarted(
        Seq.of(turn), TurnId.of(turn), REF, "String", Instant.EPOCH, Instant.EPOCH);
  }

  private static AgentEvent asked(long turn, Usage usage, InferenceRequestManifest manifest) {
    return new AgentEvent.ActionsRequested(
        Seq.of(turn + 1),
        TurnId.of(turn),
        REF,
        List.<ActionRequest>of(),
        usage,
        Optional.of(manifest));
  }

  private static AgentEvent answered(long turn, Usage usage, InferenceRequestManifest manifest) {
    return new AgentEvent.InferenceAnswered(
        Seq.of(turn + 2), TurnId.of(turn), REF, false, usage, Optional.of(manifest));
  }

  private static AgentEvent refused(long turn, Usage usage, InferenceRequestManifest manifest) {
    return new AgentEvent.InferenceRefused(
        Seq.of(turn + 2), TurnId.of(turn), "unsafe", usage, Optional.of(manifest));
  }

  private static AgentEvent failed(long turn, InferenceRequestManifest manifest) {
    return new AgentEvent.InferenceFailed(
        Seq.of(turn + 2),
        TurnId.of(turn),
        new Failure.Unknown("lost"),
        Usage.unreported(),
        Optional.of(manifest));
  }

  private static TurnSizes sizes(AgentEvent... events) {
    return TurnSizes.of(TurnEvents.split(List.of(events)));
  }

  private static OptionalInt added(TurnSizes sizes, long turn) {
    return sizes.added().get(TurnId.of(turn));
  }

  @Nested
  class What_a_turn_added {

    @Test
    void a_turn_adds_what_the_next_first_call_grew_by() {
      var sizes =
          sizes(
              started(1),
              answered(1, Usage.unreported(), showing()),
              started(10),
              answered(10, input(1_000), showing(run(1, 1))),
              started(20),
              answered(20, input(1_700), showing(run(1, 1), run(10, 10))));

      assertThat(added(sizes, 10)).hasValue(700);
    }

    @Test
    void a_run_of_turns_stands_for_those_that_are_over_and_not_refused() {
      var sizes =
          sizes(
              started(1),
              answered(1, input(500), showing()),
              started(5),
              refused(5, input(700), showing(run(1, 1))),
              started(10),
              answered(10, input(1_000), showing(run(1, 1))),
              started(20),
              answered(20, input(1_700), showing(run(1, 10))));

      assertThat(added(sizes, 10)).hasValue(700);
    }

    @Test
    void a_refused_turn_adds_nothing_to_the_past() {
      var sizes =
          sizes(
              started(1),
              refused(1, input(1_000), showing()),
              started(10),
              answered(10, input(1_100), showing()));

      assertThat(added(sizes, 1)).hasValue(100);
    }

    @Test
    void a_turn_after_which_the_past_changed_adds_what_its_own_calls_grew_by_and_its_answer() {
      var sizes =
          sizes(
              started(1),
              answered(1, Usage.unreported(), showing()),
              started(10),
              asked(10, input(1_000), showing(run(1, 1))),
              answered(10, input(1_400), showing(run(1, 1))),
              started(20),
              answered(20, input(1_700), showing(run(10, 10))));

      assertThat(added(sizes, 10)).hasValue(450);
    }

    @Test
    void a_turn_shown_differently_is_a_change_to_the_past() {
      var sizes =
          sizes(
              started(1),
              answered(1, Usage.unreported(), showing()),
              started(10),
              answered(10, input(1_000), showing(run(1, 1))),
              started(20),
              answered(20, input(1_700), showing(run(1, 1), differently(10))));

      assertThat(added(sizes, 10)).hasValue(50);
    }

    @Test
    void new_summaries_are_a_change_to_the_past() {
      var sizes =
          sizes(
              started(1),
              answered(1, Usage.unreported(), showing()),
              started(10),
              answered(10, input(1_000), showing(run(1, 1))),
              started(20),
              answered(
                  20,
                  input(1_700),
                  showing(List.of(new Section("summary", REF)), run(1, 1), run(10, 10))));

      assertThat(added(sizes, 10)).hasValue(50);
    }

    @Test
    void the_last_turn_is_measured_by_its_own_calls() {
      var sizes =
          sizes(
              started(1),
              answered(1, Usage.unreported(), showing()),
              started(10),
              asked(10, input(1_000), showing(run(1, 1))),
              answered(10, input(1_400), showing(run(1, 1))));

      assertThat(added(sizes, 10)).hasValue(450);
    }

    @Test
    void a_count_that_shrank_is_not_used() {
      var sizes =
          sizes(
              started(10),
              asked(10, input(1_000), showing()),
              answered(10, input(1_400), showing()),
              started(20),
              answered(20, input(900), showing(run(10, 10))));

      assertThat(added(sizes, 10)).hasValue(450);
    }

    @Test
    void a_turn_whose_calls_reported_nothing_has_no_size() {
      var sizes = sizes(started(10), answered(10, Usage.unreported(), showing()));

      assertThat(added(sizes, 10)).isEmpty();
    }

    @Test
    void an_answer_of_no_reported_size_leaves_the_turn_without_one() {
      var sizes = sizes(started(10), answered(10, Usage.of("script", 1_000, null), showing()));

      assertThat(added(sizes, 10)).isEmpty();
    }
  }

  @Nested
  class Which_call_is_the_first {

    @Test
    void a_later_rounds_size_is_never_taken_as_the_first() {
      var sizes =
          sizes(
              started(10),
              asked(10, Usage.unreported(), showing()),
              answered(10, input(1_400), showing()));

      assertThat(added(sizes, 10)).isEmpty();
    }
  }

  @Nested
  class The_last_call {

    @Test
    void a_call_that_reported_no_size_is_passed_over_for_the_last_one_that_did() {
      var sizes =
          sizes(
              started(10),
              answered(10, input(120_000), showing(run(1, 9))),
              started(20),
              failed(20, showing(run(4, 10))));

      assertThat(sizes.lastInput()).hasValue(120_000);
      assertThat(sizes.shownFrom()).contains(TurnId.of(1));
    }

    @Test
    void an_answer_that_reported_no_size_is_the_last_call() {
      var sizes =
          sizes(
              started(10),
              answered(10, input(120_000), showing(run(1, 9))),
              started(20),
              answered(20, Usage.unreported(), showing(run(4, 10))));

      assertThat(sizes.lastInput()).isEmpty();
      assertThat(sizes.shownFrom()).contains(TurnId.of(4));
    }

    @Test
    void a_request_for_actions_that_reported_no_size_is_the_last_call() {
      var sizes =
          sizes(
              started(10),
              answered(10, input(120_000), showing(run(1, 9))),
              started(20),
              asked(20, Usage.unreported(), showing(run(4, 10))));

      assertThat(sizes.lastInput()).isEmpty();
      assertThat(sizes.shownFrom()).contains(TurnId.of(4));
    }

    @Test
    void a_refusal_that_reported_no_size_is_passed_over() {
      var sizes =
          sizes(
              started(10),
              answered(10, input(120_000), showing(run(1, 9))),
              started(20),
              refused(20, Usage.unreported(), showing(run(4, 10))));

      assertThat(sizes.lastInput()).hasValue(120_000);
      assertThat(sizes.shownFrom()).contains(TurnId.of(1));
    }

    @Test
    void a_refusal_that_reported_a_size_is_passed_over_too() {
      var sizes =
          sizes(
              started(10),
              answered(10, input(120_000), showing(run(1, 9))),
              started(20),
              refused(20, input(90_000), showing(run(4, 10))));

      assertThat(sizes.lastInput()).hasValue(120_000);
      assertThat(sizes.shownFrom()).contains(TurnId.of(1));
    }

    @Test
    void where_nothing_ever_reported_the_last_call_says_where_the_past_began() {
      var sizes =
          sizes(
              started(10),
              answered(10, Usage.unreported(), showing(run(1, 9))),
              started(20),
              failed(20, showing(run(4, 10))));

      assertThat(sizes.lastInput()).isEmpty();
      assertThat(sizes.shownFrom()).contains(TurnId.of(4));
    }

    @Test
    void a_call_that_showed_no_past_began_with_its_own_turn() {
      var sizes = sizes(started(10), answered(10, input(1_000), showing()));

      assertThat(sizes.shownFrom()).contains(TurnId.of(10));
    }

    @Test
    void the_past_began_after_the_last_turn_that_was_left_out() {
      var sizes =
          sizes(
              started(1),
              answered(1, Usage.unreported(), showing()),
              started(5),
              answered(5, Usage.unreported(), showing(run(1, 1))),
              started(10),
              answered(10, Usage.unreported(), showing(run(1, 5))),
              started(20),
              answered(20, input(900), showing(run(1, 1), run(10, 10))));

      assertThat(sizes.shownFrom()).contains(TurnId.of(10));
    }

    @Test
    void two_runs_with_no_turn_between_them_are_one_stretch() {
      var sizes =
          sizes(
              started(1),
              answered(1, Usage.unreported(), showing()),
              started(5),
              answered(5, Usage.unreported(), showing(run(1, 1))),
              started(10),
              answered(10, Usage.unreported(), showing(run(1, 5))),
              started(20),
              answered(20, input(900), showing(run(1, 1), differently(5), run(10, 10))));

      assertThat(sizes.shownFrom()).contains(TurnId.of(1));
    }

    @Test
    void a_refused_turn_between_two_runs_does_not_break_the_stretch() {
      var sizes =
          sizes(
              started(1),
              answered(1, Usage.unreported(), showing()),
              started(5),
              refused(5, Usage.unreported(), showing(run(1, 1))),
              started(10),
              answered(10, Usage.unreported(), showing(run(1, 1))),
              started(20),
              answered(20, input(900), showing(run(1, 1), differently(10))));

      assertThat(sizes.shownFrom()).contains(TurnId.of(1));
    }

    @Test
    void before_any_call_there_is_neither() {
      var sizes = sizes(started(10));

      assertThat(sizes.lastInput()).isEmpty();
      assertThat(sizes.shownFrom()).isEmpty();
    }
  }
}
