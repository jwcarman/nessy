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

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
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

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface Doubled {}

  static final class First {
    @JsonTypeName("same")
    record Same() implements Doubled {}
  }

  static final class Second {
    @JsonTypeName("same")
    record Same() implements Doubled {}
  }

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface Scored {
    @JsonTypeName("scores")
    record Scores(int[] values) implements Scored {}
  }

  interface Shape {}

  record Square(int side) implements Shape {}

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface Drawn {
    @JsonTypeName("drawing")
    record Drawing(Shape shape) implements Drawn {}
  }

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface Noted {
    @JsonTypeName("note")
    record Note(String text, Optional<String> by) implements Noted {}
  }

  record Money(int cents) {
    public boolean isZero() {
      return cents == 0;
    }
  }

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface Helped {
    @JsonTypeName("amount")
    record Amount(int cents, boolean isFinal) implements Helped {
      public boolean isLarge() {
        return cents > 100;
      }

      public String getLabel() {
        return cents + " cents";
      }
    }

    @JsonTypeName("paid")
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
    void is_saved_with_its_name_inside() {
      assertThat(new String(family.write(new ReasonGiven("damaged")), UTF_8))
          .isEqualTo("{\"type\":\"reason-given\",\"reason\":\"damaged\"}");
    }

    @Test
    void reads_back_as_it_was_written() {
      List<ReturnFact> facts =
          List.of(new ReasonGiven("damaged"), new OrderConfirmed("7"), new CustomerVerified());

      for (ReturnFact fact : facts) {
        assertThat(family.read(family.write(fact))).isEqualTo(fact);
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
      byte[] body = "{\"type\":\"gone\"}".getBytes(UTF_8);

      assertThatThrownBy(() -> family.read(body))
          .isInstanceOf(RecordFamily.UnreadableRecord.class)
          .hasMessageContaining("ReturnFact");
    }

    @Test
    void that_cannot_be_read_is_named_and_its_body_is_not_shown() {
      byte[] body = "{\"type\":\"reason-given\",\"reason\":hush".getBytes(UTF_8);

      assertThatThrownBy(() -> family.read(body))
          .isInstanceOf(RecordFamily.UnreadableRecord.class)
          .hasMessageContaining("ReturnFact")
          .hasMessageNotContaining("hush")
          .hasNoCause();
    }

    @Test
    void a_body_of_another_shape_is_unreadable() {
      byte[] body = "{\"type\":\"reason-given\",\"why\":\"damaged\"}".getBytes(UTF_8);

      assertThatThrownBy(() -> family.read(body)).isInstanceOf(RecordFamily.UnreadableRecord.class);
    }

    @Test
    void a_null_body_is_unreadable() {
      byte[] body = "null".getBytes(UTF_8);

      assertThatThrownBy(() -> family.read(body)).isInstanceOf(RecordFamily.UnreadableRecord.class);
    }

    @Test
    void a_body_that_lacks_a_component_is_unreadable() {
      var noted = RecordFamily.facts(Noted.class);
      byte[] body = "{\"type\":\"note\",\"text\":\"late\"}".getBytes(UTF_8);

      assertThatThrownBy(() -> noted.read(body)).isInstanceOf(RecordFamily.UnreadableRecord.class);
    }

    @Test
    void reads_back_a_null_component_and_an_empty_one() {
      var noted = RecordFamily.facts(Noted.class);
      List<Noted> notes =
          List.of(
              new Noted.Note(null, Optional.of("dana")), new Noted.Note("late", Optional.empty()));

      for (Noted note : notes) {
        assertThat(noted.read(noted.write(note))).isEqualTo(note);
      }
    }

    @Test
    void may_have_methods_of_its_own() {
      var helped = RecordFamily.facts(Helped.class);
      var amount = new Helped.Amount(500, true);

      byte[] body = helped.write(amount);

      assertThat(new String(body, UTF_8))
          .isEqualTo("{\"type\":\"amount\",\"cents\":500,\"isFinal\":true}");
      assertThat(helped.read(body)).isEqualTo(amount);
    }

    @Test
    void may_hold_a_record_that_has_methods_of_its_own() {
      var helped = RecordFamily.facts(Helped.class);
      var paid = new Helped.Paid(new Money(5));

      byte[] body = helped.write(paid);

      assertThat(new String(body, UTF_8)).isEqualTo("{\"type\":\"paid\",\"money\":{\"cents\":5}}");
      assertThat(helped.read(body)).isEqualTo(paid);
    }
  }

  /** As a family was when something was saved with it. */
  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface Before {
    @JsonTypeName("letter")
    record Mail(String address) implements Before {}

    @JsonTypeName("case")
    record Ticket(int number) implements Before {}
  }

  /** The same family, its classes renamed and their names kept. */
  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  @JsonSubTypes({
    @JsonSubTypes.Type(value = After.Post.class, name = "letter"),
    @JsonSubTypes.Type(value = After.Case.class, name = "case")
  })
  sealed interface After {
    record Post(String address) implements After {}

    record Case(int number) implements After {}
  }

  sealed interface Untagged {
    @JsonTypeName("one")
    record One() implements Untagged {}
  }

  @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
  sealed interface ByClass {
    @JsonTypeName("one")
    record One() implements ByClass {}
  }

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface Unnamed {
    @JsonTypeName("one")
    record One() implements Unnamed {}

    record Forgotten() implements Unnamed {}
  }

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type", defaultImpl = Lenient.One.class)
  sealed interface Lenient {
    @JsonTypeName("one")
    record One() implements Lenient {}
  }

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface Clashing {
    @JsonTypeName("one")
    record One(String type) implements Clashing {}
  }

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface RenamedClash {
    @JsonTypeName("one")
    record One(@JsonProperty("type") String sort) implements RenamedClash {}
  }

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
  sealed interface Elsewhere {
    @JsonTypeName("one")
    record One(String type) implements Elsewhere {}
  }

  record Alone(String type) {}

  @Nested
  class Names {

    @Test
    void let_a_class_be_renamed() {
      var before = RecordFamily.recipients(Before.class);
      var after = RecordFamily.recipients(After.class);
      byte[] letter = before.write(new Before.Mail("a@b"));

      assertThat(after.read(letter)).isEqualTo(new After.Post("a@b"));
      assertThat(after.read(before.write(new Before.Ticket(7)))).isEqualTo(new After.Case(7));
    }

    @Test
    void are_what_is_saved_and_never_that_of_a_class() {
      var family = RecordFamily.recipients(After.class);

      assertThat(new String(family.write(new After.Case(7)), UTF_8))
          .isEqualTo("{\"type\":\"case\",\"number\":7}");
    }

    @Test
    void are_not_written_for_a_record_that_is_the_whole_type() {
      var alone = RecordFamily.recipients(Alone.class);
      var value = new Alone("x");

      byte[] body = alone.write(value);

      assertThat(new String(body, UTF_8)).isEqualTo("{\"type\":\"x\"}");
      assertThat(alone.read(body)).isEqualTo(value);
    }

    @Test
    void leave_a_component_called_type_alone_where_the_name_is_saved_under_another() {
      var family = RecordFamily.facts(Elsewhere.class);
      var value = new Elsewhere.One("x");

      byte[] body = family.write(value);

      assertThat(new String(body, UTF_8)).isEqualTo("{\"kind\":\"one\",\"type\":\"x\"}");
      assertThat(family.read(body)).isEqualTo(value);
    }
  }

  @Nested
  class A_family_without_names {

    private void refused(Class<?> family, String... said) {
      assertThatThrownBy(() -> RecordFamily.facts(family))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContainingAll(said);
      assertThatThrownBy(() -> RecordFamily.recipients(family))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContainingAll(said);
    }

    @Test
    void is_refused_if_it_does_not_say_how_its_records_are_told_apart() {
      refused(Untagged.class, "Untagged", "@JsonTypeInfo");
      refused(ByClass.class, "ByClass", "Id.NAME");
    }

    @Test
    void is_refused_if_one_of_its_records_has_no_name() {
      refused(Unnamed.class, "Forgotten", "@JsonTypeName", "@JsonSubTypes");
    }

    @Test
    void is_refused_if_an_unknown_name_would_be_read_as_one_of_its_records() {
      refused(Lenient.class, "Lenient", "defaultImpl");
    }

    @Test
    void is_refused_if_a_component_is_saved_where_the_name_is() {
      refused(Clashing.class, "Clashing$One", "type");
      refused(RenamedClash.class, "RenamedClash$One", "type");
    }
  }

  /** One record is named by the interface, and the other names itself. */
  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  @JsonSubTypes(@JsonSubTypes.Type(value = Mixed.Listed.class, name = "listed"))
  sealed interface Mixed {
    record Listed(int number) implements Mixed {}

    @JsonTypeName("itself")
    record Itself(int number) implements Mixed {}
  }

  /** Listed without a name by the interface, and named by itself. */
  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  @JsonSubTypes(@JsonSubTypes.Type(value = ListedBare.Itself.class))
  sealed interface ListedBare {
    @JsonTypeName("itself")
    record Itself(int number) implements ListedBare {}
  }

  @Nested
  class A_family_named_in_both_ways {

    @Test
    void is_refused_if_the_list_leaves_a_record_out() {
      assertThatThrownBy(() -> RecordFamily.facts(Mixed.class))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContainingAll("Mixed$Itself", "@JsonSubTypes", "add it there");
      assertThatThrownBy(() -> RecordFamily.recipients(Mixed.class))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContainingAll("Mixed$Itself", "@JsonSubTypes", "add it there");
    }

    @Test
    void reads_back_a_record_that_is_listed_without_a_name_and_names_itself() {
      var family = RecordFamily.recipients(ListedBare.class);
      var value = new ListedBare.Itself(2);

      byte[] body = family.write(value);

      assertThat(new String(body, UTF_8)).isEqualTo("{\"type\":\"itself\",\"number\":2}");
      assertThat(family.read(body)).isEqualTo(value);
    }
  }

  @Nested
  class A_body_read_strictly {

    private final RecordFamily<ReturnFact> family = RecordFamily.facts(ReturnFact.class);

    @Test
    void may_have_no_property_that_its_record_has_not() {
      byte[] body =
          "{\"type\":\"reason-given\",\"reason\":\"damaged\",\"why\":\"hush\"}".getBytes(UTF_8);

      assertThatThrownBy(() -> family.read(body))
          .isInstanceOf(RecordFamily.UnreadableRecord.class)
          .hasMessageNotContaining("hush");
    }

    @Test
    void must_say_its_name() {
      byte[] body = "{\"reason\":\"damaged\"}".getBytes(UTF_8);

      assertThatThrownBy(() -> family.read(body)).isInstanceOf(RecordFamily.UnreadableRecord.class);
    }
  }
}
