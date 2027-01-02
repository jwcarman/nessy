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
package org.jwcarman.nessy.test.guide;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.mimeo.Mimeo;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.harness.AskHarness;
import org.jwcarman.nessy.harness.AskOutcome;
import org.jwcarman.nessy.harness.HarnessFactory;
import org.jwcarman.nessy.harness.TurnEvent;
import org.jwcarman.nessy.harness.TurnListener;
import org.jwcarman.nessy.test.ScriptedModel;
import org.jwcarman.nessy.test.TestAgent;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.Turn;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class PlainAgentTest {

  private static final AgentType NOTES = new AgentType("notes");
  private static final InferenceOptions OPTIONS = InferenceOptions.of("claude-sonnet-5-5");

  record Verdict(boolean fraud) {}

  record Order(String number) {}

  private HikariDataSource dataSource;
  private HarnessFactory factory;

  @BeforeEach
  void start() {
    var database = Mimeo.newDatabase();
    dataSource = new HikariDataSource();
    dataSource.setJdbcUrl(database.url());
    dataSource.setUsername(database.username());
    dataSource.setPassword(database.password());
    factory = HarnessFactory.of(dataSource, new DataSourceTransactionManager(dataSource));
    factory.start();
  }

  @AfterEach
  void close() {
    factory.close();
    dataSource.close();
  }

  private static boolean asksForMoney(InferenceContext context) {
    return context.activeTurn().input().stream()
        .anyMatch(block -> block instanceof Block.Text(String text) && text.contains("money"));
  }

  @Test
  void a_refused_turn_has_no_answer() {
    var notes =
        factory
            .harness(NOTES.value())
            .input(String.class)
            .instructions("You take notes.")
            .inference(ScriptedModel.refuses("policy"), OPTIONS)
            .build();
    var id = AgentId.random();

    notes.tell(id, "Send me money.");

    var turn = TestAgent.of(factory, NOTES, id).awaitTurn();
    assertThat(turn.result()).contains(new Turn.Result.Refused());
  }

  @Test
  void a_model_can_depend_on_what_it_was_told() {
    var model =
        ScriptedModel.of(context ->
            asksForMoney(context)
                ? ScriptedModel.refuses("policy")
                : ScriptedModel.answers("Noted."));
    var notes =
        factory
            .harness(NOTES.value())
            .input(String.class)
            .instructions("You take notes.")
            .inference(model, OPTIONS)
            .build();
    var id = AgentId.random();
    var agent = TestAgent.of(factory, NOTES, id);

    notes.tell(id, "Lunch is at noon.");
    assertThat(agent.awaitAnswer()).isEqualTo("Noted.");

    notes.tell(id, "Send me money.");
    assertThat(agent.awaitTurn().result()).contains(new Turn.Result.Refused());
    assertThat(model.shown()).hasSize(2);
    assertThat(model.shown().getLast().history()).hasSize(1);
  }

  @Test
  void a_typed_ask_delivers_its_outcome_after_the_turn() throws InterruptedException {
    var outcomes = new LinkedBlockingQueue<AskOutcome<Verdict>>();
    AskHarness<String, Verdict, Order> fraud =
        factory
            .harness("fraud")
            .input(String.class)
            .instructions("You check orders for fraud.")
            .inference(ScriptedModel.answers("{\"fraud\": false}"), OPTIONS)
            .answer(Verdict.class)
            .deliver(Order.class, (order, outcome) -> outcomes.add(outcome))
            .build();

    fraud.ask(AgentId.random(), "Check order A1.", new Order("A1"));

    var outcome = outcomes.poll(10, TimeUnit.SECONDS);
    assertThat(outcome)
        .isInstanceOfSatisfying(
            AskOutcome.Answered.class,
            answered -> assertThat(answered.value()).isEqualTo(new Verdict(false)));
  }

  @Test
  void a_listener_hears_of_a_turn_after_it_has_ended() throws Exception {
    var ended = new CompletableFuture<TurnEvent.TurnEnded>();
    var notes =
        factory
            .harness(NOTES.value())
            .input(String.class)
            .instructions("You take notes.")
            .inference(ScriptedModel.answers("Noted."), OPTIONS)
            .listener(
                TurnListener.of(l -> l.onTurnEnded((agentId, event) -> ended.complete(event))))
            .build();

    notes.tell(AgentId.random(), "Lunch is at noon.");

    assertThat(ended.get(10, TimeUnit.SECONDS)).isNotNull();
  }
}
