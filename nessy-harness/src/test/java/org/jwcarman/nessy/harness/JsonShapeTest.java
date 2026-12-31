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

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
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
