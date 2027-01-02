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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.harness.ReturnFact.CustomerVerified;
import org.jwcarman.nessy.harness.ReturnFact.OrderConfirmed;
import org.jwcarman.nessy.harness.ReturnFact.ReasonGiven;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class RecordFamilyTest {

  interface Open {}

  sealed interface Layered {
    sealed interface Inner extends Layered {}

    record Leaf() implements Inner {}
  }

  sealed interface Doubled {}

  static final class First {
    record Same() implements Doubled {}
  }

  static final class Second {
    record Same() implements Doubled {}
  }

  sealed interface Scored {
    record Scores(int[] values) implements Scored {}
  }

  interface Shape {}

  record Square(int side) implements Shape {}

  sealed interface Drawn {
    record Drawing(Shape shape) implements Drawn {}
  }

  sealed interface Noted {
    record Note(String text, Optional<String> by) implements Noted {}
  }

  record Money(int cents) {
    public boolean isZero() {
      return cents == 0;
    }
  }

  sealed interface Helped {
    record Amount(int cents, boolean isFinal) implements Helped {
      public boolean isLarge() {
        return cents > 100;
      }

      public String getLabel() {
        return cents + " cents";
      }
    }

    record Paid(Money money) implements Helped {}
  }

  @Nested
  class A_family {

    @Test
    void is_refused_if_it_is_not_sealed() {
      assertThatThrownBy(() -> RecordFamily.facts(Open.class))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Open");
    }

    @Test
    void is_refused_if_it_has_anything_but_records_in_it() {
      assertThatThrownBy(() -> RecordFamily.facts(Layered.class))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Inner");
    }

    @Test
    void is_refused_if_two_of_its_records_have_one_name() {
      assertThatThrownBy(() -> RecordFamily.facts(Doubled.class))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Same");
    }

    @Test
    void says_what_type_it_is() {
      assertThat(RecordFamily.facts(ReturnFact.class).type()).isEqualTo(ReturnFact.class);
    }
  }

  @Nested
  class A_fact {

    private final RecordFamily<ReturnFact> family = RecordFamily.facts(ReturnFact.class);

    @Test
    void is_named_for_its_record() {
      assertThat(family.nameOf(new ReasonGiven("damaged"))).isEqualTo("ReasonGiven");
    }

    @Test
    void reads_back_as_it_was_written() {
      List<ReturnFact> facts =
          List.of(new ReasonGiven("damaged"), new OrderConfirmed("7"), new CustomerVerified());

      for (ReturnFact fact : facts) {
        assertThat(family.read(family.nameOf(fact), family.write(fact))).isEqualTo(fact);
      }
    }

    @Test
    void is_refused_if_it_would_not_read_back_equal() {
      var scored = RecordFamily.facts(Scored.class);
      var scores = new Scored.Scores(new int[] {1, 2});

      assertThatThrownBy(() -> scored.write(scores))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Scores");
    }

    @Test
    void is_refused_if_it_cannot_be_read_back_at_all() {
      var drawn = RecordFamily.facts(Drawn.class);
      var drawing = new Drawn.Drawing(new Square(2));

      assertThatThrownBy(() -> drawn.write(drawing))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Drawing")
          .hasNoCause();
    }

    @Test
    void cannot_be_read_under_a_name_the_family_has_not() {
      byte[] body = "{}".getBytes(UTF_8);

      assertThatThrownBy(() -> family.read("Gone", body))
          .isInstanceOf(RecordFamily.UnreadableRecord.class)
          .hasMessageContaining("Gone");
    }

    @Test
    void that_cannot_be_read_is_named_and_its_body_is_not_shown() {
      byte[] body = "{\"reason\":hush".getBytes(UTF_8);

      assertThatThrownBy(() -> family.read("ReasonGiven", body))
          .isInstanceOf(RecordFamily.UnreadableRecord.class)
          .hasMessageContaining("ReasonGiven")
          .hasMessageNotContaining("hush")
          .hasNoCause();
    }

    @Test
    void a_body_of_another_shape_is_unreadable() {
      byte[] body = "{\"why\":\"damaged\"}".getBytes(UTF_8);

      assertThatThrownBy(() -> family.read("ReasonGiven", body))
          .isInstanceOf(RecordFamily.UnreadableRecord.class);
    }

    @Test
    void a_null_body_is_unreadable() {
      byte[] body = "null".getBytes(UTF_8);

      assertThatThrownBy(() -> family.read("ReasonGiven", body))
          .isInstanceOf(RecordFamily.UnreadableRecord.class);
    }

    @Test
    void a_body_with_an_unknown_property_is_unreadable() {
      byte[] body = "{\"reason\":\"damaged\",\"why\":\"hush\"}".getBytes(UTF_8);

      assertThatThrownBy(() -> family.read("ReasonGiven", body))
          .isInstanceOf(RecordFamily.UnreadableRecord.class)
          .hasMessageNotContaining("hush");
    }

    @Test
    void a_body_that_lacks_a_component_is_unreadable() {
      var noted = RecordFamily.facts(Noted.class);
      byte[] body = "{\"text\":\"late\"}".getBytes(UTF_8);

      assertThatThrownBy(() -> noted.read("Note", body))
          .isInstanceOf(RecordFamily.UnreadableRecord.class);
    }

    @Test
    void reads_back_a_null_component_and_an_empty_one() {
      var noted = RecordFamily.facts(Noted.class);
      List<Noted> notes =
          List.of(
              new Noted.Note(null, Optional.of("dana")), new Noted.Note("late", Optional.empty()));

      for (Noted note : notes) {
        assertThat(noted.read("Note", noted.write(note))).isEqualTo(note);
      }
    }

    @Test
    void may_have_methods_of_its_own() {
      var helped = RecordFamily.facts(Helped.class);
      var amount = new Helped.Amount(500, true);

      byte[] body = helped.write(amount);

      assertThat(new String(body, UTF_8)).isEqualTo("{\"cents\":500,\"isFinal\":true}");
      assertThat(helped.read("Amount", body)).isEqualTo(amount);
    }

    @Test
    void may_hold_a_record_that_has_methods_of_its_own() {
      var helped = RecordFamily.facts(Helped.class);
      var paid = new Helped.Paid(new Money(5));

      byte[] body = helped.write(paid);

      assertThat(new String(body, UTF_8)).isEqualTo("{\"money\":{\"cents\":5}}");
      assertThat(helped.read("Paid", body)).isEqualTo(paid);
    }
  }
}
