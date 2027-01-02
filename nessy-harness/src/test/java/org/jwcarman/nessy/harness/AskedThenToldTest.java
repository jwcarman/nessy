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
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.ask;

import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.harness.Harnesses.Outcomes;
import org.jwcarman.nessy.harness.Harnesses.Ref;
import org.springframework.jdbc.core.simple.JdbcClient;

/** A type whose agents were asked, and are told after the next start. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AskedThenToldTest {

  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();

  private final Outcomes<String> outcomes = new Outcomes<>();

  private AskHarness<String, String, Ref> asked(Harnesses.Server server) {
    return server
        .factory
        .harness(type.value())
        .input(String.class)
        .instructions("You answer.")
        .inference(new ScriptedModel(_ -> Samples.answer("fine")), OPTIONS)
        .deliver(Ref.class, outcomes)
        .build();
  }

  @Test
  void a_type_with_a_question_waiting_is_not_told_until_it_is_answered() {
    Ref first;
    try (var server = Harnesses.server()) {
      asked(server);
      first = waiting();
    }

    try (var server = Harnesses.server()) {
      var factory = server.factory;
      var told =
          factory
              .harness(type.value())
              .input(String.class)
              .instructions("You listen.")
              .inference(new ScriptedModel(_ -> Samples.answer("ok")), OPTIONS);
      assertThatThrownBy(told::build)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(type.value())
          .hasMessageContaining("its agents were asked and 1 outcome is still to be delivered");

      // Nothing was started, so this factory can still be given the type, and be asked.
      var harness = asked(server);
      ask(harness, agent, "and?");

      assertThat(outcomes.of(first)).isInstanceOf(AskOutcome.Answered.class);
    }
  }

  /** A question as it is left when the process stops before the question's turn begins. */
  private Ref waiting() {
    var recipient = Ref.fresh();
    JdbcClient.create(Harnesses.dataSource())
        .sql(
            "INSERT INTO nessy_backlog"
                + " (id, agent_type, agent_id, place, input, arrived_at, recipient_kind, recipient)"
                + " VALUES (?, ?, ?, 1, convert_to('\"well?\"', 'UTF8'), now(), 'application', ?)")
        .params(
            Ids.next(),
            type.value(),
            agent.value(),
            StoredJson.FACTS.create(Ref.class).encode(recipient))
        .update();
    return recipient;
  }
}
