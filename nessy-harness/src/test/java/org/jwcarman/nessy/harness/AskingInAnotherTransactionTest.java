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
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.ask;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.harness.Harnesses.Outcomes;
import org.jwcarman.nessy.harness.Harnesses.Ref;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Questions asked in a transaction that is not simply the one they are saved in. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AskingInAnotherTransactionTest {

  private final AgentId agent = AgentId.random();
  private final Outcomes<String> outcomes = new Outcomes<>();
  private final Harnesses.Server server = Harnesses.server();
  private final AskHarness<String, String, Ref> harness =
      server
          .factory
          .harness(Harnesses.freshType().value())
          .input(String.class)
          .instructions("You answer.")
          .inference(new ScriptedModel(_ -> Samples.answer("fine")), OPTIONS)
          .deliver(Ref.class, outcomes)
          .build();

  @AfterEach
  void close() {
    server.close();
  }

  /** Rolls back a transaction of another database's manager, which the question never joined. */
  private Ref askWhileAnotherDatabaseRollsBack() {
    var elsewhere =
        new TransactionTemplate(new DataSourceTransactionManager(Harnesses.anotherDataSource()));
    return elsewhere.execute(status -> {
      var recipient = ask(harness, agent, "well?");
      status.setRollbackOnly();
      return recipient;
    });
  }

  @Test
  void a_question_that_was_saved_is_answered_though_another_databases_transaction_rolls_back() {
    var recipient = askWhileAnotherDatabaseRollsBack();

    assertThat(outcomes.of(recipient)).isInstanceOf(AskOutcome.Answered.class);
  }
}
