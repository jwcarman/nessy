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
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;

import java.time.Duration;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Customizer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

/** A type whose agents were asked, and are told after the next start. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AskedThenToldTest {

  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();

  private AskHarness<String, String> asked(Harnesses.Server server) {
    return server.factory.createAsk(
        type,
        String.class,
        String.class,
        config ->
            config
                .instructions("You answer.")
                .inference(new ScriptedModel(_ -> Samples.answer("fine")), OPTIONS));
  }

  @Test
  void a_type_with_a_question_waiting_is_not_told_until_it_is_answered()
      throws InterruptedException {
    String id;
    try (var server = Harnesses.server()) {
      asked(server);
      id = waiting(server);
    }

    try (var server = Harnesses.server()) {
      var factory = server.factory;
      Customizer<HarnessConfig<String, Void>> told =
          config ->
              config
                  .instructions("You listen.")
                  .inference(new ScriptedModel(_ -> Samples.answer("ok")), OPTIONS);
      assertThatThrownBy(() -> factory.create(type, String.class, told))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(type.value())
          .hasMessageContaining("its agents were asked and 1 questions are still to be answered");

      // Nothing was started, so this factory can still be given the type, and be asked.
      var harness = asked(server);
      harness.ask(agent, "and?");

      assertThat(harness.answer(id).await(LIMIT)).get().isInstanceOf(AskOutcome.Answered.class);
    }
  }

  /** A question as it is left when the process stops before the question's turn begins. */
  private String waiting(Harnesses.Server server) {
    var answers =
        new Answers(
            new JdbcTemplate(Harnesses.dataSource()),
            type,
            Harnesses.transactions(),
            server.mailboxes,
            Duration.ofDays(1));
    var id = answers.open();
    JdbcClient.create(Harnesses.dataSource())
        .sql(
            "INSERT INTO nessy_backlog (agent_type, agent_id, input, arrived_at, answer_to)"
                + " VALUES (?, ?, convert_to('\"well?\"', 'UTF8'), now(), ?)")
        .params(type.value(), agent.value(), id)
        .update();
    return id;
  }
}
