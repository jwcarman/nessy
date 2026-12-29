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
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.QUICK;
import static org.jwcarman.nessy.harness.Harnesses.call;
import static org.jwcarman.nessy.harness.Harnesses.callingThenAnswering;
import static org.jwcarman.nessy.harness.Harnesses.running;
import static org.jwcarman.nessy.harness.Harnesses.tool;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class ApprovalTest {

  private static final Block.ToolCall PAY = call("a", "pay");

  private final Turns turns = new Turns();
  private final AgentId agent = AgentId.random();
  private final AgentType type = Harnesses.freshType();
  private final AtomicInteger paid = new AtomicInteger();
  private final List<ApprovalRequest> inbox = new CopyOnWriteArrayList<>();
  private final ScriptedModel model = new ScriptedModel(callingThenAnswering(PAY));
  private TellHarnessFactory factory;

  @AfterEach
  void close() {
    factory.close();
  }

  private TellHarness<String> harness(Timing timing, Approver approver) {
    factory = Harnesses.factory(timing);
    var pay =
        tool(
            "pay",
            it -> {
              paid.incrementAndGet();
              return ToolResult.of(it, "paid");
            });
    return factory.create(
        type,
        String.class,
        config ->
            config
                .instructions("You pay bills.")
                .inference(model, OPTIONS)
                .tools(pay, approver)
                .whenTurnEnds(turns));
  }

  private TellHarness<String> harness(Approver approver) {
    return harness(QUICK, approver);
  }

  /** Puts the request where a person will see it. */
  private Approver askingAPerson() {
    return request -> {
      inbox.add(request);
      return Awaited.deferred();
    };
  }

  private ApprovalRequest theRequest() {
    await().atMost(LIMIT).until(() -> !inbox.isEmpty());
    return inbox.getFirst();
  }

  private ReplyOutcome answer(ApprovalRequest request, ApprovalResult result) {
    return factory.replies().approve(type, agent, request.idempotencyKey(), result);
  }

  private List<ToolResult> resultsOfTheTurn() {
    return turns.atLeast(1).getFirst().exchanges().getLast().results();
  }

  @Test
  void a_denied_call_never_runs_and_the_model_is_told_why() {
    var harness =
        harness(request -> Awaited.ready(ApprovalResult.deniedBy("Too expensive.", "dana")));

    harness.tell(agent, "pay it");

    assertThat(resultsOfTheTurn())
        .containsExactly(ToolResult.failed(PAY, "Not done: Too expensive."));
    assertThat(model.shown.getLast().activeTurn().exchanges().getLast().results())
        .containsExactly(ToolResult.failed(PAY, "Not done: Too expensive."));
    assertThat(paid).hasValue(0);
  }

  @Test
  void a_deferred_approval_waits_for_the_answer() {
    var harness = harness(askingAPerson());

    harness.tell(agent, "pay it");
    var request = theRequest();

    assertThat(request.agentType()).isEqualTo(type);
    assertThat(request.agentId()).isEqualTo(agent);
    assertThat(request.call()).isEqualTo(PAY);
    assertThat(running(harness).state(agent)).isInstanceOf(AgentState.Acting.class);
    assertThat(paid).hasValue(0);
    assertThat(answer(request, ApprovalResult.approvedBy("dana")))
        .isEqualTo(new ReplyOutcome.Applied());
    assertThat(resultsOfTheTurn()).containsExactly(ToolResult.of(PAY, "paid"));
    assertThat(paid).hasValue(1);
  }

  @Test
  void a_second_answer_is_ignored() {
    var harness = harness(askingAPerson());

    harness.tell(agent, "pay it");
    var request = theRequest();
    answer(request, ApprovalResult.approved());

    assertThat(answer(request, ApprovalResult.approved())).isEqualTo(new ReplyOutcome.Ignored());
    turns.atLeast(1);
    assertThat(answer(request, ApprovalResult.approved())).isEqualTo(new ReplyOutcome.Ignored());
    assertThat(paid).hasValue(1);
  }

  @Test
  void nobody_answering_is_a_denial() {
    var impatient =
        new Timing(QUICK.attempt(), Duration.ofSeconds(2), QUICK.retryPauses(), QUICK.pollEvery());
    var harness = harness(impatient, askingAPerson());

    harness.tell(agent, "pay it");
    var request = theRequest();

    assertThat(resultsOfTheTurn())
        .containsExactly(ToolResult.failed(PAY, "Not done: Nobody approved it."));
    assertThat(answer(request, ApprovalResult.approved())).isEqualTo(new ReplyOutcome.Ignored());
    assertThat(paid).hasValue(0);
  }

  @Test
  void an_approver_that_fails_is_asked_again() {
    var asked = new AtomicInteger();
    var harness =
        harness(request -> {
          if (asked.incrementAndGet() == 1) {
            throw new IllegalStateException("the policy server is down");
          }
          return Awaited.ready(ApprovalResult.approved());
        });

    harness.tell(agent, "pay it");

    assertThat(resultsOfTheTurn()).containsExactly(ToolResult.of(PAY, "paid"));
    assertThat(asked).hasValue(2);
  }

  @Test
  void an_unknown_tool_is_denied() {
    factory = Harnesses.factory();
    var harness =
        factory.create(
            type,
            String.class,
            config ->
                config
                    .instructions("You pay bills.")
                    .inference(model, OPTIONS)
                    .whenTurnEnds(turns));

    harness.tell(agent, "pay it");

    assertThat(resultsOfTheTurn())
        .containsExactly(ToolResult.failed(PAY, "Not done: There is no tool called pay."));
  }

  @Test
  void an_answer_in_a_transaction_that_rolls_back_was_never_given() {
    var harness = harness(askingAPerson());

    harness.tell(agent, "pay it");
    var request = theRequest();
    Harnesses.transactions()
        .executeWithoutResult(status -> {
          assertThat(answer(request, ApprovalResult.approved()))
              .isEqualTo(new ReplyOutcome.Applied());
          status.setRollbackOnly();
        });

    assertThat(running(harness).state(agent)).isInstanceOf(AgentState.Acting.class);
    assertThat(paid).hasValue(0);
    assertThat(answer(request, ApprovalResult.denied("No."))).isEqualTo(new ReplyOutcome.Applied());
    assertThat(turns.atLeast(1).getFirst().result())
        .contains(new Turn.Result.Answered(Samples.answer("done").content()));
    assertThat(paid).hasValue(0);
  }

  @Test
  void an_unknown_agent_type_is_refused() {
    harness(Approver.allow());
    var replies = factory.replies();
    var stranger = Harnesses.freshType();
    var result = ApprovalResult.approved();

    assertThatThrownBy(() -> replies.approve(stranger, agent, Samples.FIRST, result))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
