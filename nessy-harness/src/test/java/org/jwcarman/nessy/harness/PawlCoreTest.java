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
import static org.jwcarman.nessy.harness.Stories.APPROVE_PAY;
import static org.jwcarman.nessy.harness.Stories.APPROVE_READ;
import static org.jwcarman.nessy.harness.Stories.NOW;
import static org.jwcarman.nessy.harness.Stories.PAY;
import static org.jwcarman.nessy.harness.Stories.PAY_KEY;
import static org.jwcarman.nessy.harness.Stories.PAY_TOOL;
import static org.jwcarman.nessy.harness.Stories.READ;
import static org.jwcarman.nessy.harness.Stories.READ_KEY;
import static org.jwcarman.nessy.harness.Stories.READ_TOOL;
import static org.jwcarman.nessy.harness.Stories.REQUEST;
import static org.jwcarman.nessy.harness.Stories.TURN;
import static org.jwcarman.nessy.harness.Stories.USAGE;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnDecision;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.TurnPolicy;
import org.jwcarman.nessy.backend.effect.AgentEffect;
import org.jwcarman.nessy.backend.effect.FailedAttempt;
import org.jwcarman.nessy.backend.event.ActionRequest;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.core.AgentCommand;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.nessy.inference.Failure;
import org.jwcarman.pawl.AbandonedTask;
import org.jwcarman.pawl.Decision;
import org.jwcarman.pawl.Projection;
import org.jwcarman.pawl.TaskContext;
import org.jwcarman.pawl.TaskHandler;
import org.jwcarman.pawl.TaskOutcome;
import org.jwcarman.pawl.TaskPolicy;
import org.jwcarman.pawl.test.PawlFixture;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class PawlCoreTest {

  private static final Duration SOON = Duration.ofSeconds(2);
  private static final Duration LATER = Duration.ofSeconds(8);
  private static final List<Duration> PAUSES = List.of(SOON, LATER);

  private static final AgentTask INFER = new AgentTask.Perform(new AgentEffect.Infer(TURN));
  private static final AgentTask REPORT = new AgentTask.ReportTurn(TURN);
  private static final AgentTask NEXT = new AgentTask.TakeNext();

  /** Performs every task by leaving it waiting for a reply, and notes which it was given. */
  private static final class Waiting implements TaskHandler<AgentTask, AgentCommand> {
    final List<AgentTask> performed = new CopyOnWriteArrayList<>();

    @Override
    public TaskPolicy policyFor(AgentTask task) {
      return TaskPolicy.once();
    }

    @Override
    public TaskOutcome<AgentCommand> perform(AgentTask task, TaskContext context) {
      performed.add(task);
      return TaskOutcome.awaitReply();
    }

    @Override
    public Optional<AgentCommand> onAbandoned(
        AbandonedTask<AgentTask> abandoned, TaskContext context) {
      return Optional.empty();
    }
  }

  private static PawlFixture<AgentState, AgentCommand, AgentEvent> rules() {
    return rules(TurnPolicy.unbounded());
  }

  private static PawlFixture<AgentState, AgentCommand, AgentEvent> rules(TurnPolicy policy) {
    return PawlFixture.with(StoredJson.CODECS)
        .of(
            AgentState.class,
            AgentEvent.class,
            AgentTask.class,
            Projection.of(PawlCore::initial, PawlCore::apply),
            new PawlCore(policy, PAUSES, Reports.NONE));
  }

  private static PawlFixture<AgentState, AgentCommand, AgentEvent> machine(Waiting handler) {
    return machine(TurnPolicy.unbounded(), handler);
  }

  private static PawlFixture<AgentState, AgentCommand, AgentEvent> machine(
      TurnPolicy policy, Waiting handler) {
    return PawlFixture.with(StoredJson.CODECS)
        .running(pawl ->
            pawl.stateMachine("rules")
                .states(AgentState.class, PawlCore::initial)
                .events(AgentEvent.class, PawlCore::apply)
                .tasks(AgentTask.class, handler)
                .decider(new PawlCore(policy, PAUSES, Reports.NONE))
                .build());
  }

  private static AgentState after(AgentState state, AgentEvent... events) {
    return state.applyAll(List.of(events));
  }

  private static AgentState inferring() {
    return after(AgentState.idle(Seq.NONE), Stories.started());
  }

  private static FailedAttempt attempt() {
    return new FailedAttempt(new Failure.Transient("busy"), USAGE, Optional.empty());
  }

  private static AgentCommand retry(TurnId turn) {
    return new AgentCommand.RetryInference(turn, attempt(), false);
  }

  private static AgentEvent attempted(long seq) {
    return new AgentEvent.InferenceAttempted(
        Seq.of(seq), TURN, new Failure.Transient("busy"), USAGE, Optional.empty());
  }

  private static AgentEvent approved(long seq) {
    return new AgentEvent.ToolApproved(
        Seq.of(seq), TURN, READ, Optional.of("dana"), Stories.evidence(), READ_KEY);
  }

  private static AgentEvent denied(long seq) {
    return new AgentEvent.ToolDenied(
        Seq.of(seq), TURN, PAY, "too much", Optional.of("dana"), Stories.evidence(), PAY_KEY);
  }

  @Nested
  class An_agent {

    @Test
    void starts_idle_with_nothing_behind_it() {
      assertThat(PawlCore.initial("agent")).isEqualTo(AgentState.idle(Seq.NONE));
    }

    @Test
    void that_is_told_something_asks_the_model() {
      rules()
          .given()
          .when()
          .command(Stories.start())
          .then()
          .expectEvents(Stories.started())
          .expectTasks(INFER)
          .expectState(inferring());
    }

    @Test
    void cannot_be_given_no_pause_to_retry_after() {
      List<Duration> none = List.of();
      TurnPolicy policy = TurnPolicy.unbounded();

      assertThatThrownBy(() -> new PawlCore(policy, none, Reports.NONE))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Nested
  class A_turn_with_two_calls {

    @Test
    void runs_the_approved_one_tells_the_model_of_the_denied_one_and_answers() {
      var handler = new Waiting();
      var callRead =
          new AgentTask.Perform(new AgentEffect.CallTool(TURN, REQUEST, READ, READ_TOOL, READ_KEY));

      machine(handler)
          .given()
          .command(Stories.start())
          .timePasses(Duration.ZERO)
          .reply(Stories.askingForCalls())
          .timePasses(Duration.ZERO)
          .when()
          .reply(new AgentTask.Perform(APPROVE_PAY), Stories.deny(PAY))
          .then()
          .expectEvents(denied(3))
          .expectTasks(new AgentTask.Perform(APPROVE_READ))
          .and()
          .when()
          .reply(Stories.approve(READ))
          .then()
          .expectEvents(approved(4))
          .expectTasks(callRead)
          .and()
          .timePasses(Duration.ZERO)
          .when()
          .reply(Stories.succeed(READ))
          .then()
          .expectTasks(INFER)
          .and()
          .timePasses(Duration.ZERO)
          .when()
          .reply(Stories.answering())
          .then()
          .expectEvents(
              new AgentEvent.InferenceAnswered(
                  Seq.of(6), TURN, ANSWER, false, USAGE, Optional.empty()))
          .expectTasks(REPORT, NEXT);
    }

    @Test
    void asks_an_approver_about_each() {
      rules()
          .given()
          .command(Stories.start())
          .when()
          .command(Stories.askingForCalls())
          .then()
          .expectEvents(Stories.requested())
          .expectTasks(
              INFER, new AgentTask.Perform(APPROVE_READ), new AgentTask.Perform(APPROVE_PAY));
    }
  }

  @Nested
  class A_failed_model_call {

    @Test
    void is_written_down_and_made_again() {
      rules()
          .given()
          .command(Stories.start())
          .when()
          .command(retry(TURN))
          .then()
          .expectEvents(attempted(2))
          .expectTasks(INFER, INFER)
          .expectState(after(inferring(), attempted(2)));
    }

    @Test
    void is_made_again_only_once_its_pause_is_over() {
      var handler = new Waiting();

      machine(handler)
          .given()
          .command(Stories.start())
          .timePasses(Duration.ZERO)
          .reply(retry(TURN))
          .timePasses(SOON.minusMillis(1))
          .when()
          .timePasses(Duration.ZERO);

      assertThat(handler.performed).containsExactly(INFER);

      var again = new Waiting();
      machine(again)
          .given()
          .command(Stories.start())
          .timePasses(Duration.ZERO)
          .reply(retry(TURN))
          .when()
          .timePasses(SOON);

      assertThat(again.performed).containsExactly(INFER, INFER);
    }

    @Test
    void waits_longer_each_time_and_then_as_long_as_the_last_time() {
      var core = new PawlCore(TurnPolicy.unbounded(), PAUSES, Reports.NONE);
      AgentState state = inferring();

      for (Duration pause : List.of(SOON, LATER, LATER)) {
        var decision = core.decide(state, retry(TURN), NOW);
        assertThat(decision.tasks())
            .containsExactly(new Decision.Planned<>(INFER, new Decision.When.After(pause)));
        state = state.applyAll(decision.events());
      }
    }

    @Test
    void of_another_turn_changes_nothing() {
      rules().given().command(Stories.start()).when().command(retry(TurnId.of(9))).expectIgnored();
    }
  }

  @Nested
  class A_turn_that_ends {

    private void ends(AgentCommand command, AgentEvent ending) {
      rules()
          .given()
          .command(Stories.start())
          .when()
          .command(command)
          .then()
          .expectEvents(ending)
          .expectTasks(INFER, REPORT, NEXT)
          .expectState(after(inferring(), ending));
    }

    @Test
    void answered_is_reported_and_the_next_input_taken() {
      ends(
          Stories.answering(),
          new AgentEvent.InferenceAnswered(
              Seq.of(2), TURN, ANSWER, false, USAGE, Optional.empty()));
    }

    @Test
    void cut_off_is_reported_and_the_next_input_taken() {
      ends(
          Stories.heard(
              new AgentCommand.InferenceOutcome.Answered(ANSWER, true, USAGE, Optional.empty())),
          new AgentEvent.InferenceAnswered(Seq.of(2), TURN, ANSWER, true, USAGE, Optional.empty()));
    }

    @Test
    void refused_is_reported_and_the_next_input_taken() {
      ends(
          Stories.heard(
              new AgentCommand.InferenceOutcome.Refused("unsafe", USAGE, Optional.empty())),
          new AgentEvent.InferenceRefused(Seq.of(2), TURN, "unsafe", USAGE, Optional.empty()));
    }

    @Test
    void failed_is_reported_and_the_next_input_taken() {
      var failure = new Failure.Permanent("no such model");

      ends(
          Stories.heard(new AgentCommand.InferenceOutcome.Failed(failure, USAGE, Optional.empty())),
          new AgentEvent.InferenceFailed(Seq.of(2), TURN, failure, USAGE, Optional.empty()));
    }

    @Test
    void by_its_policy_is_reported_and_the_next_input_taken() {
      var deniedRead =
          new AgentEvent.ToolDenied(
              Seq.of(4), TURN, READ, "too much", Optional.of("dana"), Stories.evidence(), READ_KEY);
      var stopped = new AgentEvent.TurnStopped(Seq.of(5), TURN, "enough");

      machine((stats, now) -> new TurnDecision.FailTurn("enough"), new Waiting())
          .given()
          .command(Stories.start())
          .timePasses(Duration.ZERO)
          .reply(Stories.askingForCalls())
          .timePasses(Duration.ZERO)
          .when()
          .reply(new AgentTask.Perform(APPROVE_PAY), Stories.deny(PAY))
          .then()
          .and()
          .when()
          .reply(Stories.deny(READ))
          .then()
          .expectEvents(deniedRead, stopped)
          .expectTasks(REPORT, NEXT)
          .expectState(after(inferring(), Stories.requested(), denied(3), deniedRead, stopped));
    }
  }

  @Nested
  class With_somebody_listening {

    private static final Reports LISTENED = new Reports(false, false, true, false);

    private static AgentTask narrate(long first, long last) {
      return new AgentTask.Narrate(Seq.of(first), Seq.of(last));
    }

    private static List<AgentTask> planned(
        TurnPolicy policy, Reports reports, AgentState state, AgentCommand command) {
      return new PawlCore(policy, PAUSES, reports)
          .decide(state, command, NOW).tasks().stream().map(Decision.Planned::task).toList();
    }

    private static List<AgentTask> planned(AgentState state, AgentCommand command) {
      return planned(TurnPolicy.unbounded(), LISTENED, state, command);
    }

    @Test
    void what_is_saved_is_told_before_the_other_work_is_done() {
      assertThat(planned(AgentState.idle(Seq.NONE), Stories.start()))
          .containsExactly(narrate(1, 1), INFER);
    }

    @Test
    void the_end_of_a_turn_is_told_before_it_is_reported() {
      assertThat(planned(inferring(), Stories.answering()))
          .containsExactly(narrate(2, 2), REPORT, NEXT);
    }

    @Test
    void the_end_of_an_asked_turn_is_told_before_its_slot_is_filled() {
      assertThat(
              planned(
                  TurnPolicy.unbounded(),
                  new Reports(true, false, true, false),
                  inferring(),
                  Stories.answering()))
          .containsExactly(narrate(2, 2), new AgentTask.DeliverAnswer(TURN), REPORT, NEXT);
    }

    @Test
    void several_events_saved_together_are_told_by_one_task() {
      var state = after(inferring(), Stories.requested(), denied(3));
      TurnPolicy stops = (stats, now) -> new TurnDecision.FailTurn("enough");

      assertThat(planned(stops, LISTENED, state, Stories.deny(READ)))
          .containsExactly(narrate(4, 5), REPORT, NEXT);
    }

    @Test
    void a_decision_that_saves_nothing_tells_nothing() {
      assertThat(planned(inferring(), retry(TurnId.of(9)))).isEmpty();
    }
  }

  @Nested
  class A_turn_of_an_asked_agent {

    private static final AgentTask DELIVER = new AgentTask.DeliverAnswer(TURN);
    private static final Reports ASKED = new Reports(true, false, false, false);

    private void delivers(TurnPolicy policy, AgentState state, AgentCommand ending) {
      var core = new PawlCore(policy, PAUSES, ASKED);

      var decision = core.decide(state, ending, NOW);

      assertThat(decision.tasks())
          .extracting(Decision.Planned::task)
          .containsExactly(DELIVER, REPORT, NEXT);
    }

    private void delivers(AgentCommand ending) {
      delivers(TurnPolicy.unbounded(), inferring(), ending);
    }

    @Test
    void that_is_answered_fills_its_slot_before_it_is_reported() {
      delivers(Stories.answering());
    }

    @Test
    void that_is_refused_fills_its_slot_before_it_is_reported() {
      delivers(
          Stories.heard(
              new AgentCommand.InferenceOutcome.Refused("unsafe", USAGE, Optional.empty())));
    }

    @Test
    void that_fails_fills_its_slot_before_it_is_reported() {
      delivers(
          Stories.heard(
              new AgentCommand.InferenceOutcome.Failed(
                  new Failure.Permanent("no such model"), USAGE, Optional.empty())));
    }

    @Test
    void that_its_policy_stops_fills_its_slot_before_it_is_reported() {
      TurnPolicy stopping = (stats, now) -> new TurnDecision.FailTurn("enough");
      var core = new PawlCore(stopping, PAUSES, ASKED);
      var state =
          inferring().applyAll(core.decide(inferring(), Stories.askingForCalls(), NOW).events());
      state = state.applyAll(core.decide(state, Stories.deny(PAY), NOW).events());

      delivers(stopping, state, Stories.deny(READ));
    }
  }

  @Nested
  class A_turn_of_a_subagent {

    private static final AgentTask DELIVER = new AgentTask.DeliverOutcome(TURN);
    private static final Reports OWING = new Reports(false, true, false, false);

    private void delivers(TurnPolicy policy, AgentState state, AgentCommand ending) {
      var core = new PawlCore(policy, PAUSES, OWING);

      var decision = core.decide(state, ending, NOW);

      assertThat(decision.tasks())
          .extracting(Decision.Planned::task)
          .containsExactly(DELIVER, REPORT, NEXT);
    }

    private void delivers(AgentCommand ending) {
      delivers(TurnPolicy.unbounded(), inferring(), ending);
    }

    @Test
    void that_is_answered_delivers_its_outcome_before_it_is_reported() {
      delivers(Stories.answering());
    }

    @Test
    void that_is_refused_delivers_its_outcome_before_it_is_reported() {
      delivers(
          Stories.heard(
              new AgentCommand.InferenceOutcome.Refused("unsafe", USAGE, Optional.empty())));
    }

    @Test
    void that_fails_delivers_its_outcome_before_it_is_reported() {
      delivers(
          Stories.heard(
              new AgentCommand.InferenceOutcome.Failed(
                  new Failure.Permanent("no such model"), USAGE, Optional.empty())));
    }

    @Test
    void that_its_policy_stops_delivers_its_outcome_before_it_is_reported() {
      TurnPolicy stopping = (stats, now) -> new TurnDecision.FailTurn("enough");
      var core = new PawlCore(stopping, PAUSES, OWING);
      var state =
          inferring().applyAll(core.decide(inferring(), Stories.askingForCalls(), NOW).events());
      state = state.applyAll(core.decide(state, Stories.deny(PAY), NOW).events());

      delivers(stopping, state, Stories.deny(READ));
    }
  }

  @Nested
  class A_turn_of_an_agent_with_summaries {

    private static final AgentTask AFTER = new AgentTask.AfterTurn();
    private static final Reports SUMMARIZED = new Reports(false, false, false, true);

    private static List<AgentTask> planned(
        TurnPolicy policy, Reports reports, AgentState state, AgentCommand command) {
      return new PawlCore(policy, PAUSES, reports)
          .decide(state, command, NOW).tasks().stream().map(Decision.Planned::task).toList();
    }

    private static void works(TurnPolicy policy, AgentState state, AgentCommand ending) {
      assertThat(planned(policy, SUMMARIZED, state, ending)).containsExactly(REPORT, NEXT, AFTER);
      assertThat(planned(policy, Reports.NONE, state, ending)).containsExactly(REPORT, NEXT);
    }

    private static void works(AgentCommand ending) {
      works(TurnPolicy.unbounded(), inferring(), ending);
    }

    @Test
    void that_is_answered_has_its_work_planned_after_the_next_input_is_taken() {
      works(Stories.answering());
    }

    @Test
    void that_is_cut_off_has_its_work_planned() {
      works(
          Stories.heard(
              new AgentCommand.InferenceOutcome.Answered(ANSWER, true, USAGE, Optional.empty())));
    }

    @Test
    void that_is_refused_has_its_work_planned() {
      works(
          Stories.heard(
              new AgentCommand.InferenceOutcome.Refused("unsafe", USAGE, Optional.empty())));
    }

    @Test
    void that_fails_has_its_work_planned() {
      works(
          Stories.heard(
              new AgentCommand.InferenceOutcome.Failed(
                  new Failure.Permanent("no such model"), USAGE, Optional.empty())));
    }

    @Test
    void that_its_policy_stops_has_its_work_planned() {
      TurnPolicy stopping = (stats, now) -> new TurnDecision.FailTurn("enough");
      var core = new PawlCore(stopping, PAUSES, SUMMARIZED);
      var state =
          inferring().applyAll(core.decide(inferring(), Stories.askingForCalls(), NOW).events());
      state = state.applyAll(core.decide(state, Stories.deny(PAY), NOW).events());

      works(stopping, state, Stories.deny(READ));
    }

    @Test
    void that_is_asked_and_listened_to_has_its_work_planned_last() {
      assertThat(
              planned(
                  TurnPolicy.unbounded(),
                  new Reports(true, false, true, true),
                  inferring(),
                  Stories.answering()))
          .containsExactly(
              new AgentTask.Narrate(Seq.of(2), Seq.of(2)),
              new AgentTask.DeliverAnswer(TURN),
              REPORT,
              NEXT,
              AFTER);
    }

    @Test
    void has_none_planned_while_it_is_still_open() {
      assertThat(
              planned(
                  TurnPolicy.unbounded(), SUMMARIZED, AgentState.idle(Seq.NONE), Stories.start()))
          .containsExactly(INFER);
    }
  }

  @Nested
  class A_repeated_answer {

    @Test
    void from_the_model_changes_nothing() {
      rules()
          .given()
          .command(Stories.start())
          .command(Stories.answering())
          .when()
          .command(Stories.answering())
          .expectIgnored();
    }

    @Test
    void from_an_approver_changes_nothing() {
      rules()
          .given()
          .command(Stories.start())
          .command(Stories.askingForCalls())
          .command(Stories.approve(READ))
          .when()
          .command(Stories.approve(READ))
          .expectIgnored();
    }
  }

  @Nested
  class A_terminated_agent {

    @Test
    void ignores_an_input() {
      rules()
          .given()
          .command(new AgentCommand.Terminate())
          .when()
          .command(Stories.start())
          .then()
          .expectIgnored()
          .expectState(new AgentState.Terminal());
    }

    @Test
    void ignores_being_terminated_again() {
      rules()
          .given()
          .command(new AgentCommand.Terminate())
          .when()
          .command(new AgentCommand.Terminate())
          .expectIgnored();
    }

    @Test
    void ignores_a_late_answer() {
      rules()
          .given()
          .command(new AgentCommand.Terminate())
          .when()
          .command(Stories.answering())
          .expectIgnored();
    }
  }

  @Nested
  class A_request_that_repeats_itself {

    private void isTurnedAway(ActionRequest first, ActionRequest second) {
      var core = new PawlCore(TurnPolicy.unbounded(), PAUSES, Reports.NONE);
      var state = inferring();
      var command =
          Stories.heard(
              new AgentCommand.InferenceOutcome.RequestedActions(
                  PayloadRef.of("request"), List.of(first, second), USAGE, Optional.empty()));

      assertThatThrownBy(() -> core.decide(state, command, NOW))
          .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void is_turned_away_when_two_calls_have_one_id() {
      isTurnedAway(
          new ActionRequest.ToolCall(READ, READ_TOOL, "Read the books", READ_KEY),
          new ActionRequest.ToolCall(READ, PAY_TOOL, "Pay the bill", PAY_KEY));
    }

    @Test
    void is_turned_away_when_two_calls_have_one_idempotency_key() {
      isTurnedAway(
          new ActionRequest.ToolCall(READ, READ_TOOL, "Read the books", READ_KEY),
          new ActionRequest.ToolCall(PAY, PAY_TOOL, "Pay the bill", READ_KEY));
    }
  }

  @Nested
  class Tasks_of_a_decision {

    @Test
    void are_none_when_nothing_happened() {
      var core = new PawlCore(TurnPolicy.unbounded(), PAUSES, Reports.NONE);

      var decision = core.decide(AgentState.idle(Seq.NONE), Stories.answering(), NOW);

      assertThat(decision.ignored()).isTrue();
      assertThat(decision.tasks()).isEmpty();
    }
  }
}
