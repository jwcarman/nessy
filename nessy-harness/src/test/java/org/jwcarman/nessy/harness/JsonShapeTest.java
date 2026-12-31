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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.json.JsonMapper;

/** The schema of a type, and reading what a model wrote for it. */
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class JsonShapeTest {

  record Verdict(boolean fraud, String why, Optional<String> note) {}

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
  @JsonSubTypes({
    @JsonSubTypes.Type(value = Cat.class, name = "cat"),
    @JsonSubTypes.Type(value = Dog.class, name = "dog")
  })
  sealed interface Pet {}

  record Cat(String name) implements Pet {}

  record Dog(String name, int tricks) implements Pet {}

  enum Color {
    RED,
    GREEN
  }

  record Described(@Schema(description = "what it costs") BigDecimal price) {}

  record Basket(List<Verdict> verdicts, List<String> words) {}

  record Node(String name, List<Node> children) {}

  record Picky(int count) {
    Picky {
      if (count > 3) {
        throw new IllegalStateException("too many");
      }
    }
  }

  record Asserting(int count) {
    Asserting {
      if (count > 3) {
        throw new AssertionError("too many");
      }
    }
  }

  record Labels(Map<String, Optional<String>> labels) {}

  record Anything(Object found) {}

  sealed interface Untagged permits Yes, No {}

  record Yes(String why) implements Untagged {}

  record No(String why) implements Untagged {}

  record Holds(Untagged verdict) {}

  record InOptional(Optional<Untagged> verdict) {}

  record InList(List<Untagged> verdicts) {}

  record InMap(Map<String, Untagged> verdicts) {}

  abstract static class Base {
    public String why;
  }

  /** Its one subtype is itself an interface, so there is no class to make. */
  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
  sealed interface Hollow permits Middle {}

  non-sealed interface Middle extends Hollow {}

  @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
  @JsonSubTypes(@JsonSubTypes.Type(Classed.class))
  sealed interface ByClass permits Classed {}

  record Classed(String why) implements ByClass {}

  record TaggedWhereHeld(
      @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
          @JsonSubTypes(@JsonSubTypes.Type(value = Yes.class, name = "yes"))
          Untagged verdict,
      @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
          @JsonSubTypes(@JsonSubTypes.Type(value = Yes.class, name = "yes"))
          List<Untagged> others) {}

  static final class Made {
    final String why;

    private Made(String why) {
      this.why = why;
    }

    @JsonCreator
    static Made of(String why) {
      return new Made(why);
    }
  }

  interface Factory {
    @JsonCreator
    static Factory of(String why) {
      return new Factory() {};
    }
  }

  @JsonDeserialize(using = OwnReader.class)
  interface SelfRead {}

  static final class OwnReader extends ValueDeserializer<SelfRead> {
    @Override
    public SelfRead deserialize(JsonParser parser, DeserializationContext context) {
      return new SelfRead() {};
    }
  }

  record AsGiven(@JsonDeserialize(as = Yes.class) Untagged verdict) {}

  record Everything(
      Object anything,
      JsonNode node,
      Map<String, Object> map,
      List<String> list,
      Collection<Integer> collection,
      Number number,
      CharSequence text,
      Made made,
      Factory factory,
      SelfRead own,
      AsGiven asGiven,
      Node tree,
      Optional<Pet> pet,
      Map<String, List<Pet>> pets,
      ByClass byClass) {}

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
  sealed interface Undeclared permits Bare {}

  record Bare(String why) implements Undeclared {}

  record HoldsUndeclared(Undeclared verdict) {}

  @JsonTypeInfo(use = JsonTypeInfo.Id.SIMPLE_NAME, property = "kind")
  sealed interface UndeclaredBySimpleName permits Plain {}

  record Plain(String why) implements UndeclaredBySimpleName {}

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
  @JsonSubTypes(@JsonSubTypes.Type(value = Shown.class, name = "shown"))
  sealed interface Declared permits Shown {}

  record Shown(String why) implements Declared {}

  record HoldsDeclared(Declared verdict) {}

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
  @JsonSubTypes({
    @JsonSubTypes.Type(value = Left.class, name = "left"),
    @JsonSubTypes.Type(value = Right.class, name = "right")
  })
  sealed interface Side {}

  record Left(String why) implements Side {}

  record Right(String why) implements Side {}

  record Paired(java.util.Map.Entry<String, Integer> pair) {}

  static final class YesReader extends ValueDeserializer<Untagged> {
    @Override
    public Untagged deserialize(JsonParser parser, DeserializationContext context) {
      return new Yes("read");
    }
  }

  record ReadItsOwnWay(
      @JsonDeserialize(contentUsing = YesReader.class) Optional<Untagged> verdict) {}

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
  sealed interface ListedLater permits Later {}

  record Later(String why) implements ListedLater {}

  record ListsThem(
      @JsonSubTypes(@JsonSubTypes.Type(value = Later.class, name = "later")) ListedLater verdict) {}

  private static JsonNode schema(Class<?> type) {
    return JsonMapper.shared().readTree(JsonShape.of(type).schema().json());
  }

  private static List<String> required(JsonNode schema) {
    List<String> names = new ArrayList<>();
    schema.get("required").forEach(name -> names.add(name.asString()));
    return names;
  }

  @Nested
  class A_schema {

    @Test
    void an_object_is_described_as_it_is() {
      var schema = schema(Verdict.class);

      assertThat(schema.get("type").asString()).isEqualTo("object");
      assertThat(required(schema)).containsExactlyInAnyOrder("fraud", "why");
      assertThat(schema.get("properties").has("value")).isFalse();
    }

    @Test
    void what_is_not_an_object_is_wrapped() {
      for (Class<?> type : List.of(Pet.class, Color.class, String[].class, String.class)) {
        var schema = schema(type);

        assertThat(schema.get("type").asString()).as(type.getSimpleName()).isEqualTo("object");
        assertThat(required(schema)).as(type.getSimpleName()).containsExactly("value");
        assertThat(schema.get("properties").has("value")).as(type.getSimpleName()).isTrue();
        assertThat(schema.get("properties").get("value").has("$defs"))
            .as(type.getSimpleName())
            .isFalse();
      }
    }

    @Test
    void a_type_that_could_never_be_read_is_refused() {
      assertThatThrownBy(() -> JsonShape.of(Untagged.class))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> JsonShape.of(Holds.class))
          .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void the_refusal_names_the_type_that_cannot_be_read() {
      assertThatThrownBy(() -> JsonShape.of(Holds.class))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(Untagged.class.getName());
    }

    @Test
    void such_a_type_is_found_wherever_it_is_held() {
      for (Class<?> type :
          List.of(
              InOptional.class,
              InList.class,
              InMap.class,
              Untagged[].class,
              Base.class,
              Runnable.class)) {
        assertThatThrownBy(() -> JsonShape.of(type))
            .as(type.getSimpleName())
            .isInstanceOf(IllegalArgumentException.class);
      }
    }

    @Test
    void a_tagged_type_with_no_class_that_jackson_knows_is_refused() {
      for (Class<?> type : List.of(Hollow.class)) {
        assertThatThrownBy(() -> JsonShape.of(type))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining(type.getName());
      }
    }

    @Test
    void a_sealed_type_told_apart_by_names_nobody_listed_is_refused() {
      for (Class<?> type : List.of(Undeclared.class, HoldsUndeclared.class)) {
        assertThatThrownBy(() -> JsonShape.of(type))
            .as(type.getSimpleName())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining(Undeclared.class.getName())
            .hasMessageContaining("@JsonSubTypes");
      }
      assertThatThrownBy(() -> JsonShape.of(UndeclaredBySimpleName.class))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("@JsonSubTypes");
    }

    @Test
    void the_same_type_with_its_kinds_listed_is_read_back() {
      var alone = JsonShape.of(Declared.class).read("{\"kind\":\"shown\",\"why\":\"x\"}");
      var held =
          JsonShape.of(HoldsDeclared.class)
              .read("{\"verdict\":{\"kind\":\"shown\",\"why\":\"x\"}}");

      assertThat(alone).isEqualTo(new Shown("x"));
      assertThat(held).isEqualTo(new HoldsDeclared(new Shown("x")));
    }

    @Test
    void what_jackson_can_read_is_accepted() {
      for (Class<?> type :
          List.of(
              Object.class,
              JsonNode.class,
              Map.class,
              List.class,
              Collection.class,
              Number.class,
              CharSequence.class,
              Made.class,
              Factory.class,
              SelfRead.class,
              AsGiven.class,
              TaggedWhereHeld.class,
              ByClass.class,
              Node.class,
              Pet.class,
              Everything.class,
              Left.class,
              Paired.class,
              ReadItsOwnWay.class,
              ListsThem.class)) {
        assertThatCode(() -> JsonShape.of(type))
            .as(type.getSimpleName())
            .doesNotThrowAnyException();
      }
    }

    @Test
    void a_description_is_passed_on() {
      var price = schema(Described.class).get("properties").get("price");

      assertThat(price.get("description").asString()).isEqualTo("what it costs");
    }
  }

  @Nested
  class Reading {

    @Test
    void what_is_wrapped_is_read_back() {
      var words = JsonShape.of(String[].class).read("{\"value\":[\"a\",\"b\"]}");
      var pet =
          JsonShape.of(Pet.class)
              .read("{\"value\":{\"kind\":\"dog\",\"name\":\"Rex\",\"tricks\":2}}");
      var color = JsonShape.of(Color.class).read("{\"value\":\"GREEN\"}");
      var text = JsonShape.of(String.class).read("{\"value\":\"yes\"}");

      assertThat(words).containsExactly("a", "b");
      assertThat(pet).isEqualTo(new Dog("Rex", 2));
      assertThat(color).isEqualTo(Color.GREEN);
      assertThat(text).isEqualTo("yes");
    }

    @Test
    void an_optional_property_may_be_absent_or_null() {
      var shape = JsonShape.of(Verdict.class);

      var absent = shape.read("{\"fraud\":true,\"why\":\"x\"}");
      var none = shape.read("{\"fraud\":true,\"why\":\"x\",\"note\":null}");

      assertThat(absent).isEqualTo(new Verdict(true, "x", Optional.empty()));
      assertThat(none).isEqualTo(absent);
    }

    @Test
    void a_null_property_deep_inside_is_taken_as_absent_and_a_null_item_is_not() {
      var shape = JsonShape.of(Basket.class);
      var nested =
          "{\"verdicts\":[{\"fraud\":false,\"why\":\"x\",\"note\":null}],\"words\":[\"a\"]}";
      var nullItem = "{\"verdicts\":[],\"words\":[\"a\",null]}";

      var basket = shape.read(nested);

      assertThat(basket.verdicts()).containsExactly(new Verdict(false, "x", Optional.empty()));
      assertThatThrownBy(() -> shape.read(nullItem))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("/words/1");
    }

    /** Such a type is described by reference, which is not an object as far as the root says. */
    @Test
    void a_type_that_holds_itself_is_wrapped_and_read() {
      var node =
          JsonShape.of(Node.class)
              .read("{\"value\":{\"name\":\"a\",\"children\":[{\"name\":\"b\",\"children\":[]}]}}");

      assertThat(node).isEqualTo(new Node("a", List.of(new Node("b", List.of()))));
    }

    @Test
    void an_amount_is_read_digit_for_digit() {
      var described = JsonShape.of(Described.class).read("{\"price\":0.10000000000000000001}");

      assertThat(described.price()).isEqualTo(new BigDecimal("0.10000000000000000001"));
    }

    @Test
    void an_error_the_type_itself_throws_is_not_fitting() {
      var shape = JsonShape.of(Asserting.class);

      assertThatThrownBy(() -> shape.read("{\"count\":4}"))
          .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void a_map_entry_whose_value_is_null_is_kept() {
      var read = JsonShape.of(Labels.class).read("{\"labels\":{\"a\":null,\"b\":\"x\"}}");

      assertThat(read.labels())
          .containsOnly(Map.entry("a", Optional.empty()), Map.entry("b", Optional.of("x")));
    }

    @Test
    void a_null_the_schema_allows_in_a_required_property_fits() {
      var read = JsonShape.of(Anything.class).read("{\"found\":null}");

      assertThat(read).isEqualTo(new Anything(null));
    }

    @Test
    void one_kind_of_a_sealed_type_is_read_when_it_is_asked_for_by_itself() {
      var left = JsonShape.of(Left.class).read("{\"kind\":\"left\",\"why\":\"x\"}");

      assertThat(left).isEqualTo(new Left("x"));
    }

    @Test
    void a_map_entry_is_read() {
      var paired = JsonShape.of(Paired.class).read("{\"pair\":{\"a\":1}}");

      assertThat(paired.pair()).isEqualTo(java.util.Map.entry("a", 1));
    }

    @Test
    void a_missing_property_does_not_fit() {
      var shape = JsonShape.of(Verdict.class);

      assertThatThrownBy(() -> shape.read("{\"fraud\":true}"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("why");
    }

    @Test
    void a_null_where_a_value_is_needed_does_not_fit() {
      var shape = JsonShape.of(Verdict.class);

      assertThatThrownBy(() -> shape.read("{\"fraud\":true,\"why\":null}"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("why");
    }

    @Test
    void text_that_is_not_json_does_not_fit() {
      var shape = JsonShape.of(Verdict.class);

      for (String text : List.of("I think so", "", "{\"fraud\":true,\"why\":\"x\"} and more")) {
        assertThatThrownBy(() -> shape.read(text)).isInstanceOf(IllegalArgumentException.class);
      }
    }

    @Test
    void what_the_type_itself_turns_down_does_not_fit() {
      var shape = JsonShape.of(Picky.class);

      assertThatThrownBy(() -> shape.read("{\"count\":4}"))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }
}
