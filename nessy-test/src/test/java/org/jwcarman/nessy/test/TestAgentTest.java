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
package org.jwcarman.nessy.test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.mimeo.Mimeo;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentStatus.Activity;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.nessy.harness.HarnessFactory;
import org.jwcarman.nessy.harness.TellHarness;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.Schema;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.tool.Tool;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class TestAgentTest {

  record Check(String order) {}

  record Verdict(boolean fraud) {}

  private static final InferenceOptions OPTIONS = InferenceOptions.of("script");
  private static final Duration SHORT = Duration.ofMillis(200);
  private static final String ARGUMENTS = "{\"invoice\":\"INV-SECRET\"}";
  private static final Approver PERSON = _ -> Awaited.deferred();

  private static final class Database {
    static final HikariDataSource SOURCE = connect();

    private static HikariDataSource connect() {
      var database = Mimeo.newDatabase();
      var source = new HikariDataSource();
      source.setJdbcUrl(database.url());
      source.setUsername(database.username());
      source.setPassword(database.password());
      return source;
    }
  }

  private final AgentType type = fresh();
  private final AgentId id = AgentId.random();
  private final List<String> paid = new CopyOnWriteArrayList<>();
  private final CountDownLatch gate = new CountDownLatch(1);

  private HarnessFactory factory;
  private TestAgent agent;

  @BeforeEach
  void start() {
    factory = HarnessFactory.of(Database.SOURCE, new DataSourceTransactionManager(Database.SOURCE));
    factory.start();
    agent = TestAgent.of(factory, type, id);
  }

  @AfterEach
  void close() {
    gate.countDown();
    factory.close();
  }

  private static AgentType fresh() {
    return new AgentType("agent-" + UUID.randomUUID());
  }

  private static Tool tool(String name, Function<Block.ToolCall, ToolResult> work) {
    var descriptor = new ToolDescriptor(name, "Does " + name, new Schema("{\"type\":\"object\"}"));
    return new Tool() {
      @Override
      public ToolDescriptor descriptor() {
        return descriptor;
      }

      @Override
      public ToolResult call(Block.ToolCall call) {
        return work.apply(call);
      }
    };
  }

  private Tool pay() {
    return tool(
        "pay",
        call -> {
          paid.add(call.arguments());
          return ToolResult.of(call, "paid");
        });
  }

  /** An agent that may pay, if whoever approves says so. */
  private TellHarness<String> harness(InferenceProvider model, Approver approver) {
    return factory
        .harness(type.value())
        .input(String.class)
        .instructions("You pay bills.")
        .inference(model, OPTIONS)
        .tool(pay(), approver)
        .build();
  }

  private TellHarness<String> harness(InferenceProvider model) {
    return harness(model, PERSON);
  }

  private static ScriptedModel payingThenAnswering() {
    return ScriptedModel.calls("pay", ARGUMENTS).thenAnswers("Paid.");
  }

  private static String text(Turn turn) {
    return ((Turn.Result.Answered) turn.result().orElseThrow()).text();
  }

  /** Everything saved about what the agent did, as it is stored. */
  private String history() {
    return String.join(
        "\n",
        JdbcClient.create(Database.SOURCE)
            .sql("SELECT body FROM pawl_event WHERE instance_id = ? ORDER BY seq")
            .param(id.value().toString())
            .query((row, _) -> new String(row.getBytes("body"), StandardCharsets.UTF_8))
            .list());
  }

  @Nested
  class Approvals {

    @Test
    void are_waited_for() {
      harness(payingThenAnswering()).tell(id, "pay it");

      var request = agent.awaitApproval();

      assertThat(request.agentType()).isEqualTo(type);
      assertThat(request.agentId()).isEqualTo(id);
      assertThat(request.toolName()).isEqualTo(ToolName.of("pay"));
      assertThat(paid).isEmpty();
    }

    @Test
    void are_returned_oldest_first() {
      var model =
          ScriptedModel.calls(
                  new Block.ToolCall("a", "pay", "{}"), new Block.ToolCall("b", "pay", "{}"))
              .thenAnswers("Paid.");
      harness(model).tell(id, "pay both");
      await().until(() -> factory.work().status(type, id).waitingApprovals().size() == 2);

      var request = agent.awaitApproval();

      assertThat(request).isEqualTo(factory.work().status(type, id).waitingApprovals().getFirst());
    }

    @Test
    void can_be_approved_which_lets_the_call_run() {
      harness(payingThenAnswering()).tell(id, "pay it");

      agent.approve(agent.awaitApproval());

      assertThat(agent.awaitAnswer()).isEqualTo("Paid.");
      assertThat(paid).containsExactly(ARGUMENTS);
    }

    @Test
    void name_nobody_as_the_one_who_answered() {
      harness(payingThenAnswering()).tell(id, "pay it");

      agent.approve(agent.awaitApproval());
      agent.awaitAnswer();

      assertThat(history()).contains("\"decidedBy\":null");
    }

    @Test
    void can_be_denied_and_the_script_goes_on_to_its_next_step() {
      var model = payingThenAnswering();
      harness(model).tell(id, "pay it");

      agent.deny(agent.awaitApproval(), "Too expensive.");

      assertThat(agent.awaitAnswer()).isEqualTo("Paid.");
      assertThat(paid).isEmpty();
      assertThat(model.shown().getLast().activeTurn().exchanges().getLast().results().getFirst())
          .extracting(ToolResult::text)
          .isEqualTo("Not done: Too expensive.");
    }

    @Test
    void cannot_be_approved_once_they_no_longer_wait() {
      harness(payingThenAnswering()).tell(id, "pay it");
      var request = agent.awaitApproval();
      agent.approve(request);

      assertThatThrownBy(() -> agent.approve(request))
          .isInstanceOf(AssertionError.class)
          .hasMessageContaining("pay")
          .hasMessageNotContaining("INV-SECRET");
    }

    @Test
    void cannot_be_denied_once_they_no_longer_wait() {
      harness(payingThenAnswering()).tell(id, "pay it");
      var request = agent.awaitApproval();
      agent.deny(request, "No.");

      assertThatThrownBy(() -> agent.deny(request, "No."))
          .isInstanceOf(AssertionError.class)
          .hasMessageContaining("pay");
    }

    @Test
    void of_a_subagent_are_found_and_answered_where_they_belong() {
      var childType = fresh();
      var fraud =
          factory
              .harness(childType.value())
              .input(Check.class)
              .instructions("You check for fraud.")
              .inference(ScriptedModel.calls("pay", "{}").thenAnswers("{\"fraud\":false}"), OPTIONS)
              .tool(pay(), PERSON)
              .answer(Verdict.class)
              .subagent("check_fraud", "Checks an order for fraud.")
              .build();
      factory
          .harness(type.value())
          .input(String.class)
          .instructions("You handle returns.")
          .inference(
              ScriptedModel.calls("check_fraud", "{\"order\":\"A1\"}").thenAnswers("Fine."),
              OPTIONS)
          .tool(fraud, Approver.allow())
          .build()
          .tell(id, "A1");

      var request = agent.awaitApproval();
      assertThat(request.agentType()).isEqualTo(childType);
      agent.approve(request);

      assertThat(agent.awaitAnswer()).isEqualTo("Fine.");
      assertThat(paid).containsExactly("{}");
    }
  }

  @Nested
  class Turns {

    @Test
    void are_not_over_while_an_input_still_waits() {
      harness(ScriptedModel.answers("Noted.")).tell(id, "one");
      agent.awaitTurn();
      // Waiting and not yet taken, as between two turns.
      JdbcClient.create(Database.SOURCE)
          .sql(
              "INSERT INTO nessy_backlog (id, agent_type, agent_id, place, input, arrived_at)"
                  + " VALUES (?, ?, ?, 1, ?, CURRENT_TIMESTAMP)")
          .params(UUID.randomUUID(), type.value(), id.value(), new byte[] {0})
          .update();
      var hurried = agent.within(SHORT);

      assertThatThrownBy(hurried::awaitTurn)
          .isInstanceOf(AssertionError.class)
          .hasMessageContaining("inputs waiting: 1");
    }

    @Test
    void are_waited_for_and_the_last_one_returned() {
      harness(ScriptedModel.answers("Noted.")).tell(id, "a note");

      var turn = agent.awaitTurn();

      assertThat(turn.input()).containsExactly(new Block.Text("a note"));
      assertThat(text(turn)).isEqualTo("Noted.");
    }

    @Test
    void give_the_second_answer_after_a_second_input() {
      var model =
          ScriptedModel.of(context ->
              context.history().isEmpty()
                  ? ScriptedModel.answers("First.")
                  : ScriptedModel.answers("Second."));
      var harness = harness(model);

      harness.tell(id, "one");
      assertThat(agent.awaitAnswer()).isEqualTo("First.");
      harness.tell(id, "two");

      assertThat(agent.awaitAnswer()).isEqualTo("Second.");
    }

    @Test
    void wait_for_the_inputs_that_are_still_waiting() {
      var model = ScriptedModel.calls("hold", "{}").thenAnswers("Done.");
      var hold =
          tool(
              "hold",
              call -> {
                pass(gate);
                return ToolResult.of(call, "held");
              });
      var harness =
          factory
              .harness(type.value())
              .input(String.class)
              .instructions("You hold.")
              .inference(model, OPTIONS)
              .tool(hold, Approver.allow())
              .build();
      harness.tell(id, "one");
      harness.tell(id, "two");
      gate.countDown();

      assertThat(agent.awaitTurn().input()).containsExactly(new Block.Text("two"));
    }

    @Test
    void each_get_their_own_steps_from_one_model() {
      var model = payingThenAnswering();
      var harness = harness(model, Approver.allow());
      var otherId = AgentId.random();
      var second = TestAgent.of(factory, type, otherId);

      harness.tell(id, "one");
      harness.tell(otherId, "other");
      assertThat(agent.awaitAnswer()).isEqualTo("Paid.");
      assertThat(second.awaitAnswer()).isEqualTo("Paid.");
      harness.tell(id, "two");
      assertThat(agent.awaitAnswer()).isEqualTo("Paid.");

      assertThat(paid).hasSize(3);
    }

    @Test
    void that_were_refused_are_returned_but_have_no_answer() {
      harness(ScriptedModel.refuses("policy")).tell(id, "pay it");

      assertThat(agent.awaitTurn().result()).contains(new Turn.Result.Refused());
      assertThatThrownBy(agent::awaitAnswer)
          .isInstanceOf(AssertionError.class)
          .hasMessageContaining("refused");
    }

    @Test
    void are_answered_when_the_model_throws_once_and_then_works() {
      var thrown = new AtomicBoolean();
      var model =
          ScriptedModel.of(_ -> {
            if (thrown.compareAndSet(false, true)) {
              throw new IllegalStateException("down");
            }
            return ScriptedModel.answers("Noted.");
          });
      harness(model).tell(id, "a note");

      assertThat(agent.awaitAnswer()).isEqualTo("Noted.");
      assertThat(model.shown()).hasSize(2);
    }

    @Test
    void that_failed_are_returned_but_have_no_answer() {
      harness(ScriptedModel.fails("down")).tell(id, "pay it");

      assertThat(agent.awaitTurn().result()).contains(new Turn.Result.Failed());
      assertThatThrownBy(agent::awaitAnswer)
          .isInstanceOf(AssertionError.class)
          .hasMessageContaining("failed");
    }

    @Test
    void of_an_agent_never_told_anything_cannot_be_waited_for() {
      harness(ScriptedModel.answers("Noted."));
      var hurried = agent.within(SHORT);

      assertThatThrownBy(hurried::awaitTurn)
          .isInstanceOf(AssertionError.class)
          .hasMessageContaining("IDLE")
          .hasMessageContaining("no turn");
    }
  }

  @Nested
  class Out_of_time {

    @Test
    void says_the_agent_is_idle_when_no_approval_comes() {
      harness(ScriptedModel.answers("Noted."));
      var hurried = agent.within(SHORT);

      assertThatThrownBy(hurried::awaitApproval)
          .isInstanceOf(AssertionError.class)
          .hasMessageContaining("PT0.2S")
          .hasMessageContaining(Activity.IDLE.name())
          .hasMessageContaining("inputs waiting: 0")
          .hasMessageContaining("tools waiting for approval: none");
    }

    @Test
    void names_the_tools_that_wait_and_quotes_no_input_or_argument() {
      harness(payingThenAnswering()).tell(id, "a secret input");
      agent.awaitApproval();
      var hurried = agent.within(SHORT);

      assertThatThrownBy(hurried::awaitAnswer)
          .isInstanceOf(AssertionError.class)
          .hasMessageContaining(Activity.WAITING.name())
          .hasMessageContaining("tools waiting for approval: pay")
          .hasMessageNotContaining("secret input")
          .hasMessageNotContaining("INV-SECRET");
    }

    @Test
    void says_how_many_inputs_wait() {
      var harness = harness(payingThenAnswering());
      harness.tell(id, "one");
      agent.awaitApproval();
      harness.tell(id, "two");
      var hurried = agent.within(SHORT);

      assertThatThrownBy(hurried::awaitTurn)
          .isInstanceOf(AssertionError.class)
          .hasMessageContaining("inputs waiting: 1");
    }
  }

  private static void pass(CountDownLatch gate) {
    try {
      gate.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
