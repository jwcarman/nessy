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

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;
import org.jwcarman.pawl.Decider;
import org.jwcarman.pawl.Decision;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.InferenceResult.Failure.Kind;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;

/**
 * The rules of an agent: ask the model, get each of its tool calls approved, make them, and ask
 * again, until there is an answer or the turn cannot go on.
 *
 * <p>A tool call is made only after an approval is recorded. Once a call is lost the turn can only
 * end: the calls already being made are awaited, and no other call is approved.
 */
final class AgentRules implements Decider<AgentState, AgentCommand, AgentEvent, AgentTask> {

  /** How many rounds of one turn may ask the model. In the last one it has to answer. */
  static final int MOST_ROUNDS = 20;

  private final List<Duration> retryPauses;

  /**
   * @param retryPauses how long to wait before each new try of a failed model call. A call is tried
   *     once more than there are pauses.
   */
  AgentRules(List<Duration> retryPauses) {
    this.retryPauses = List.copyOf(retryPauses);
  }

  /** Whether the model has to answer now, and may not call a tool. */
  static boolean mustAnswer(AgentState.Thinking state) {
    return state.active().exchanges().size() >= MOST_ROUNDS - 1;
  }

  @Override
  public AgentState initial() {
    return new AgentState.Idle(List.of(), 0, 0);
  }

  @Override
  public Decision<AgentEvent, AgentTask> decide(
      AgentState state, AgentCommand command, Instant now) {
    return switch (state) {
      case AgentState.Idle idle -> whileIdle(idle, command);
      case AgentState.Thinking thinking -> whileThinking(thinking, command);
      case AgentState.Acting acting -> whileActing(acting, command);
    };
  }

  private Decision<AgentEvent, AgentTask> whileIdle(AgentState.Idle state, AgentCommand command) {
    return switch (command) {
      case AgentCommand.Begin(var input) when !input.isEmpty() ->
          carryOn(state, new AgentEvent.Began(input));
      case AgentCommand.Begin _,
          AgentCommand.HearModel _,
          AgentCommand.GiveUpOnModel _,
          AgentCommand.Decide _,
          AgentCommand.Finish _,
          AgentCommand.Lose _,
          AgentCommand.Abort _ ->
          ignore();
    };
  }

  private Decision<AgentEvent, AgentTask> whileThinking(
      AgentState.Thinking state, AgentCommand command) {
    return switch (command) {
      case AgentCommand.HearModel(var step, var result, var keys) when step == state.step() ->
          heard(state, new AgentEvent.ModelHeard(step, result, keys));
      case AgentCommand.GiveUpOnModel(var step, var reason) when step == state.step() ->
          carryOn(state, new AgentEvent.TurnFailed(reason));
      case AgentCommand.Abort(var reason) -> carryOn(state, new AgentEvent.TurnFailed(reason));
      case AgentCommand.Begin _,
          AgentCommand.HearModel _,
          AgentCommand.GiveUpOnModel _,
          AgentCommand.Decide _,
          AgentCommand.Finish _,
          AgentCommand.Lose _ ->
          ignore();
    };
  }

  private Decision<AgentEvent, AgentTask> heard(
      AgentState.Thinking state, AgentEvent.ModelHeard heard) {
    return switch (heard.result()) {
      case InferenceResult.Answer _, InferenceResult.Refusal _ -> carryOn(state, heard);
      case InferenceResult.Truncated _ ->
          carryOn(state, heard, new AgentEvent.TurnFailed("The answer was cut off."));
      case InferenceResult.Failure(var kind, var reason, _) ->
          failed(state, heard, kind != Kind.PERMANENT, reason);
      case InferenceResult.ToolCalls wanted -> {
        if (repeatsACallId(wanted)) {
          yield failed(state, heard, true, "The model used one call id twice.");
        }
        if (!keyedOneToOne(wanted, heard.keys())) {
          yield failed(state, heard, true, "The tool calls could not be told apart.");
        }
        yield mustAnswer(state)
            ? carryOn(
                state,
                heard,
                new AgentEvent.TurnFailed("No answer after " + MOST_ROUNDS + " rounds."))
            : carryOn(state, heard);
      }
    };
  }

  private Decision<AgentEvent, AgentTask> failed(
      AgentState.Thinking state, AgentEvent.ModelHeard heard, boolean mayTryAgain, String reason) {
    if (mayTryAgain && state.tries() < retryPauses.size()) {
      return happened(heard)
          .performAfter(retryPauses.get(state.tries()), new AgentTask.AskModel(state.step() + 1));
    }
    return carryOn(state, heard, new AgentEvent.TurnFailed(reason));
  }

  private Decision<AgentEvent, AgentTask> whileActing(
      AgentState.Acting state, AgentCommand command) {
    return switch (command) {
      // The only way to a CallTool, so nothing is done that was not approved.
      case AgentCommand.Decide(var key, var result) when !holdsALostCall(state.actions()) ->
          find(state, key, Action.Progress.Asked.class)
              .map(action -> {
                var decision = carryOn(state, new AgentEvent.Decided(key, result));
                return result instanceof ApprovalResult.Approved
                    ? decision.perform(new AgentTask.CallTool(key, action.call()))
                    : decision;
              })
              .orElseGet(this::ignore);
      case AgentCommand.Finish(var key, var result)
          when find(state, key, Action.Progress.Running.class).isPresent() ->
          carryOn(state, new AgentEvent.Finished(key, result));
      case AgentCommand.Lose(var key)
          when find(state, key, Action.Progress.Running.class).isPresent() ->
          carryOn(state, new AgentEvent.CallLost(key));
      case AgentCommand.Abort(var reason) -> carryOn(state, new AgentEvent.TurnFailed(reason));
      case AgentCommand.Begin _,
          AgentCommand.HearModel _,
          AgentCommand.GiveUpOnModel _,
          AgentCommand.Decide _,
          AgentCommand.Finish _,
          AgentCommand.Lose _ ->
          ignore();
    };
  }

  private static boolean holdsALostCall(List<Action> actions) {
    return actions.stream().anyMatch(it -> it.progress() instanceof Action.Progress.Lost);
  }

  private static boolean isBeingMade(Action action) {
    return action.progress() instanceof Action.Progress.Running;
  }

  private static Optional<Action> find(
      AgentState.Acting state, IdempotencyKey key, Class<? extends Action.Progress> progress) {
    return state.actions().stream()
        .filter(action -> action.key().equals(key) && progress.isInstance(action.progress()))
        .findFirst();
  }

  /** The events, and the work that follows from where they leave the agent. */
  private Decision<AgentEvent, AgentTask> carryOn(AgentState before, AgentEvent... events) {
    var decision = happened(events[0]);
    var after = apply(before, events[0]);
    for (int i = 1; i < events.length; i++) {
      decision = decision.and(events[i]);
      after = apply(after, events[i]);
    }
    // A lost call ends the turn, once no call is still being made.
    if (after instanceof AgentState.Acting acting
        && holdsALostCall(acting.actions())
        && acting.actions().stream().noneMatch(AgentRules::isBeingMade)) {
      var stopped = new AgentEvent.TurnFailed("Nobody knows whether a tool call was made.");
      decision = decision.and(stopped);
      after = apply(after, stopped);
    }
    return switch (after) {
      case AgentState.Idle idle ->
          decision
              .perform(new AgentTask.ReportTurn(idle.history().getLast()))
              .perform(new AgentTask.TakeNext());
      case AgentState.Thinking thinking ->
          decision.perform(new AgentTask.AskModel(thinking.step()));
      case AgentState.Acting acting ->
          before instanceof AgentState.Thinking
              ? decision.performAll(
                  acting.actions().stream()
                      .map(it -> new AgentTask.SeekApproval(it.key(), it.call()))
                      .toList())
              : decision;
    };
  }

  @Override
  public AgentState apply(AgentState state, AgentEvent event) {
    return switch (event) {
      case AgentEvent.Began(var input) ->
          new AgentState.Thinking(
              state.history(), state.step() + 1, state.refusals(), Turn.of(input), 0);
      case AgentEvent.ModelHeard heard -> modelHeard((AgentState.Thinking) state, heard);
      case AgentEvent.Decided(var key, var result) ->
          progressed(
              (AgentState.Acting) state,
              key,
              call ->
                  switch (result) {
                    case ApprovalResult.Approved _ -> new Action.Progress.Running();
                    case ApprovalResult.Denied(var reason, _) ->
                        new Action.Progress.Over(ToolResult.failed(call, "Not done: " + reason));
                  });
      case AgentEvent.Finished(var key, var result) ->
          progressed(
              (AgentState.Acting) state,
              key,
              // Filed under the call it was reported for, whatever id it came with.
              call ->
                  new Action.Progress.Over(
                      new ToolResult(call.id(), result.content(), result.failed())));
      case AgentEvent.CallLost(var key) ->
          progressed((AgentState.Acting) state, key, _ -> new Action.Progress.Lost());
      case AgentEvent.TurnFailed _ -> failedTurn(state);
    };
  }

  private static AgentState modelHeard(AgentState.Thinking state, AgentEvent.ModelHeard heard) {
    return switch (heard.result()) {
      case InferenceResult.Answer(var content, _) ->
          over(state, state.active().ended(new Turn.Result.Answered(content)), 0);
      case InferenceResult.Refusal _ ->
          over(state, state.active().ended(new Turn.Result.Refused()), state.refusals() + 1);
      // What becomes of the turn is the next event's to say.
      case InferenceResult.Truncated _ ->
          new AgentState.Thinking(state.history(), state.step(), 0, state.active(), state.tries());
      case InferenceResult.Failure _ -> anotherTry(state);
      case InferenceResult.ToolCalls wanted ->
          repeatsACallId(wanted) || !keyedOneToOne(wanted, heard.keys())
              ? anotherTry(state)
              : acting(state, wanted, heard.keys());
    };
  }

  private static AgentState anotherTry(AgentState.Thinking state) {
    return new AgentState.Thinking(
        state.history(), state.step() + 1, state.refusals(), state.active(), state.tries() + 1);
  }

  private static AgentState acting(
      AgentState.Thinking state, InferenceResult.ToolCalls wanted, List<IdempotencyKey> keys) {
    var calls = wanted.calls();
    List<Action> actions = new ArrayList<>(calls.size());
    for (int i = 0; i < calls.size(); i++) {
      actions.add(new Action(keys.get(i), calls.get(i), new Action.Progress.Asked()));
    }
    return new AgentState.Acting(
        state.history(), state.step(), 0, state.active(), wanted.content(), actions);
  }

  /** Every vendor needs each call of one response to have its own id. */
  static boolean repeatsACallId(InferenceResult.ToolCalls wanted) {
    return wanted.calls().stream().map(Block.ToolCall::id).distinct().count()
        < wanted.calls().size();
  }

  /** A result is filed under its call's key, so each call needs one of its own. */
  private static boolean keyedOneToOne(
      InferenceResult.ToolCalls wanted, List<IdempotencyKey> keys) {
    return keys.size() == wanted.calls().size() && keys.stream().distinct().count() == keys.size();
  }

  /** Once every call has a result, the model is asked again. */
  private static AgentState progressed(
      AgentState.Acting state, IdempotencyKey key, Function<Block.ToolCall, Action.Progress> next) {
    var actions =
        state.actions().stream()
            .map(it -> it.key().equals(key) ? it.now(next.apply(it.call())) : it)
            .toList();
    var now =
        new AgentState.Acting(
            state.history(),
            state.step(),
            state.refusals(),
            state.active(),
            state.request(),
            actions);
    return actions.stream().allMatch(it -> it.progress() instanceof Action.Progress.Over)
        ? new AgentState.Thinking(
            now.history(), now.step() + 1, now.refusals(), withResults(now), 0)
        : now;
  }

  private static Turn withResults(AgentState.Acting state) {
    return state
        .active()
        .with(
            new Exchange(
                state.request(), state.actions().stream().map(Action::result).toList(), List.of()));
  }

  private static AgentState failedTurn(AgentState state) {
    Turn turn =
        switch (state) {
          case AgentState.Thinking thinking -> thinking.active();
          case AgentState.Acting acting -> withResults(acting);
          case AgentState.Idle _ -> throw new IllegalStateException("no turn is under way");
        };
    return over(state, turn.ended(new Turn.Result.Failed()), state.refusals());
  }

  private static AgentState over(AgentState state, Turn turn, int refusals) {
    return new AgentState.Idle(
        Stream.concat(state.history().stream(), Stream.of(turn)).toList(), state.step(), refusals);
  }
}
