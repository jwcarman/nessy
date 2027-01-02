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
import static org.jwcarman.nessy.harness.Stories.ANSWER;
import static org.jwcarman.nessy.harness.Stories.INPUT;
import static org.jwcarman.nessy.harness.Stories.NOW;
import static org.jwcarman.nessy.harness.Stories.USAGE;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.jwcarman.nessy.api.CallFailure;
import org.jwcarman.nessy.api.Fingerprint;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.Trajectory;
import org.jwcarman.nessy.api.TurnDecision;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.TurnOutcome;
import org.jwcarman.nessy.api.TurnPolicy;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.nessy.backend.effect.FailedAttempt;
import org.jwcarman.nessy.backend.event.ActionRequest;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.core.AgentCommand;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.nessy.inference.Failure;
import org.jwcarman.pawl.Recorded;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class EndedTurnTest {

  private static final ToolName UPDATE_PLAN = ToolName.of("update_plan");
  private static final ToolName DAYS_UNTIL = ToolName.of("days_until");
  private static final ToolName SEND_EMAIL = ToolName.of("send_email");

  private enum Ends {
    SUCCEEDS,
    FAILS,
    IS_DENIED
  }

  private record Asked(ToolName tool, Ends ends) {}

  /** An agent's history, made by the harness's own rules. Events are a second apart. */
  private static final class History {
    final PawlCore core;
    final List<Recorded<AgentEvent>> events = new ArrayList<>();
    AgentState state = AgentState.idle(Seq.NONE);
    private int calls;

    History() {
      this(TurnPolicy.unbounded());
    }

    History(TurnPolicy policy) {
      core = new PawlCore(policy, List.of(Duration.ofSeconds(1)), false);
    }

    void tell(AgentCommand command) {
      for (AgentEvent event : core.decide(state, command, NOW).events()) {
        state = state.apply(event);
        events.add(new Recorded<>(events.size() + 1, at(events.size()), event));
      }
    }

    static Instant at(int event) {
      return NOW.plusSeconds(10L + event);
    }

    TurnId start() {
      tell(new AgentCommand.StartTurn(INPUT, "note", NOW, NOW.plusSeconds(1)));
      return ((AgentState.Inferring) state).turn();
    }

    void round(Asked... asked) {
      var turn = ((AgentState.Inferring) state).turn();
      List<ActionRequest> actions = new ArrayList<>();
      for (Asked one : asked) {
        calls++;
        actions.add(
            new ActionRequest.ToolCall(
                CallId.of("c" + calls),
                one.tool(),
                "do it",
                IdempotencyKey.of(new UUID(0, calls))));
      }
      int first = calls - asked.length + 1;
      tell(
          new AgentCommand.CompleteInference(
              turn,
              new AgentCommand.InferenceOutcome.RequestedActions(
                  PayloadRef.of("request"), actions, USAGE, Optional.empty())));
      var request = ((AgentState.AwaitingActions) state).requestSeq();
      for (int i = 0; i < asked.length; i++) {
        settle(turn, request, CallId.of("c" + (first + i)), asked[i].ends());
      }
    }

    private void settle(TurnId turn, Seq request, CallId call, Ends ends) {
      if (ends == Ends.IS_DENIED) {
        tell(
            new AgentCommand.CompleteApproval(
                turn,
                request,
                call,
                new AgentCommand.ApprovalOutcome.Denied(
                    "no", Optional.empty(), Stories.evidence())));
        return;
      }
      tell(
          new AgentCommand.CompleteApproval(
              turn,
              request,
              call,
              new AgentCommand.ApprovalOutcome.Approved(Optional.empty(), Stories.evidence())));
      tell(
          new AgentCommand.CompleteToolCall(
              turn,
              request,
              call,
              ends == Ends.SUCCEEDS
                  ? new AgentCommand.ToolOutcome.Succeeded(PayloadRef.of("result"), "done")
                  : new AgentCommand.ToolOutcome.Failed(
                      CallFailure.FAILED, "broke", Stories.evidence())));
    }

    void heard(AgentCommand.InferenceOutcome outcome) {
      tell(new AgentCommand.CompleteInference(((AgentState.Inferring) state).turn(), outcome));
    }

    void answered() {
      heard(new AgentCommand.InferenceOutcome.Answered(ANSWER, false, USAGE, Optional.empty()));
    }

    void failed() {
      heard(
          new AgentCommand.InferenceOutcome.Failed(
              new Failure.Permanent("no"), USAGE, Optional.empty()));
    }

    EndedTurn ended(TurnId turn) {
      return EndedTurn.of(events, turn);
    }
  }

  private static Asked succeeds(ToolName tool) {
    return new Asked(tool, Ends.SUCCEEDS);
  }

  private static Trajectory.Round round(Trajectory.Call... calls) {
    return new Trajectory.Round(List.of(calls));
  }

  private static Trajectory.Call call(ToolName tool, Trajectory.CallOutcome outcome) {
    return new Trajectory.Call(tool, outcome);
  }

  private static Trajectory.Call ok(ToolName tool) {
    return call(tool, Trajectory.CallOutcome.SUCCESS);
  }

  private static Fingerprint version1(String hash) {
    return new Fingerprint((short) 1, hash);
  }

  @Test
  void a_path_has_the_hash_main_gives_it() {
    var history = new History();
    var turn = history.start();
    history.round(succeeds(UPDATE_PLAN), succeeds(DAYS_UNTIL));
    history.round(succeeds(UPDATE_PLAN));
    history.round(succeeds(SEND_EMAIL));
    history.round(succeeds(UPDATE_PLAN));
    history.answered();

    var ended = history.ended(turn);

    assertThat(ended.trajectory())
        .isEqualTo(
            new Trajectory(
                List.of(
                    round(ok(DAYS_UNTIL), ok(UPDATE_PLAN)),
                    round(ok(UPDATE_PLAN)),
                    round(ok(SEND_EMAIL)),
                    round(ok(UPDATE_PLAN))),
                TurnOutcome.ANSWERED,
                version1("9d3f150c41316fbff71edac6211bc6bf266d40a7039f9edd854bf68337895ed5")));
  }

  @Test
  void a_turn_says_when_it_ran_what_it_cost_and_where_it_ended() {
    var history = new History();
    var turn = history.start();
    history.round(succeeds(SEND_EMAIL));
    history.answered();
    var ending = history.events.getLast();

    var ended = history.ended(turn);

    assertThat(ended.turn()).isEqualTo(turn);
    assertThat(ended.endingSeq()).isEqualTo(ending.event().seq());
    assertThat(ended.arrivedAt()).isEqualTo(NOW);
    assertThat(ended.startedAt()).isEqualTo(NOW.plusSeconds(1));
    assertThat(ended.endedAt()).isEqualTo(ending.at());
    assertThat(ended.label()).isEqualTo("note");
    assertThat(ended.modelCalls()).isEqualTo(2);
    assertThat(ended.modelRetries()).isZero();
    assertThat(ended.json())
        .isEqualTo(
            "{\"rounds\":[[{\"tool\":\"send_email\",\"outcome\":\"SUCCESS\"}]],"
                + "\"outcome\":\"ANSWERED\"}");
  }

  @Test
  void a_turn_without_calls_that_failed() {
    var history = new History();
    var turn = history.start();
    history.failed();
    var expected =
        new Trajectory(
            List.of(),
            TurnOutcome.FAILED,
            version1("c23f52a580e4d606ecc32d31180b7da43c238a394154f0aebfbfbd565fcb3feb"));

    assertThat(history.ended(turn).trajectory()).isEqualTo(expected);
    assertThat(EndedTurn.withoutCalls(TurnOutcome.FAILED)).isEqualTo(expected);
  }

  @Test
  void a_failed_call_and_a_denied_call_are_told_apart() {
    var history = new History();
    var turn = history.start();
    history.round(new Asked(SEND_EMAIL, Ends.FAILS), new Asked(DAYS_UNTIL, Ends.IS_DENIED));
    history.answered();

    assertThat(history.ended(turn).trajectory().rounds())
        .containsExactly(
            round(
                call(DAYS_UNTIL, Trajectory.CallOutcome.DENIED),
                call(SEND_EMAIL, Trajectory.CallOutcome.FAILED)));
  }

  static Stream<Arguments> endings() {
    return Stream.of(
        Arguments.of(
            new AgentCommand.InferenceOutcome.Answered(ANSWER, false, USAGE, Optional.empty()),
            TurnOutcome.ANSWERED),
        Arguments.of(
            new AgentCommand.InferenceOutcome.Answered(ANSWER, true, USAGE, Optional.empty()),
            TurnOutcome.TRUNCATED),
        Arguments.of(
            new AgentCommand.InferenceOutcome.Refused("unsafe", USAGE, Optional.empty()),
            TurnOutcome.REFUSED),
        Arguments.of(
            new AgentCommand.InferenceOutcome.Failed(
                new Failure.Permanent("no"), USAGE, Optional.empty()),
            TurnOutcome.FAILED),
        Arguments.of(null, TurnOutcome.STOPPED));
  }

  /** With no outcome to hear, the turn's policy ends it once its one call is over. */
  @ParameterizedTest
  @MethodSource("endings")
  void every_way_to_end_has_its_outcome(AgentCommand.InferenceOutcome heard, TurnOutcome outcome) {
    var history = new History((stats, now) -> new TurnDecision.FailTurn("enough"));
    var turn = history.start();
    if (heard == null) {
      history.round(succeeds(SEND_EMAIL));
    } else {
      history.heard(heard);
    }

    var ended = history.ended(turn);

    assertThat(ended.trajectory().outcome()).isEqualTo(outcome);
    assertThat(ended.modelCalls()).isEqualTo(1);
  }

  @Test
  void a_retried_model_call_is_counted_and_is_not_on_the_path() {
    var history = new History();
    var turn = history.start();
    history.tell(
        new AgentCommand.RetryInference(
            turn,
            new FailedAttempt(new Failure.Transient("busy"), USAGE, Optional.empty()),
            false));
    history.answered();

    var ended = history.ended(turn);

    assertThat(ended.modelCalls()).isEqualTo(2);
    assertThat(ended.modelRetries()).isEqualTo(1);
    assertThat(ended.trajectory().rounds()).isEmpty();
  }

  @Test
  void an_earlier_turn_is_read_from_a_history_that_went_on() {
    var history = new History();
    history.start();
    history.round(succeeds(SEND_EMAIL));
    history.answered();
    var second = history.start();
    history.round(succeeds(DAYS_UNTIL));
    history.failed();
    history.start();
    history.round(succeeds(UPDATE_PLAN));
    history.answered();

    var ended = history.ended(second);

    assertThat(ended.turn()).isEqualTo(second);
    assertThat(ended.trajectory().rounds()).containsExactly(round(ok(DAYS_UNTIL)));
    assertThat(ended.trajectory().outcome()).isEqualTo(TurnOutcome.FAILED);
    assertThat(ended.modelCalls()).isEqualTo(2);
  }

  @Test
  void a_turn_that_is_still_open_is_refused() {
    var history = new History();
    var turn = history.start();
    var events = history.events;

    assertThatThrownBy(() -> EndedTurn.of(events, turn)).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void a_turn_the_history_does_not_hold_is_refused() {
    var history = new History();
    history.start();
    history.answered();
    var events = history.events;
    var other = TurnId.of(99);

    assertThatThrownBy(() -> EndedTurn.of(events, other)).isInstanceOf(IllegalStateException.class);
  }
}
