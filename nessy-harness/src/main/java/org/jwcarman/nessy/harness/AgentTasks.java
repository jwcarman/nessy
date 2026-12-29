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

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import org.jwcarman.pawl.AbandonedTask;
import org.jwcarman.pawl.TaskContext;
import org.jwcarman.pawl.TaskHandler;
import org.jwcarman.pawl.TaskOutcome;
import org.jwcarman.pawl.TaskPolicy;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.ToolChoice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Does what an agent's rules ask of the outside world: asks the model and the approvers, makes tool
 * calls, and reports turns. Nothing it logs holds arguments, content or results.
 */
final class AgentTasks implements TaskHandler<AgentTask, AgentCommand> {

  private static final Logger LOG = LoggerFactory.getLogger(AgentTasks.class);

  private static final int TRIES = 3;
  private static final int AS_LONG_AS_IT_TAKES = 100_000;

  private final AgentType type;
  private final TellHarnessConfig<?> config;
  private final Bindings bindings;
  private final Timing timing;
  private final Function<AgentId, AgentState> states;
  private final Consumer<AgentId> takeNext;

  AgentTasks(
      AgentType type,
      TellHarnessConfig<?> config,
      Bindings bindings,
      Timing timing,
      Function<AgentId, AgentState> states,
      Consumer<AgentId> takeNext) {
    this.type = type;
    this.config = config;
    this.bindings = bindings;
    this.timing = timing;
    this.states = states;
    this.takeNext = takeNext;
  }

  @Override
  public TaskPolicy policyFor(AgentTask task) {
    return switch (task) {
      case AgentTask.AskModel _ -> TaskPolicy.retrying(TRIES).attemptTimeout(timing.attempt());
      case AgentTask.SeekApproval _ ->
          TaskPolicy.retrying(TRIES)
              .attemptTimeout(timing.attempt())
              .totalTimeout(timing.approvalPatience());
      case AgentTask.CallTool(_, var call) ->
          bindings
              .find(call.tool())
              .flatMap(Binding::policy)
              .orElseGet(() -> TaskPolicy.once(timing.attempt()));
      case AgentTask.ReportTurn _, AgentTask.TakeNext _ ->
          TaskPolicy.retrying(AS_LONG_AS_IT_TAKES).attemptTimeout(timing.attempt());
    };
  }

  @Override
  public TaskOutcome<AgentCommand> perform(AgentTask task, TaskContext context) {
    var agentId = agent(context);
    return switch (task) {
      case AgentTask.AskModel(var step) -> askModel(agentId, step);
      case AgentTask.SeekApproval(var key, var call) -> seekApproval(agentId, key, call, context);
      // What is thrown, a missing result included, is Pawl's to deal with.
      case AgentTask.CallTool(var key, var call) ->
          TaskOutcome.tell(
              new AgentCommand.Finish(
                  key, Objects.requireNonNull(bindings.call(call), "a tool must return a result")));
      case AgentTask.ReportTurn(var turn) -> {
        config.whenTurnEnds.accept(agentId, turn);
        yield TaskOutcome.done();
      }
      case AgentTask.TakeNext() -> {
        takeNext.accept(agentId);
        yield TaskOutcome.done();
      }
    };
  }

  @Override
  public Optional<AgentCommand> onAbandoned(
      AbandonedTask<AgentTask> abandoned, TaskContext context) {
    var agentId = agent(context);
    return switch (abandoned) {
      case AbandonedTask.Known<AgentTask> known ->
          switch (known.task()) {
            case AgentTask.AskModel(var step) -> {
              var reason = "The model gave no answer.";
              warn(agentId, reason + " " + why(abandoned));
              yield Optional.of(new AgentCommand.GiveUpOnModel(step, reason));
            }
            // It is left waiting after an answer has come, so this is often ignored.
            case AgentTask.SeekApproval(var key, _) ->
                Optional.of(
                    new AgentCommand.Decide(key, ApprovalResult.denied("Nobody approved it.")));
            case AgentTask.CallTool(var key, var call) -> {
              LOG.warn(
                  "{}/{}: nobody knows whether a call to {} was made: {}",
                  type.value(),
                  agentId,
                  call.tool(),
                  why(abandoned));
              yield Optional.of(new AgentCommand.Lose(key));
            }
            case AgentTask.ReportTurn _ -> {
              LOG.error(
                  "{}/{}: gave up telling the callback that a turn is over: {}",
                  type.value(),
                  agentId,
                  why(abandoned));
              yield Optional.empty();
            }
            case AgentTask.TakeNext() -> {
              LOG.error(
                  "{}/{}: gave up starting the next input; the next one told will try again: {}",
                  type.value(),
                  agentId,
                  why(abandoned));
              yield Optional.empty();
            }
          };
      case AbandonedTask.Unreadable<AgentTask> _ -> {
        var reason = "A task could not be read.";
        warn(agentId, reason);
        yield Optional.of(new AgentCommand.Abort(reason));
      }
    };
  }

  private TaskOutcome<AgentCommand> askModel(AgentId agentId, int step) {
    if (!(states.apply(agentId) instanceof AgentState.Thinking thinking)
        || thinking.step() != step) {
      return TaskOutcome.done();
    }
    var shown =
        new InferenceContext(
            config.instructions,
            bindings.descriptors(),
            List.of(),
            thinking.history(),
            List.of(),
            List.of(),
            thinking.active());
    var options =
        AgentRules.mustAnswer(thinking)
            ? config.options.withToolChoice(ToolChoice.ANSWER)
            : config.options;
    var result = config.provider.infer(shown, options);
    List<IdempotencyKey> keys = List.of();
    switch (result) {
      case InferenceResult.ToolCalls wanted -> {
        if (AgentRules.repeatsACallId(wanted)) {
          LOG.error("{}/{}: the model used one call id twice", type.value(), agentId);
        } else if (AgentRules.mustAnswer(thinking)) {
          warn(agentId, "No answer after " + AgentRules.MOST_ROUNDS + " rounds.");
        }
        // One for each call by its place, because ids can repeat.
        keys =
            Stream.generate(() -> new IdempotencyKey(UUID.randomUUID()))
                .limit(wanted.calls().size())
                .toList();
      }
      case InferenceResult.Failure failure ->
          warn(agentId, "The model call failed: " + failure.reason());
      case InferenceResult.Refusal refusal ->
          warn(agentId, "The model refused: " + refusal.reason());
      case InferenceResult.Truncated _ -> warn(agentId, "The answer was cut off.");
      case InferenceResult.Answer _ -> {
        // Nothing to say of it.
      }
    }
    return TaskOutcome.tell(new AgentCommand.HearModel(step, result, keys));
  }

  private TaskOutcome<AgentCommand> seekApproval(
      AgentId agentId, IdempotencyKey key, Block.ToolCall call, TaskContext context) {
    if (!isAsked(states.apply(agentId), key)) {
      return TaskOutcome.done();
    }
    var binding = bindings.find(call.tool());
    if (binding.isEmpty()) {
      return decide(key, ApprovalResult.denied("There is no tool called " + call.tool() + "."));
    }
    var request = new ApprovalRequest(type, agentId, key, call, context.deadline());
    return switch (binding.get().approver().approve(request)) {
      case Awaited.Ready<ApprovalResult>(var result) -> decide(key, result);
      case Awaited.Deferred<ApprovalResult>() -> TaskOutcome.awaitReply();
    };
  }

  private static TaskOutcome<AgentCommand> decide(IdempotencyKey key, ApprovalResult result) {
    return TaskOutcome.tell(new AgentCommand.Decide(key, result));
  }

  private static boolean isAsked(AgentState state, IdempotencyKey key) {
    return state instanceof AgentState.Acting acting
        && acting.actions().stream()
            .anyMatch(action ->
                action.key().equals(key) && action.progress() instanceof Action.Progress.Asked);
  }

  private void warn(AgentId agentId, String reason) {
    LOG.warn("{}/{}: {}", type.value(), agentId, reason);
  }

  /** What may be logged of why a task was given up on: a failure's message may quote data. */
  private static String why(AbandonedTask<AgentTask> abandoned) {
    return switch (abandoned) {
      case AbandonedTask.Failed<AgentTask>(_, var cause) ->
          "It failed with " + cause.getClass().getName() + ".";
      case AbandonedTask.Lost<AgentTask> _ -> "It never came back.";
      case AbandonedTask.Expired<AgentTask> _ -> "It ran out of time.";
      case AbandonedTask.Unreadable<AgentTask> _ -> "It could not be read.";
    };
  }

  private static AgentId agent(TaskContext context) {
    return new AgentId(UUID.fromString(context.instanceId()));
  }
}
