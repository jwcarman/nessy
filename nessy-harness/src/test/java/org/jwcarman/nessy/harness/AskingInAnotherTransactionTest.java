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
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Questions asked in a transaction that is not simply the one they are saved in. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AskingInAnotherTransactionTest {

  private final AgentId agent = AgentId.random();
  private final List<AskOutcome<String>> heard = new CopyOnWriteArrayList<>();
  private final Harnesses.Server server = Harnesses.server();
  private final AskHarness<String, String> harness =
      server.factory.createAsk(
          Harnesses.freshType(),
          String.class,
          String.class,
          config ->
              config
                  .instructions("You answer.")
                  .inference(new ScriptedModel(_ -> Samples.answer("fine")), OPTIONS));

  @AfterEach
  void close() {
    server.close();
  }

  /** Rolls back a transaction of another database's manager, which the question never joined. */
  private PendingAnswer<String> askWhileAnotherDatabaseRollsBack() {
    var elsewhere =
        new TransactionTemplate(new DataSourceTransactionManager(Harnesses.anotherDataSource()));
    return elsewhere.execute(status -> {
      var pending = harness.ask(agent, "well?");
      pending.whenAnswered(heard::add);
      status.setRollbackOnly();
      return pending;
    });
  }

  @Test
  void a_question_that_was_saved_is_answered_though_another_databases_transaction_rolls_back()
      throws InterruptedException {
    var pending = askWhileAnotherDatabaseRollsBack();

    assertThat(harness.answer(pending.id()).await(LIMIT))
        .get()
        .isInstanceOf(AskOutcome.Answered.class);
    assertThat(pending.await(LIMIT)).get().isInstanceOf(AskOutcome.Answered.class);
  }

  @Test
  void its_listener_hears_the_answer_too() {
    askWhileAnotherDatabaseRollsBack();

    await().atMost(LIMIT).until(() -> !heard.isEmpty());
    assertThat(heard.getFirst()).isInstanceOf(AskOutcome.Answered.class);
  }
}
