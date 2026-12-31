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

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Listeners added around the commit of the transaction that asks. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class ListeningAroundACommitTest {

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

  private static void afterCommit(Runnable action) {
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            action.run();
          }
        });
  }

  private void assertHeardTheAnswer() {
    await().atMost(LIMIT).until(() -> !heard.isEmpty());
    assertThat(heard).hasSize(1);
    assertThat(heard.getFirst()).isInstanceOf(AskOutcome.Answered.class);
  }

  @Test
  void a_listener_added_once_the_transaction_has_committed_hears_the_answer() {
    Harnesses.transactions()
        .executeWithoutResult(status -> {
          var pending = harness.ask(agent, "well?");
          afterCommit(() -> pending.whenAnswered(heard::add));
        });

    assertHeardTheAnswer();
  }

  @Test
  void a_listener_hears_the_answer_though_something_else_fails_after_the_commit() {
    var transactions = Harnesses.transactions();
    try {
      transactions.executeWithoutResult(status -> {
        afterCommit(() -> {
          throw new IllegalStateException("somebody else's");
        });
        harness.ask(agent, "well?").whenAnswered(heard::add);
      });
    } catch (IllegalStateException e) {
      assertThat(e).hasMessage("somebody else's");
    }

    assertHeardTheAnswer();
  }

  @Test
  void a_listener_added_on_another_thread_before_the_commit_hears_the_answer() {
    Harnesses.transactions()
        .executeWithoutResult(status -> {
          var pending = harness.ask(agent, "well?");
          Thread.startVirtualThread(() -> pending.whenAnswered(heard::add));
          // Long enough to be told something, if it does not wait for the commit.
          await().pollDelay(Duration.ofSeconds(1)).atMost(LIMIT).until(() -> true);
        });

    assertHeardTheAnswer();
  }

  @Test
  void a_listener_added_in_an_inner_transaction_hears_the_answer() {
    var inner = new TransactionTemplate(Harnesses.transactions().getTransactionManager());
    inner.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
    Harnesses.transactions()
        .executeWithoutResult(status -> {
          var pending = harness.ask(agent, "well?");
          inner.executeWithoutResult(_ -> pending.whenAnswered(heard::add));
          await().pollDelay(Duration.ofSeconds(1)).atMost(LIMIT).until(() -> true);
        });

    assertHeardTheAnswer();
  }
}
