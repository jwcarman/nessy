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
import org.jwcarman.nessy.harness.ReturnFact.OrderConfirmed;
import org.jwcarman.nessy.harness.ReturnFact.ReasonGiven;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class KnowledgeRendererTest {

  private final KnowledgeRenderer<ReturnFact> renderer =
      KnowledgeRenderer.eachFact(fact ->
          switch (fact) {
            case CustomerVerified verified -> "The customer's identity is verified.";
            case OrderConfirmed(String order) -> "Order " + order + " is confirmed.";
            case ReasonGiven(String reason) -> reason;
          });

  private static Knowledge<ReturnFact> knowing(ReturnFact... facts) {
    return new Known<>(List.of(facts));
  }

  @Nested
  class A_line_for_each_fact {

    @Test
    void shows_what_is_known_and_what_is_no_longer_true() {
      var rendered =
          renderer.render(knowing(new CustomerVerified()), List.of(new OrderConfirmed("7")));

      assertThat(rendered)
          .isEqualTo(
              """
              The customer's identity is verified.
              No longer true:
              Order 7 is confirmed.\
              """);
    }

    @Test
    void has_no_heading_when_nothing_was_refuted() {
      assertThat(renderer.render(knowing(new CustomerVerified()), List.of()))
          .isEqualTo("The customer's identity is verified.");
    }

    @Test
    void leaves_out_a_line_that_is_null_or_blank() {
      KnowledgeRenderer<ReturnFact> quiet =
          KnowledgeRenderer.eachFact(fact ->
              switch (fact) {
                case CustomerVerified verified -> null;
                case OrderConfirmed confirmed -> "  ";
                case ReasonGiven(String reason) -> reason;
              });

      var rendered =
          quiet.render(
              knowing(new CustomerVerified(), new ReasonGiven("damaged")),
              List.of(new OrderConfirmed("7")));

      assertThat(rendered).isEqualTo("damaged");
    }

    @Test
    void is_empty_when_nothing_is_left() {
      assertThat(renderer.render(knowing(), List.of())).isEmpty();
    }
  }

  @Nested
  class Knowledge_that_is_known {

    private final Knowledge<ReturnFact> knowledge =
        knowing(new ReasonGiven("too big"), new CustomerVerified(), new ReasonGiven("damaged"));

    @Test
    void gives_everything_oldest_first() {
      assertThat(knowledge.all())
          .containsExactly(
              new ReasonGiven("too big"), new CustomerVerified(), new ReasonGiven("damaged"));
    }

    @Test
    void gives_the_facts_of_one_type_and_the_latest_of_them() {
      assertThat(knowledge.all(ReasonGiven.class))
          .containsExactly(new ReasonGiven("too big"), new ReasonGiven("damaged"));
      assertThat(knowledge.latest(ReasonGiven.class)).contains(new ReasonGiven("damaged"));
      assertThat(knowledge.latest(OrderConfirmed.class)).isEmpty();
    }

    @Test
    void says_whether_it_has_one_of_a_type() {
      assertThat(knowledge.has(CustomerVerified.class)).isTrue();
      assertThat(knowledge.has(OrderConfirmed.class)).isFalse();
    }
  }
}
