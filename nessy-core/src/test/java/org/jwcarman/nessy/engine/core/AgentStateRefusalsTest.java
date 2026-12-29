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
package org.jwcarman.nessy.engine.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.TurnStats;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.nessy.backend.effect.FailedAttempt;
import org.jwcarman.nessy.backend.event.ActionRequest;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.agent.OutstandingAction;
import org.jwcarman.nessy.inference.Failure;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AgentStateRefusalsTest {

  private static final PayloadRef PAYLOAD = PayloadRef.of("payload-1");
  private static final CallId CALL = new CallId("call-1");
  private static final ToolName TOOL = new ToolName("refund");
  private static final IdempotencyKey KEY =
      IdempotencyKey.of(UUID.fromString("01999999-0000-7000-8000-000000000001"));
  private static final Failure FAILURE = new Failure.Transient("rate limited");

  private final List<AgentEvent> story = new ArrayList<>();
  private AgentState state = AgentState.idle(Seq.NONE);

  private static ObjectNode none() {
    return JsonNodeFactory.instance.objectNode();
  }

  private void execute(AgentCommand command) {
    List<AgentEvent> events = state.execute(command).events();
    story.addAll(events);
    state = state.applyAll(events);
  }

  private TurnId startTurn() {
    TurnId turn = state.seq().next().opensTurn();
    execute(new AgentCommand.StartTurn(PAYLOAD, "Question", Instant.EPOCH, Instant.EPOCH));
    return turn;
  }

  private void complete(TurnId turn, AgentCommand.InferenceOutcome outcome) {
    execute(new AgentCommand.CompleteInference(turn, outcome));
  }

  private void refusedTurn() {
    complete(
        startTurn(),
        new AgentCommand.InferenceOutcome.Refused("policy", Usage.unreported(), Optional.empty()));
  }

  private static AgentCommand.InferenceOutcome answered(boolean truncated) {
    return new AgentCommand.InferenceOutcome.Answered(
        PAYLOAD, truncated, Usage.unreported(), Optional.empty());
  }

  private static AgentCommand.InferenceOutcome failed() {
    return new AgentCommand.InferenceOutcome.Failed(FAILURE, Usage.unreported(), Optional.empty());
  }

  private static AgentCommand.InferenceOutcome asking() {
    return new AgentCommand.InferenceOutcome.RequestedActions(
        PAYLOAD,
        List.of(new ActionRequest.ToolCall(CALL, TOOL, "tool", KEY)),
        Usage.unreported(),
        Optional.empty());
  }

  @Nested
  class Counting {

    @Test
    void starts_at_none() {
      assertThat(state.refusals()).isZero();
    }

    @Test
    void a_refusal_adds_one() {
      refusedTurn();

      assertThat(state.refusals()).isEqualTo(1);
    }

    @Test
    void refusals_in_a_row_add_up() {
      refusedTurn();
      refusedTurn();
      refusedTurn();

      assertThat(state.refusals()).isEqualTo(3);
    }

    @Test
    void a_new_turn_carries_the_count() {
      refusedTurn();
      startTurn();

      assertThat(state.refusals()).isEqualTo(1);
    }

    @Test
    void an_answer_sets_it_to_zero() {
      refusedTurn();
      complete(startTurn(), answered(false));

      assertThat(state.refusals()).isZero();
    }

    @Test
    void a_cut_off_answer_sets_it_to_zero() {
      refusedTurn();
      complete(startTurn(), answered(true));

      assertThat(state.refusals()).isZero();
    }

    @Test
    void tool_calls_set_it_to_zero() {
      refusedTurn();
      complete(startTurn(), asking());

      assertThat(state.refusals()).isZero();
    }

    @Test
    void a_failed_call_leaves_it_alone() {
      refusedTurn();
      complete(startTurn(), failed());

      assertThat(state.refusals()).isEqualTo(1);
    }

    @Test
    void a_retried_call_leaves_it_alone() {
      refusedTurn();
      TurnId turn = startTurn();
      execute(
          new AgentCommand.RetryInference(
              turn, new FailedAttempt(FAILURE, Usage.unreported(), Optional.empty()), false));

      assertThat(state.refusals()).isEqualTo(1);
    }

    @Test
    void a_stopped_turn_leaves_it_alone() {
      refusedTurn();
      TurnId turn = startTurn();

      AgentState stopped =
          state.apply(new AgentEvent.TurnStopped(state.seq().next(), turn, "too long"));

      assertThat(stopped.refusals()).isEqualTo(1);
    }

    @Test
    void a_terminated_agent_answers_none() {
      refusedTurn();
      execute(new AgentCommand.Terminate());

      assertThat(state.refusals()).isZero();
    }

    @Test
    void replaying_the_events_gives_the_same_count() {
      complete(startTurn(), answered(false));
      refusedTurn();
      complete(startTurn(), failed());
      refusedTurn();

      AgentState replayed = AgentState.idle(Seq.NONE).applyAll(story);

      assertThat(replayed.refusals()).isEqualTo(2);
      assertThat(replayed).isEqualTo(state);
    }
  }

  @Nested
  class While_calls_are_outstanding {

    private final TurnId turn = new TurnId(1);

    private AgentState awaiting() {
      return new AgentState.AwaitingActions(
          Seq.of(2),
          turn,
          Seq.of(2),
          Map.of(CALL, OutstandingAction.awaitingApproval(CALL, TOOL, KEY, Seq.of(2))),
          TurnStats.opened(Instant.EPOCH),
          TurnTrajectory.State.opened(Instant.EPOCH, "Question"),
          2);
    }

    @Test
    void a_deferred_approval_keeps_the_count() {
      AgentState after =
          awaiting()
              .apply(
                  new AgentEvent.ApprovalDeferred(
                      Seq.of(3), turn, CALL, Instant.EPOCH, none(), KEY));

      assertThat(after.refusals()).isEqualTo(2);
    }

    @Test
    void an_approval_and_a_deferred_tool_keep_the_count() {
      AgentState after =
          awaiting()
              .apply(
                  new AgentEvent.ToolApproved(Seq.of(3), turn, CALL, Optional.empty(), none(), KEY))
              .apply(new AgentEvent.ToolDeferred(Seq.of(4), turn, CALL, Instant.EPOCH, KEY));

      assertThat(after.refusals()).isEqualTo(2);
    }

    @Test
    void the_last_call_settling_keeps_the_count() {
      AgentState after =
          awaiting()
              .apply(
                  new AgentEvent.ToolDenied(
                      Seq.of(3), turn, CALL, "no", Optional.empty(), none(), KEY));

      assertThat(after).isInstanceOf(AgentState.Inferring.class);
      assertThat(after.refusals()).isEqualTo(2);
    }

    @Test
    void one_of_several_calls_settling_keeps_the_count() {
      CallId other = new CallId("call-2");
      AgentState two =
          new AgentState.AwaitingActions(
              Seq.of(2),
              turn,
              Seq.of(2),
              Map.of(
                  CALL,
                  OutstandingAction.awaitingApproval(CALL, TOOL, KEY, Seq.of(2)),
                  other,
                  OutstandingAction.awaitingApproval(other, TOOL, KEY, Seq.of(2))),
              TurnStats.opened(Instant.EPOCH),
              TurnTrajectory.State.opened(Instant.EPOCH, "Question"),
              2);

      AgentState after =
          two.apply(
              new AgentEvent.ToolDenied(
                  Seq.of(3), turn, CALL, "no", Optional.empty(), none(), KEY));

      assertThat(after.refusals()).isEqualTo(2);
    }
  }
}
