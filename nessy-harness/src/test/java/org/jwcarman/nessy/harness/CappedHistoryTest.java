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
import java.time.Instant;
import java.util.ArrayList;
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
import org.jwcarman.codec.BoundCodecFactory;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest.ShownTurns;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest.TurnRange;
import org.jwcarman.nessy.inference.Failure;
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
    public BoundCodecFactory<Saved, byte[]> encryption() {
      throw new UnsupportedOperationException("a history contributor saves nothing here");
    }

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

  /** The past as it is read from these events. No turn's words are asked for. */
  private static PastTurns stored(List<AgentEvent> events) {
    return new StoredPastTurns(
        new AgentType("fake"), AgentId.random(), TurnEvents.split(events), null);
  }

  /** One turn of one call, which showed all the turns before it. */
  private static List<AgentEvent> answeredTurn(long turn, Usage usage) {
    return List.of(
        started(turn),
        new AgentEvent.InferenceAnswered(
            Seq.of(turn * 2 + 1),
            TurnId.of(turn),
            PayloadRef.of("ref"),
            false,
            usage,
            Optional.of(showing(1, turn - 1))));
  }

  /** One turn that was refused before the model read it, so no size was reported. */
  private static List<AgentEvent> refusedTurn(long turn) {
    return List.of(
        started(turn),
        new AgentEvent.InferenceRefused(
            Seq.of(turn * 2 + 1),
            TurnId.of(turn),
            "content_filter",
            Usage.unreported(),
            Optional.of(showing(1, turn - 1))));
  }

  /** One turn whose only call showed these turns and failed, with no size reported. */
  private static List<AgentEvent> failedTurn(long turn, long from, long through) {
    return List.of(
        started(turn),
        new AgentEvent.InferenceFailed(
            Seq.of(turn * 2 + 1),
            TurnId.of(turn),
            new Failure.Unknown("lost"),
            Usage.unreported(),
            Optional.of(showing(from, through))));
  }

  private static AgentEvent started(long turn) {
    return new AgentEvent.TurnStarted(
        Seq.of(turn * 2),
        TurnId.of(turn),
        PayloadRef.of("ref"),
        "String",
        Instant.EPOCH,
        Instant.EPOCH);
  }

  /** A record of a call that showed these turns, or none where they end before they begin. */
  private static InferenceRequestManifest showing(long from, long through) {
    var history =
        through < from
            ? List.<ShownTurns>of()
            : List.of(
                new ShownTurns(
                    new TurnRange(TurnId.of(from), TurnId.of(through)), Optional.empty()));
    var ref = PayloadRef.of("ref");
    return new InferenceRequestManifest(
        "1",
        ref,
        ref,
        Optional.empty(),
        ref,
        Optional.empty(),
        Optional.empty(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        history);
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
    void turns_are_counted_again_once_a_vendor_stops_reporting_sizes() {
      var events = new ArrayList<AgentEvent>();
      events.addAll(answeredTurn(1, Usage.of("script", 900, 10)));
      for (int turn = 2; turn <= 41; turn++) {
        events.addAll(answeredTurn(turn, Usage.unreported()));
      }
      assertThat(ids(capped(1_000).history(stored(events)))).isEqualTo(range(22, 41));
    }

    @Test
    void a_refusal_with_no_size_does_not_cut_a_history_that_is_under_the_cap() {
      var events = new ArrayList<AgentEvent>();
      for (int turn = 1; turn <= 60; turn++) {
        events.addAll(answeredTurn(turn, Usage.of("script", 10 * turn, 10)));
      }
      assertThat(capped(1_000).history(stored(events))).hasSize(60);
      events.addAll(refusedTurn(61));

      assertThat(ids(capped(1_000).history(stored(events)))).isEqualTo(range(1, 60));
    }

    @Test
    void a_failed_call_after_a_cut_by_counting_does_not_cut_again_once_sizes_have_stopped() {
      var events = new ArrayList<AgentEvent>();
      events.addAll(answeredTurn(1, Usage.of("script", 900, 10)));
      for (int turn = 2; turn <= 41; turn++) {
        events.addAll(answeredTurn(turn, Usage.unreported()));
      }
      var cut = capped(1_000).history(stored(events));
      events.addAll(failedTurn(42, ids(cut).getFirst(), 41));

      var next = capped(1_000).history(stored(events));

      assertThat(ids(cut)).isEqualTo(range(22, 41));
      assertThat(ids(next)).isEqualTo(range(22, 42));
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

  /** A rule of an application's own that keeps the first turn in view, before those of the cap. */
  @Nested
  class With_the_first_turn_always_shown {

    private static List<PastTurn> firstAnd(List<PastTurn> others, PastTurns past) {
      var shown = new ArrayList<PastTurn>(past.turns().subList(0, Math.min(1, others.size())));
      others.stream().filter(turn -> !shown.contains(turn)).forEach(shown::add);
      return shown;
    }

    /** One turn of 100 tokens whose only call showed these turns, and was as big as they are. */
    private static List<AgentEvent> turnShowing(long turn, List<PastTurn> shown) {
      var runs =
          shown.stream()
              .map(each -> new ShownTurns(new TurnRange(each.id(), each.id()), Optional.empty()))
              .toList();
      var none = showing(1, 0);
      return List.of(
          started(turn),
          new AgentEvent.InferenceAnswered(
              Seq.of(turn * 2 + 1),
              TurnId.of(turn),
              PayloadRef.of("ref"),
              false,
              Usage.of("script", 100 * (shown.size() + 1), 100),
              Optional.of(
                  new InferenceRequestManifest(
                      none.engineVersion(),
                      none.instructions(),
                      none.tools(),
                      none.answerShape(),
                      none.options(),
                      none.summarizedThrough(),
                      none.tail(),
                      none.memory(),
                      none.state(),
                      none.ambient(),
                      none.summaries(),
                      runs))));
    }

    @Test
    void turns_that_were_cut_do_not_come_back() {
      HistoryContributor pinned = past -> firstAnd(capped(1_000).history(past), past);
      var events = new ArrayList<AgentEvent>();
      var most = 0;
      for (int turn = 1; turn <= 100; turn++) {
        var shown = pinned.history(stored(events));
        most = Math.max(most, shown.size());
        events.addAll(turnShowing(turn, shown));
      }

      // Ten turns are the cap, and the call that passes it has one more.
      assertThat(most).isBetween(5, 12);
    }

    @Test
    void the_cap_alone_does_not_bring_back_what_such_a_rule_had_left_out() {
      var events = new ArrayList<AgentEvent>();
      for (int turn = 1; turn <= 100; turn++) {
        var past = stored(events);
        events.addAll(turnShowing(turn, firstAnd(past.last(3), past)));
      }

      assertThat(capped(1_000).history(stored(events))).hasSizeBetween(1, 12);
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

  @Nested
  class A_turn_that_failed_for_good {

    private static AgentEvent asked(long turn, int seq, int input, long through) {
      return new AgentEvent.ActionsRequested(
          Seq.of(seq),
          TurnId.of(turn),
          PayloadRef.of("ref"),
          List.of(),
          Usage.of("a-model", input, 0),
          Optional.of(showing(1, through)));
    }

    @Test
    void does_not_cut_the_past_by_its_own_size() {
      var events = new ArrayList<AgentEvent>();
      for (int turn = 1; turn <= 5; turn++) {
        events.addAll(answeredTurn(turn, Usage.of("a-model", turn * 100, 0)));
      }
      // Its first call is 600. What a tool gave then makes its second 1,100, and its third fails.
      events.add(started(6));
      events.add(asked(6, 13, 600, 5));
      events.add(asked(6, 14, 1_100, 5));
      events.add(
          new AgentEvent.InferenceFailed(
              Seq.of(15),
              TurnId.of(6),
              new Failure.Permanent("a damaged file"),
              Usage.unreported(),
              Optional.of(showing(1, 5))));

      // Without turn 6, the past is about 500 of the 1,000 allowed.
      assertThat(ids(capped(1_000).history(stored(events)))).isEqualTo(range(1, 5));
    }
  }
}
