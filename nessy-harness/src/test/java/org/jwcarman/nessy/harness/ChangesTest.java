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

import java.util.List;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.harness.ReturnFact.CustomerVerified;
import org.jwcarman.nessy.harness.ReturnFact.ReasonGiven;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class ChangesTest {

  private static final ReturnFact A = new ReasonGiven("too big");
  private static final ReturnFact B = new ReasonGiven("damaged");
  private static final ReturnFact C = new CustomerVerified();

  private final Changes<ReturnFact> changes = new Changes<>(RecordFamily.facts(ReturnFact.class));

  @Nested
  class Establishing {

    @Test
    void adds_a_fact_that_was_not_known() {
      changes.establish(C);

      assertThat(changes.appliedTo(List.of(A))).containsExactly(A, C);
    }

    @Test
    void does_nothing_to_the_latest_of_its_type() {
      changes.establish(A);

      assertThat(changes.appliedTo(List.of(A, C))).containsExactly(A, C);
    }

    @Test
    void makes_a_fact_changed_back_to_the_newest() {
      changes.establish(A);

      assertThat(changes.appliedTo(List.of(A, B))).containsExactly(B, A);
    }
  }

  @Nested
  class Refuting {

    @Test
    void ends_a_known_fact() {
      changes.refute(A);

      assertThat(changes.appliedTo(List.of(A, C))).containsExactly(C);
    }

    @Test
    void does_nothing_to_a_fact_that_is_not_known() {
      changes.refute(A);

      assertThat(changes.appliedTo(List.of(C))).containsExactly(C);
    }
  }

  @Nested
  class The_last_change_of_a_fact {

    @Test
    void is_the_one_that_counts_when_it_refutes() {
      changes.establish(A);
      changes.refute(A);

      assertThat(changes.appliedTo(List.of())).isEmpty();
    }

    @Test
    void is_the_one_that_counts_when_it_establishes() {
      changes.refute(A);
      changes.establish(A);

      assertThat(changes.appliedTo(List.of(A, B))).containsExactly(B, A);
    }

    @Test
    void is_kept_in_the_order_it_was_made() {
      changes.establish(A);
      changes.establish(C);
      changes.refute(A);

      assertThat(changes.inOrder())
          .containsExactly(new Changes.Change<>(C, true), new Changes.Change<>(A, false));
    }
  }

  @Nested
  class Clearing {

    @Test
    void ends_everything_known() {
      changes.clear();

      assertThat(changes.appliedTo(List.of(A, C))).isEmpty();
      assertThat(changes.cleared()).isTrue();
      assertThat(changes.isEmpty()).isFalse();
    }

    @Test
    void drops_the_changes_made_before_it() {
      changes.establish(C);
      changes.clear();
      changes.establish(A);

      assertThat(changes.appliedTo(List.of(B))).containsExactly(A);
    }
  }

  @Nested
  class No_changes {

    @Test
    void are_empty_and_clear_nothing() {
      assertThat(changes.isEmpty()).isTrue();
      assertThat(changes.cleared()).isFalse();
      assertThat(changes.appliedTo(List.of(A))).containsExactly(A);
    }
  }

  @Nested
  class Each_change_says_what_it_does {

    @Test
    void nothing() {
      changes.establish(A);
      changes.refute(B);

      assertThat(changes.stepsFrom(List.of(A)))
          .containsExactly(
              new Changes.Step<>(A, false, false), new Changes.Step<>(B, false, false));
    }

    @Test
    void adds_or_ends() {
      changes.establish(C);
      changes.refute(A);

      assertThat(changes.stepsFrom(List.of(A)))
          .containsExactly(new Changes.Step<>(C, false, true), new Changes.Step<>(A, true, false));
    }

    @Test
    void ends_and_adds_a_fact_changed_back_to() {
      changes.establish(A);
      changes.establish(B);

      assertThat(changes.stepsFrom(List.of(A, B)))
          .containsExactly(new Changes.Step<>(A, true, true), new Changes.Step<>(B, true, true));
    }

    @Test
    void after_clearing_as_though_nothing_were_known() {
      changes.clear();
      changes.establish(A);

      assertThat(changes.stepsFrom(List.of(A, B)))
          .containsExactly(new Changes.Step<>(A, false, true));
    }
  }
}
