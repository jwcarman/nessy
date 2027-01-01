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

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.harness.FactFamily.UnreadableFact;
import org.jwcarman.nessy.harness.FactLog.Row;
import org.jwcarman.nessy.harness.ReturnFact.CustomerVerified;
import org.jwcarman.nessy.harness.ReturnFact.OrderConfirmed;
import org.jwcarman.nessy.harness.ReturnFact.ReasonGiven;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class FactLogTest {

  private static final ReturnFact DAMAGED = new ReasonGiven("damaged");
  private static final ReturnFact UNWANTED = new ReasonGiven("unwanted");
  private static final ReturnFact ORDER = new OrderConfirmed("A-1");
  private static final ReturnFact VERIFIED = new CustomerVerified();

  private static final TurnId FIRST = TurnId.of(1);
  private static final TurnId SECOND = TurnId.of(10);

  private static Row<ReturnFact> row(ReturnFact fact, TurnId turn, long established) {
    return new Row<>(() -> fact, turn, Seq.of(established), Optional.empty(), Optional.empty());
  }

  private static Row<ReturnFact> refuted(
      ReturnFact fact, TurnId turn, long established, long refuted) {
    return new Row<>(
        () -> fact, turn, Seq.of(established), Optional.of(Seq.of(refuted)), Optional.empty());
  }

  private static Row<ReturnFact> cleared(
      ReturnFact fact, TurnId turn, long established, long cleared) {
    return new Row<>(
        () -> fact, turn, Seq.of(established), Optional.empty(), Optional.of(Seq.of(cleared)));
  }

  /** A row whose body no longer says what it did. */
  private static Row<ReturnFact> unreadable(Optional<Seq> cleared) {
    var family = FactFamily.of(ReturnFact.class);
    return new Row<>(
        () -> family.read("NoSuchFact", new byte[0]), FIRST, Seq.of(2), Optional.empty(), cleared);
  }

  private static FactLog.Span span(long began, long last) {
    return new FactLog.Span(Seq.of(began), Seq.of(last));
  }

  /** The turns that TurnId 1 and TurnId 10 name. */
  private static final FactLog.Span FIRST_TURN = span(1, 9);

  private static final FactLog.Span SECOND_TURN = span(10, 14);

  @SafeVarargs
  private static FactLog<ReturnFact> log(Row<ReturnFact>... rows) {
    return new FactLog<>(List.of(rows));
  }

  @Nested
  class What_is_known {

    private final FactLog<ReturnFact> log = log(refuted(DAMAGED, FIRST, 3, 7));

    @Test
    void does_not_hold_a_fact_before_it_is_established() {
      assertThat(log.known(Seq.of(2))).isEmpty();
    }

    @Test
    void holds_a_fact_from_when_it_is_established_until_it_is_refuted() {
      assertThat(log.known(Seq.of(3))).containsExactly(DAMAGED);
      assertThat(log.known(Seq.of(6))).containsExactly(DAMAGED);
    }

    @Test
    void does_not_hold_a_fact_from_when_it_is_refuted() {
      assertThat(log.known(Seq.of(7))).isEmpty();
      assertThat(log.knownNow()).isEmpty();
    }

    @Test
    void does_not_hold_a_fact_from_when_it_is_cleared() {
      var cleared = log(cleared(DAMAGED, FIRST, 3, 7));

      assertThat(cleared.known(Seq.of(6))).containsExactly(DAMAGED);
      assertThat(cleared.known(Seq.of(7))).isEmpty();
      assertThat(cleared.knownNow()).isEmpty();
    }

    @Test
    void is_in_the_order_of_the_rows() {
      var three = log(row(ORDER, FIRST, 2), row(DAMAGED, FIRST, 2), row(VERIFIED, SECOND, 11));

      assertThat(three.knownNow()).containsExactly(ORDER, DAMAGED, VERIFIED);
      assertThat(three.known(Seq.of(10))).containsExactly(ORDER, DAMAGED);
    }
  }

  @Nested
  class What_was_refuted {

    private final FactLog<ReturnFact> log = log(refuted(DAMAGED, FIRST, 3, 12));

    @Test
    void is_not_given_before_it_is_refuted() {
      assertThat(log.refuted(Seq.of(11), Seq.of(10), List.of(FIRST_TURN))).isEmpty();
    }

    @Test
    void is_given_while_the_turn_that_established_it_is_in_the_context() {
      assertThat(log.refuted(Seq.of(25), Seq.of(20), List.of(FIRST_TURN))).containsExactly(DAMAGED);
    }

    @Test
    void is_not_given_once_that_turn_has_left_the_context() {
      assertThat(log.refuted(Seq.of(25), Seq.of(20), List.of(span(13, 19)))).isEmpty();
    }

    @Test
    void is_given_if_it_was_known_when_the_turn_began_though_its_own_turn_is_not_there() {
      assertThat(log.refuted(Seq.of(15), Seq.of(10), List.of())).containsExactly(DAMAGED);
    }

    @Test
    void is_not_given_once_it_is_established_again() {
      var again = log(refuted(DAMAGED, FIRST, 3, 12), row(DAMAGED, SECOND, 14));

      assertThat(again.refuted(Seq.of(13), Seq.of(10), List.of(FIRST_TURN)))
          .containsExactly(DAMAGED);
      assertThat(again.refuted(Seq.of(14), Seq.of(10), List.of(FIRST_TURN))).isEmpty();
    }

    @Test
    void is_given_if_it_was_known_only_in_the_middle_of_a_shown_turn() {
      var brief = log(refuted(DAMAGED, FIRST, 12, 13));

      assertThat(brief.refuted(Seq.of(25), Seq.of(20), List.of(SECOND_TURN)))
          .containsExactly(DAMAGED);
    }

    @Test
    void is_not_given_if_the_event_that_began_the_shown_turn_refuted_it() {
      var atTheStart = log(refuted(DAMAGED, FIRST, 3, 10));

      assertThat(atTheStart.refuted(Seq.of(25), Seq.of(20), List.of(SECOND_TURN))).isEmpty();
    }

    @Test
    void is_not_given_if_it_was_known_only_before_every_shown_turn() {
      var earlier = log(refuted(DAMAGED, FIRST, 3, 7));

      assertThat(earlier.refuted(Seq.of(25), Seq.of(20), List.of(SECOND_TURN))).isEmpty();
    }

    @Test
    void is_in_the_order_it_was_refuted_with_each_equal_fact_once() {
      var several =
          log(
              refuted(DAMAGED, FIRST, 2, 9),
              refuted(ORDER, FIRST, 3, 5),
              refuted(DAMAGED, SECOND, 11, 13));

      assertThat(several.refuted(Seq.of(20), Seq.of(15), List.of(FIRST_TURN, SECOND_TURN)))
          .containsExactly(ORDER, DAMAGED);
    }
  }

  @Nested
  class After_a_clear {

    private final FactLog<ReturnFact> log =
        log(
            new Row<>(
                () -> DAMAGED, FIRST, Seq.of(2), Optional.of(Seq.of(4)), Optional.of(Seq.of(8))),
            cleared(ORDER, FIRST, 3, 8));

    @Test
    void neither_known_nor_refuted_facts_are_given() {
      assertThat(log.knownNow()).isEmpty();
      assertThat(log.refuted(Seq.of(8), Seq.of(1), List.of(FIRST_TURN))).isEmpty();
    }

    @Test
    void what_was_refuted_is_still_given_as_of_before_it() {
      assertThat(log.refuted(Seq.of(7), Seq.of(1), List.of(FIRST_TURN))).containsExactly(DAMAGED);
    }

    @Test
    void a_fact_refuted_at_the_same_event_is_neither() {
      var both =
          log(
              new Row<>(
                  () -> DAMAGED, FIRST, Seq.of(2), Optional.of(Seq.of(8)), Optional.of(Seq.of(8))));

      assertThat(both.known(Seq.of(8))).isEmpty();
      assertThat(both.refuted(Seq.of(8), Seq.of(1), List.of(FIRST_TURN))).isEmpty();
    }
  }

  @Nested
  class A_row_that_cannot_be_read {

    @Test
    void does_not_matter_once_it_is_cleared() {
      var log = log(unreadable(Optional.of(Seq.of(5))), row(UNWANTED, SECOND, 11));

      assertThat(log.knownNow()).containsExactly(UNWANTED);
    }

    @Test
    void is_not_read_to_say_what_was_refuted_in_turns_that_are_gone() {
      var family = FactFamily.of(ReturnFact.class);
      var log =
          log(
              new Row<>(
                  () -> family.read("NoSuchFact", new byte[0]),
                  FIRST,
                  Seq.of(2),
                  Optional.of(Seq.of(4)),
                  Optional.empty()));

      assertThat(log.refuted(Seq.of(20), Seq.of(15), List.of(SECOND_TURN))).isEmpty();
    }

    @Test
    void is_an_error_while_it_is_known() {
      var log = log(unreadable(Optional.empty()));

      assertThatThrownBy(log::knownNow).isInstanceOf(UnreadableFact.class);
    }
  }

  @Nested
  class Whether_anything_changed {

    private final FactLog<ReturnFact> log =
        log(
            new Row<>(
                () -> DAMAGED, FIRST, Seq.of(3), Optional.of(Seq.of(6)), Optional.of(Seq.of(9))));

    @Test
    void counts_establishing_refuting_and_clearing() {
      assertThat(log.changed(Seq.of(2), Seq.of(3))).isTrue();
      assertThat(log.changed(Seq.of(5), Seq.of(6))).isTrue();
      assertThat(log.changed(Seq.of(8), Seq.of(9))).isTrue();
    }

    @Test
    void leaves_out_the_first_event_and_takes_the_last() {
      assertThat(log.changed(Seq.of(3), Seq.of(5))).isFalse();
      assertThat(log.changed(Seq.of(6), Seq.of(8))).isFalse();
      assertThat(log.changed(Seq.of(9), Seq.of(20))).isFalse();
      assertThat(log.changed(Seq.NONE, Seq.of(2))).isFalse();
    }
  }
}
