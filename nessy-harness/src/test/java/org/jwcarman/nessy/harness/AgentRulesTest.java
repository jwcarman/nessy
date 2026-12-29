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
import static org.jwcarman.nessy.harness.Samples.FIRST;
import static org.jwcarman.nessy.harness.Samples.INPUT;
import static org.jwcarman.nessy.harness.Samples.PAY;
import static org.jwcarman.nessy.harness.Samples.READ;
import static org.jwcarman.nessy.harness.Samples.SECOND;
import static org.jwcarman.nessy.harness.Samples.answer;
import static org.jwcarman.nessy.harness.Samples.calls;
import static org.jwcarman.nessy.harness.Samples.failure;
import static org.jwcarman.nessy.harness.Samples.refusal;
import static org.jwcarman.nessy.harness.Samples.truncated;
import static org.jwcarman.nessy.harness.Samples.turnAfter;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.pawl.AbandonedTask;
import org.jwcarman.pawl.Decision;
import org.jwcarman.pawl.TaskContext;
import org.jwcarman.pawl.TaskHandler;
import org.jwcarman.pawl.TaskOutcome;
import org.jwcarman.pawl.TaskPolicy;
import org.jwcarman.pawl.test.PawlFixture;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.InferenceResult.Failure.Kind;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AgentRulesTest {

  private static final Duration FIRST_PAUSE = Duration.ofSeconds(2);
  private static final Duration SECOND_PAUSE = Duration.ofSeconds(10);

  private final AgentRules rules = new AgentRules(List.of(FIRST_PAUSE, SECOND_PAUSE));

  private final PawlFixture<AgentState, AgentCommand, AgentEvent> fixture =
      PawlFixture.with(Json.CODECS).of(rules);

  /** What the rules make of some commands, one after another. */
  private final class Agent {
    private AgentState state = rules.initial();
    private final List<AgentEvent> events = new ArrayList<>();
    private Decision<AgentEvent, AgentTask> last;
    private int keysMinted = 100;

    List<AgentTask> tell(AgentCommand command) {
      last = rules.decide(state, command, Instant.EPOCH);
      for (AgentEvent event : last.events()) {
        events.add(event);
        state = rules.apply(state, event);
      }
      return last.tasks().stream().map(Decision.Planned::task).toList();
    }

    List<AgentTask> hear(InferenceResult result) {
      List<IdempotencyKey> keys = new ArrayList<>();
      if (result instanceof InferenceResult.ToolCalls wanted) {
        wanted.calls().forEach(call -> keys.add(Samples.key(++keysMinted)));
      }
      return tell(new AgentCommand.HearModel(state.step(), result, keys));
    }

    AgentState.Thinking thinking() {
      return (AgentState.Thinking) state;
    }

    AgentState.Acting acting() {
      return (AgentState.Acting) state;
    }

    IdempotencyKey key(int index) {
      return acting().actions().get(index).key();
    }

    Turn lastTurn() {
      return state.history().getLast();
    }
  }

  private Agent begun() {
    var agent = new Agent();
    agent.tell(new AgentCommand.Begin(INPUT));
    return agent;
  }

  /** Waiting on approvals for two calls, keyed FIRST and SECOND. */
  private Agent askedForTwo() {
    var agent = begun();
    agent.tell(new AgentCommand.HearModel(1, calls(READ, PAY), List.of(FIRST, SECOND)));
    return agent;
  }

  /** Answers with two calls and one key. */
  private static final class Forgetful implements TaskHandler<AgentTask, AgentCommand> {
    @Override
    public TaskPolicy policyFor(AgentTask task) {
      return TaskPolicy.retrying(3);
    }

    @Override
    public TaskOutcome<AgentCommand> perform(AgentTask task, TaskContext context) {
      return task instanceof AgentTask.AskModel(int step)
          ? TaskOutcome.tell(new AgentCommand.HearModel(step, calls(READ, PAY), List.of(FIRST)))
          : TaskOutcome.done();
    }

    @Override
    public Optional<AgentCommand> onAbandoned(
        AbandonedTask<AgentTask> abandoned, TaskContext context) {
      return Optional.of(new AgentCommand.GiveUpOnModel(1, "given up"));
    }
  }

  private static AgentCommand approve(IdempotencyKey key) {
    return new AgentCommand.Decide(key, ApprovalResult.approved());
  }

  private static AgentCommand finish(IdempotencyKey key, Block.ToolCall call, String text) {
    return new AgentCommand.Finish(key, ToolResult.of(call, text));
  }

  private static List<ToolResult> resultsOf(Turn turn) {
    return turn.exchanges().getLast().results();
  }

  @Nested
  class A_turn {

    @Test
    void an_idle_agent_begins_a_turn() {
      fixture
          .given()
          .when()
          .command(new AgentCommand.Begin(INPUT))
          .then()
          .expectEvents(new AgentEvent.Began(INPUT))
          .expectTasks(new AgentTask.AskModel(1))
          .expectState(new AgentState.Thinking(List.of(), 1, 0, Turn.of(INPUT), 0));
    }

    @Test
    void a_busy_agent_ignores_another_beginning() {
      fixture
          .given()
          .event(new AgentEvent.Began(INPUT))
          .when()
          .command(new AgentCommand.Begin(INPUT))
          .then()
          .expectIgnored();
      fixture
          .given()
          .event(new AgentEvent.Began(INPUT))
          .event(new AgentEvent.ModelHeard(1, calls(READ), List.of(FIRST)))
          .when()
          .command(new AgentCommand.Begin(INPUT))
          .then()
          .expectIgnored();
    }

    @Test
    void a_beginning_with_nothing_in_it_is_ignored() {
      fixture.given().when().command(new AgentCommand.Begin(List.of())).then().expectIgnored();
    }

    @Test
    void an_answer_ends_the_turn() {
      var turn = Turn.of(INPUT).ended(new Turn.Result.Answered(answer("hi").content()));

      fixture
          .given()
          .event(new AgentEvent.Began(INPUT))
          .when()
          .command(new AgentCommand.HearModel(1, answer("hi"), List.of()))
          .then()
          .expectEvents(new AgentEvent.ModelHeard(1, answer("hi"), List.of()))
          .expectTasks(new AgentTask.ReportTurn(turn), new AgentTask.TakeNext())
          .expectState(new AgentState.Idle(List.of(turn), 1, 0));
    }

    @Test
    void the_next_turn_keeps_the_history_and_counts_on() {
      var agent = begun();
      agent.hear(answer("hi"));

      assertThat(agent.tell(new AgentCommand.Begin(INPUT)))
          .containsExactly(new AgentTask.AskModel(2));
      assertThat(agent.state.history()).hasSize(1);
    }
  }

  @Nested
  class Tool_calls {

    @Test
    void each_tool_call_needs_an_approval_first() {
      fixture
          .given()
          .event(new AgentEvent.Began(INPUT))
          .when()
          .command(new AgentCommand.HearModel(1, calls(READ, PAY), List.of(FIRST, SECOND)))
          .then()
          .expectEvents(new AgentEvent.ModelHeard(1, calls(READ, PAY), List.of(FIRST, SECOND)))
          .expectTasks(
              new AgentTask.SeekApproval(FIRST, READ), new AgentTask.SeekApproval(SECOND, PAY));
    }

    @Test
    void an_approved_call_is_made() {
      fixture
          .given()
          .event(new AgentEvent.Began(INPUT))
          .event(new AgentEvent.ModelHeard(1, calls(PAY), List.of(FIRST)))
          .when()
          .command(approve(FIRST))
          .then()
          .expectEvents(new AgentEvent.Decided(FIRST, ApprovalResult.approved()))
          .expectTasks(new AgentTask.CallTool(FIRST, PAY));
    }

    @Test
    void a_denied_call_is_never_made_and_the_model_is_told_why() {
      var agent = askedForTwo();
      agent.tell(approve(FIRST));
      var tasks = agent.tell(new AgentCommand.Decide(SECOND, ApprovalResult.denied("too much")));

      assertThat(tasks).isEmpty();
      agent.tell(finish(FIRST, READ, "10"));
      assertThat(resultsOf(agent.thinking().active()))
          .containsExactly(ToolResult.of(READ, "10"), ToolResult.failed(PAY, "Not done: too much"));
    }

    @Test
    void the_model_is_asked_again_only_once_every_call_has_a_result() {
      var agent = askedForTwo();
      agent.tell(approve(SECOND));
      agent.tell(approve(FIRST));

      assertThat(agent.tell(finish(SECOND, PAY, "paid"))).isEmpty();
      assertThat(agent.tell(finish(FIRST, READ, "10"))).containsExactly(new AgentTask.AskModel(2));
      assertThat(agent.thinking().active().exchanges())
          .containsExactly(
              new Exchange(
                  List.of(READ, PAY),
                  List.of(ToolResult.of(READ, "10"), ToolResult.of(PAY, "paid")),
                  List.of()));
    }

    @Test
    void a_result_is_filed_under_the_call_it_was_reported_for() {
      var agent = begun();
      agent.tell(new AgentCommand.HearModel(1, calls(READ), List.of(FIRST)));
      agent.tell(approve(FIRST));
      agent.tell(finish(FIRST, PAY, "10"));

      assertThat(resultsOf(agent.thinking().active())).containsExactly(ToolResult.of(READ, "10"));
    }

    @Test
    void nothing_but_an_approval_leads_to_a_tool_call() {
      var agent = askedForTwo();
      var before = agent.state;

      assertThat(agent.tell(finish(FIRST, READ, "10"))).isEmpty();
      assertThat(agent.last.ignored()).isTrue();
      assertThat(agent.tell(new AgentCommand.Lose(FIRST))).isEmpty();
      assertThat(agent.last.ignored()).isTrue();
      assertThat(agent.state).isEqualTo(before);
    }

    @Test
    void a_second_decision_is_ignored() {
      var agent = askedForTwo();
      agent.tell(approve(FIRST));
      var before = agent.state;

      assertThat(agent.tell(approve(FIRST))).isEmpty();
      assertThat(agent.tell(new AgentCommand.Decide(FIRST, ApprovalResult.denied("no")))).isEmpty();
      assertThat(agent.state).isEqualTo(before);
    }

    @Test
    void a_result_heard_twice_counts_once() {
      var agent = askedForTwo();
      agent.tell(approve(FIRST));
      agent.tell(finish(FIRST, READ, "10"));
      var before = agent.state;

      assertThat(agent.tell(finish(FIRST, READ, "11"))).isEmpty();
      assertThat(agent.last.ignored()).isTrue();
      assertThat(agent.state).isEqualTo(before);
    }

    @Test
    void an_answer_to_an_earlier_step_is_ignored() {
      var agent = askedForTwo();
      agent.tell(new AgentCommand.Decide(FIRST, ApprovalResult.denied("no")));
      agent.tell(new AgentCommand.Decide(SECOND, ApprovalResult.denied("no")));
      var before = agent.state;

      assertThat(agent.tell(new AgentCommand.HearModel(1, answer("late"), List.of()))).isEmpty();
      assertThat(agent.last.ignored()).isTrue();
      assertThat(agent.state).isEqualTo(before);
    }

    @Test
    void a_failed_tool_result_is_still_a_failure_when_the_model_sees_it() {
      var agent = begun();
      agent.tell(new AgentCommand.HearModel(1, calls(READ), List.of(FIRST)));
      agent.tell(approve(FIRST));
      agent.tell(new AgentCommand.Finish(FIRST, ToolResult.failed(READ, "no such invoice")));

      assertThat(resultsOf(agent.thinking().active()))
          .containsExactly(ToolResult.failed(READ, "no such invoice"));
    }

    @Test
    void everything_the_model_said_while_asking_goes_back_to_it() {
      List<Block.ToolCallContent> said =
          List.of(
              new Block.VendorData("some-vendor", "reasoning"),
              new Block.Commentary("Let me look."),
              READ);
      var agent = begun();
      agent.tell(
          new AgentCommand.HearModel(
              1, new InferenceResult.ToolCalls(said, Samples.USAGE), List.of(FIRST)));
      agent.tell(new AgentCommand.Decide(FIRST, ApprovalResult.denied("no")));

      assertThat(agent.thinking().active().exchanges().getLast().request()).isEqualTo(said);
    }

    @Test
    void calls_without_a_key_each_are_a_failed_call() {
      var decision =
          rules.decide(
              new AgentState.Thinking(List.of(), 1, 0, Turn.of(INPUT), 0),
              new AgentCommand.HearModel(1, calls(READ, PAY), List.of(FIRST, FIRST)),
              Instant.EPOCH);

      assertThat(decision.tasks())
          .extracting(Decision.Planned::task)
          .containsExactly(new AgentTask.AskModel(2));
    }

    @Test
    void calls_without_a_key_each_do_not_leave_the_agent_waiting_for_ever() {
      var turn = Turn.of(INPUT).ended(new Turn.Result.Failed());

      PawlFixture.with(Json.CODECS)
          .<AgentState, AgentCommand, AgentEvent>running(pawl ->
              pawl.stateMachine("rules", new AgentRules(List.of()))
                  .taskHandler(new Forgetful())
                  .start())
          .given()
          .command(new AgentCommand.Begin(INPUT))
          .when()
          .timePasses(Duration.ofDays(30))
          .then()
          .expectTasks()
          .expectState(new AgentState.Idle(List.of(turn), 2, 0));
    }
  }

  @Nested
  class A_lost_call {

    @Test
    void a_lost_call_ends_the_turn_once_the_others_are_settled() {
      var agent = askedForTwo();
      agent.tell(approve(FIRST));
      agent.tell(approve(SECOND));

      assertThat(agent.tell(new AgentCommand.Lose(SECOND))).isEmpty();
      assertThat(agent.last.events()).containsExactly(new AgentEvent.CallLost(SECOND));

      var tasks = agent.tell(finish(FIRST, READ, "10"));
      assertThat(agent.last.events()).hasSize(2).last().isInstanceOf(AgentEvent.TurnFailed.class);
      assertThat(tasks)
          .containsExactly(new AgentTask.ReportTurn(agent.lastTurn()), new AgentTask.TakeNext());
      assertThat(agent.lastTurn().result()).contains(new Turn.Result.Failed());
      assertThat(resultsOf(agent.lastTurn()))
          .containsExactly(
              ToolResult.of(READ, "10"),
              ToolResult.failed(PAY, "Nobody knows whether this was done."));
    }

    @Test
    void a_call_still_waiting_for_approval_is_not_waited_for() {
      var agent = askedForTwo();
      agent.tell(approve(FIRST));

      var tasks = agent.tell(new AgentCommand.Lose(FIRST));

      assertThat(agent.last.events()).hasSize(2).first().isEqualTo(new AgentEvent.CallLost(FIRST));
      assertThat(agent.last.events()).last().isInstanceOf(AgentEvent.TurnFailed.class);
      assertThat(tasks)
          .containsExactly(new AgentTask.ReportTurn(agent.lastTurn()), new AgentTask.TakeNext());
      assertThat(resultsOf(agent.lastTurn()))
          .containsExactly(
              ToolResult.failed(READ, "Nobody knows whether this was done."),
              ToolResult.failed(PAY, "Not done: the turn ended first."));
      assertThat(agent.tell(approve(SECOND))).isEmpty();
      assertThat(agent.last.ignored()).isTrue();
    }

    @Test
    void no_call_is_approved_once_one_is_lost() {
      var mail = new Block.ToolCall("call-3", "mail", "{}");
      var third = Samples.key(3);
      var agent = begun();
      agent.tell(
          new AgentCommand.HearModel(1, calls(READ, PAY, mail), List.of(FIRST, SECOND, third)));
      agent.tell(approve(FIRST));
      agent.tell(approve(SECOND));
      agent.tell(new AgentCommand.Lose(FIRST));
      assertThat(agent.last.events()).containsExactly(new AgentEvent.CallLost(FIRST));
      var before = agent.state;

      assertThat(agent.tell(approve(third))).isEmpty();
      assertThat(agent.last.ignored()).isTrue();
      assertThat(agent.tell(new AgentCommand.Decide(third, ApprovalResult.denied("no")))).isEmpty();
      assertThat(agent.last.ignored()).isTrue();
      assertThat(agent.state).isEqualTo(before);

      agent.tell(finish(SECOND, PAY, "paid"));

      assertThat(agent.last.events()).hasSize(2).last().isInstanceOf(AgentEvent.TurnFailed.class);
      assertThat(resultsOf(agent.lastTurn()))
          .containsExactly(
              ToolResult.failed(READ, "Nobody knows whether this was done."),
              ToolResult.of(PAY, "paid"),
              ToolResult.failed(mail, "Not done: the turn ended first."));
    }

    @Test
    void a_call_lost_last_ends_the_turn_at_once() {
      var agent = askedForTwo();
      agent.tell(approve(FIRST));
      agent.tell(approve(SECOND));
      agent.tell(finish(FIRST, READ, "10"));
      agent.tell(new AgentCommand.Lose(SECOND));

      assertThat(agent.last.events()).hasSize(2).first().isEqualTo(new AgentEvent.CallLost(SECOND));
      assertThat(agent.state).isInstanceOf(AgentState.Idle.class);
    }
  }

  @Nested
  class A_failed_model_call {

    @Test
    void a_failed_model_call_is_tried_three_times_in_all() {
      var agent = begun();

      assertThat(agent.hear(failure(Kind.TRANSIENT))).containsExactly(new AgentTask.AskModel(2));
      assertThat(agent.last.tasks().getFirst().when())
          .isEqualTo(new Decision.When.After(FIRST_PAUSE));
      assertThat(agent.hear(failure(Kind.UNKNOWN))).containsExactly(new AgentTask.AskModel(3));
      assertThat(agent.last.tasks().getFirst().when())
          .isEqualTo(new Decision.When.After(SECOND_PAUSE));
      var tasks = agent.hear(failure(Kind.TRANSIENT));

      assertThat(tasks)
          .containsExactly(new AgentTask.ReportTurn(agent.lastTurn()), new AgentTask.TakeNext());
      assertThat(agent.lastTurn().result()).contains(new Turn.Result.Failed());
      assertThat(agent.events)
          .filteredOn(AgentEvent.ModelHeard.class::isInstance)
          .hasSize(3)
          .allSatisfy(it ->
              assertThat(((AgentEvent.ModelHeard) it).result().usage()).isEqualTo(Samples.USAGE));
      assertThat(agent.events).last().isInstanceOf(AgentEvent.TurnFailed.class);
    }

    @Test
    void the_retry_is_saved_and_reads_back() {
      fixture
          .given()
          .event(new AgentEvent.Began(INPUT))
          .when()
          .command(new AgentCommand.HearModel(1, failure(Kind.TRANSIENT), List.of()))
          .then()
          .expectEvents(new AgentEvent.ModelHeard(1, failure(Kind.TRANSIENT), List.of()))
          .expectTasks(new AgentTask.AskModel(2))
          .expectState(new AgentState.Thinking(List.of(), 2, 0, Turn.of(INPUT), 1));
    }

    @Test
    void a_permanent_failure_ends_the_turn_at_once() {
      var agent = begun();

      assertThat(agent.hear(failure(Kind.PERMANENT)))
          .containsExactly(new AgentTask.ReportTurn(agent.lastTurn()), new AgentTask.TakeNext());
      assertThat(agent.lastTurn().result()).contains(new Turn.Result.Failed());
      assertThat(agent.events).last().isEqualTo(new AgentEvent.TurnFailed("the vendor is down"));
    }

    @Test
    void tries_start_again_after_a_success() {
      var agent = begun();
      agent.hear(failure(Kind.TRANSIENT));
      agent.hear(failure(Kind.TRANSIENT));
      agent.hear(calls(READ));
      agent.tell(new AgentCommand.Decide(agent.key(0), ApprovalResult.denied("no")));

      assertThat(agent.hear(failure(Kind.TRANSIENT)))
          .containsExactly(new AgentTask.AskModel(agent.state.step()));
      assertThat(agent.thinking().tries()).isEqualTo(1);
    }

    @Test
    void a_response_that_repeats_a_call_id_is_a_failed_call_and_is_tried_again() {
      var twice = calls(READ, new Block.ToolCall(READ.id(), "pay", "{\"secret\":1}"));
      fixture
          .given()
          .event(new AgentEvent.Began(INPUT))
          .when()
          .command(new AgentCommand.HearModel(1, twice, List.of(FIRST, SECOND)))
          .then()
          .expectEvents(new AgentEvent.ModelHeard(1, twice, List.of(FIRST, SECOND)))
          .expectTasks(new AgentTask.AskModel(2))
          .expectState(new AgentState.Thinking(List.of(), 2, 0, Turn.of(INPUT), 1));
      assertThat(AgentRules.repeatsACallId(twice)).isTrue();
      assertThat(AgentRules.repeatsACallId(calls(READ, PAY))).isFalse();
    }

    @Test
    void a_call_id_repeated_every_time_ends_the_turn() {
      var twice = calls(READ, READ);
      var agent = begun();
      agent.hear(twice);
      agent.hear(twice);
      agent.hear(twice);

      assertThat(agent.lastTurn().result()).contains(new Turn.Result.Failed());
      assertThat(agent.lastTurn().exchanges()).isEmpty();
    }
  }

  @Nested
  class The_round_limit {

    private AgentState.Thinking after(int rounds) {
      return new AgentState.Thinking(List.of(), rounds + 1, 0, turnAfter(rounds), 0);
    }

    @Test
    void the_twentieth_round_must_answer() {
      assertThat(AgentRules.mustAnswer(after(18))).isFalse();
      assertThat(AgentRules.mustAnswer(after(19))).isTrue();
    }

    @Test
    void tool_calls_in_the_twentieth_round_end_the_turn_as_failed() {
      var decision =
          rules.decide(
              after(19), new AgentCommand.HearModel(20, calls(PAY), List.of(FIRST)), Instant.EPOCH);
      AgentState state = after(19);
      for (AgentEvent event : decision.events()) {
        state = rules.apply(state, event);
      }

      assertThat(state).isInstanceOf(AgentState.Idle.class);
      var turn = state.history().getLast();
      assertThat(turn.result()).contains(new Turn.Result.Failed());
      assertThat(resultsOf(turn))
          .containsExactly(ToolResult.failed(PAY, "Not done: the turn ended first."));
      assertThat(decision.tasks())
          .extracting(Decision.Planned::task)
          .containsExactly(new AgentTask.ReportTurn(turn), new AgentTask.TakeNext());
    }

    @Test
    void an_answer_that_was_cut_off_ends_the_turn_as_failed() {
      var agent = begun();

      assertThat(agent.hear(truncated()))
          .containsExactly(new AgentTask.ReportTurn(agent.lastTurn()), new AgentTask.TakeNext());
      assertThat(agent.lastTurn().result()).contains(new Turn.Result.Failed());
    }
  }

  @Nested
  class Refusals {

    private Agent refusedOnce() {
      var agent = begun();
      agent.hear(refusal());
      agent.tell(new AgentCommand.Begin(INPUT));
      return agent;
    }

    @Test
    void a_refusal_ends_the_turn_as_refused_and_adds_one_to_the_count() {
      var agent = refusedOnce();
      assertThat(agent.state.refusals()).isEqualTo(1);

      agent.hear(refusal());

      assertThat(agent.state.refusals()).isEqualTo(2);
      assertThat(agent.state.history())
          .hasSize(2)
          .allSatisfy(it -> assertThat(it.result()).contains(new Turn.Result.Refused()));
    }

    @Test
    void an_answer_sets_the_count_to_zero() {
      var agent = refusedOnce();
      agent.hear(answer("yes"));

      assertThat(agent.state.refusals()).isZero();
    }

    @Test
    void tool_calls_set_the_count_to_zero() {
      var agent = refusedOnce();
      agent.hear(calls(READ));

      assertThat(agent.state.refusals()).isZero();
    }

    @Test
    void a_cut_off_answer_sets_the_count_to_zero() {
      var agent = refusedOnce();
      agent.hear(truncated());

      assertThat(agent.state.refusals()).isZero();
    }

    @Test
    void a_failed_call_leaves_the_count_alone() {
      var agent = refusedOnce();
      agent.hear(failure(Kind.PERMANENT));

      assertThat(agent.state.refusals()).isEqualTo(1);
    }
  }

  @Nested
  class Giving_up {

    @Test
    void giving_up_on_the_model_ends_the_turn() {
      var turn = Turn.of(INPUT).ended(new Turn.Result.Failed());

      fixture
          .given()
          .event(new AgentEvent.Began(INPUT))
          .when()
          .command(new AgentCommand.GiveUpOnModel(1, "no answer"))
          .then()
          .expectEvents(new AgentEvent.TurnFailed("no answer"))
          .expectTasks(new AgentTask.ReportTurn(turn), new AgentTask.TakeNext())
          .expectState(new AgentState.Idle(List.of(turn), 1, 0));
    }

    @Test
    void giving_up_on_another_step_is_ignored() {
      fixture
          .given()
          .event(new AgentEvent.Began(INPUT))
          .when()
          .command(new AgentCommand.GiveUpOnModel(2, "no answer"))
          .then()
          .expectIgnored();
    }

    @Test
    void an_abort_ends_the_turn() {
      var agent = askedForTwo();
      agent.tell(approve(SECOND));

      assertThat(agent.tell(new AgentCommand.Abort("unreadable")))
          .containsExactly(new AgentTask.ReportTurn(agent.lastTurn()), new AgentTask.TakeNext());
      assertThat(agent.lastTurn().result()).contains(new Turn.Result.Failed());
      assertThat(resultsOf(agent.lastTurn()))
          .containsExactly(
              ToolResult.failed(READ, "Not done: the turn ended first."),
              ToolResult.failed(PAY, "Nobody knows whether this was done."));
    }

    @Test
    void an_abort_ends_a_turn_that_is_waiting_for_the_model() {
      var agent = begun();
      agent.tell(new AgentCommand.Abort("unreadable"));

      assertThat(agent.state).isInstanceOf(AgentState.Idle.class);
    }

    @Test
    void an_abort_is_ignored_when_idle() {
      fixture.given().when().command(new AgentCommand.Abort("unreadable")).then().expectIgnored();
    }
  }
}
