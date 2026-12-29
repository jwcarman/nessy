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
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.TurnOutcome;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.nessy.backend.effect.AgentEffect;
import org.jwcarman.nessy.backend.effect.FailedAttempt;
import org.jwcarman.nessy.backend.event.ActionRequest;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.inference.Failure;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AgentStateRetryTest {

  private static final PayloadRef INPUT = PayloadRef.of("payload-1");
  private static final TurnId TURN = new TurnId(1);
  private static final Usage USAGE = Usage.of("a-model", 10, 2);
  private static final Failure FAILURE = new Failure.Transient("rate limited");
  private static final FailedAttempt ATTEMPT = new FailedAttempt(FAILURE, USAGE, Optional.empty());

  private static AgentState after(AgentState state, AgentCommand command) {
    return state.applyAll(state.execute(command).events());
  }

  private static AgentState inferring() {
    return after(
        AgentState.idle(Seq.NONE),
        new AgentCommand.StartTurn(INPUT, "Question", Instant.EPOCH, Instant.EPOCH));
  }

  private static AgentState awaiting() {
    return after(
        inferring(),
        new AgentCommand.CompleteInference(
            TURN,
            new AgentCommand.InferenceOutcome.RequestedActions(
                INPUT,
                List.of(
                    new ActionRequest.ToolCall(
                        new CallId("call-1"),
                        new ToolName("refund"),
                        "tool",
                        IdempotencyKey.of(
                            UUID.fromString("01999999-0000-7000-8000-000000000001")))),
                Usage.unreported(),
                Optional.empty())));
  }

  private static AgentCommand retry(TurnId turn, boolean answerOnly) {
    return new AgentCommand.RetryInference(turn, ATTEMPT, answerOnly);
  }

  @Nested
  class Retrying_the_open_turn {

    @Test
    void writes_down_the_attempt_with_what_it_cost() {
      Decision decision = inferring().execute(retry(TURN, false));

      assertThat(decision.events())
          .containsExactly(
              new AgentEvent.InferenceAttempted(Seq.of(2), TURN, FAILURE, USAGE, Optional.empty()));
    }

    @Test
    void asks_the_model_again() {
      Decision decision = inferring().execute(retry(TURN, false));

      assertThat(decision.effects()).containsExactly(new AgentEffect.Infer(TURN));
    }

    @Test
    void keeps_asking_only_for_an_answer() {
      Decision decision = inferring().execute(retry(TURN, true));

      assertThat(decision.effects()).containsExactly(new AgentEffect.Infer(TURN, true));
    }

    @Test
    void counts_the_attempt_in_the_turns_tally_and_trajectory() {
      AgentState state = after(inferring(), retry(TURN, false));

      assertThat(state)
          .isInstanceOfSatisfying(
              AgentState.Inferring.class,
              inferring -> {
                assertThat(inferring.stats().modelCalls()).isEqualTo(1);
                assertThat(inferring.stats().failedAttempts()).isEqualTo(1);
                assertThat(inferring.stats().wasted()).isEqualTo(USAGE.totalTokens());
                assertThat(inferring.trajectory().retries()).isEqualTo(1);
              });
    }

    @Test
    void leaves_the_turn_open_for_its_answer() {
      AgentState state = after(inferring(), retry(TURN, false));

      Decision decision =
          state.execute(
              new AgentCommand.CompleteInference(
                  TURN,
                  new AgentCommand.InferenceOutcome.Answered(
                      INPUT, false, USAGE, Optional.empty())));

      assertThat(decision.events())
          .singleElement()
          .satisfies(
              event -> assertThat(TurnTrajectory.endingOf(event)).contains(TurnOutcome.ANSWERED));
    }
  }

  @Nested
  class Ignoring_a_retry {

    @Test
    void for_another_turn() {
      assertThat(inferring().execute(retry(new TurnId(9), false)))
          .isInstanceOf(Decision.Ignore.class);
    }

    @Test
    void when_idle() {
      assertThat(AgentState.idle(Seq.NONE).execute(retry(TURN, false)))
          .isInstanceOf(Decision.Ignore.class);
    }

    @Test
    void while_calls_are_outstanding() {
      assertThat(awaiting().execute(retry(TURN, false))).isInstanceOf(Decision.Ignore.class);
    }

    @Test
    void once_terminated() {
      AgentState terminated = after(AgentState.idle(Seq.NONE), new AgentCommand.Terminate());

      assertThat(terminated.execute(retry(TURN, false))).isInstanceOf(Decision.Ignore.class);
    }
  }
}
