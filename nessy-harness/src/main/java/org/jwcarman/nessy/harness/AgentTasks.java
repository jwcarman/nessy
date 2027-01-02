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
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.CallFailure;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.Truncator;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.api.tool.ToolConfig;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.nessy.backend.effect.AgentEffect;
import org.jwcarman.nessy.backend.effect.FailedAttempt;
import org.jwcarman.nessy.backend.event.ActionRequest;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest;
import org.jwcarman.nessy.engine.agent.OutstandingAction;
import org.jwcarman.nessy.engine.core.AgentCommand;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.nessy.inference.Failure;
import org.jwcarman.pawl.AbandonedTask;
import org.jwcarman.pawl.Recorded;
import org.jwcarman.pawl.TaskContext;
import org.jwcarman.pawl.TaskHandler;
import org.jwcarman.pawl.TaskOutcome;
import org.jwcarman.pawl.TaskPolicy;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceNarrator;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.ToolChoice;
import org.jwcarman.varve.ToolResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Does what an agent's core asks of the outside world: asks the model and the approvers, makes tool
 * calls, reports turns, delivers outcomes and tells the listeners. Nothing it logs at INFO or above
 * holds arguments, content, results or a vendor's words.
 */
final class AgentTasks implements TaskHandler<AgentTask, AgentCommand> {

  private static final Logger LOG = LoggerFactory.getLogger(AgentTasks.class);

  private static final int TRIES = 3;
  private static final int AS_OFTEN_AS_IT_TAKES = 100_000;
  private static final Duration AS_LONG_AS_IT_TAKES = Duration.ofDays(365);

  private static final String NO_ANSWER = "The model gave no answer.";
  private static final String UNREADABLE = "A task could not be read.";
  private static final String UNAPPROVED = "Nobody approved it.";
  private static final String UNKNOWN =
      "Nobody knows whether this was done. It may have been. Check before trying it again.";
  private static final String NO_MESSAGE = "The tool failed and gave no message.";
  static final String NO_SUBAGENT_ANSWER = "The other agent gave no answer in time.";
  private static final String NOT_ASKED = "The other agent could not be asked.";
  private static final String BAD_ARGUMENTS = "The arguments did not fit: ";
  private static final String NOT_RUN = "The tool could not be run. Nothing was done.";

  private final AgentType type;
  private final BuilderSteps.Chosen<?, ?> config;
  private final Bindings<?> bindings;
  private final Timing timing;
  private final Function<AgentId, AgentState> states;
  private final Function<AgentId, List<Recorded<AgentEvent>>> history;
  private final Contents contents;
  private final Transcript transcript;
  private final CallRecords records;
  private final Past past;
  private final ApprovalTasks approvals;
  private final Consumer<AgentId> takeNext;
  private final Agents.Completion completion;
  private final AgentKnowledge<?, ?> knowledge;
  private final ShownContext shownContext;
  private final ActionLines actionLines;
  private final SubagentCalls subagents;
  private final Audience audience;
  private final Consumer<AgentId> turnEnded;
  private final BiConsumer<AgentId, TurnId> deliverOutcome;

  AgentTasks(
      AgentType type,
      BuilderSteps.Chosen<?, ?> config,
      Bindings<?> bindings,
      Timing timing,
      Tables tables,
      AgentKnowledge<?, ?> knowledge,
      SubagentCalls subagents,
      Agents agents,
      Audience audience,
      TransactionTemplate transactions) {
    this.type = type;
    this.config = config;
    this.bindings = bindings;
    this.timing = timing;
    this.states = agents.states();
    this.history = agents.history();
    this.audience = audience;
    this.contents = tables.contents();
    this.transcript = new Transcript(contents);
    this.records = new CallRecords(contents, transcript, transactions);
    this.past =
        new Past(
            type,
            config.shared.chosenHistory(),
            Optional.ofNullable(config.shared.summaries),
            transcript,
            records,
            Objects.requireNonNull(transactions.getTransactionManager()));
    this.approvals = tables.approvals();
    this.takeNext = agents.takeNext();
    this.turnEnded = agents.turnEnded();
    this.deliverOutcome = agents.deliverOutcome();
    this.completion = agents.complete();
    this.knowledge = knowledge;
    this.subagents = subagents;
    this.shownContext = new ShownContext(config.instructions, bindings.descriptors(), knowledge);
    this.actionLines = new ActionLines(type, bindings);
  }

  @Override
  public TaskPolicy policyFor(AgentTask task) {
    return switch (task) {
      case AgentTask.Perform(var effect) -> policyFor(effect);
      case AgentTask.ReportTurn _,
          AgentTask.TakeNext _,
          AgentTask.DeliverOutcome _,
          AgentTask.AfterTurn _ ->
          untilDone(timing);
    };
  }

  /** For work that must be done in the end, and is safe to do again. */
  static TaskPolicy untilDone(Timing timing) {
    return TaskPolicy.retrying(AS_OFTEN_AS_IT_TAKES)
        .attemptTimeout(timing.attempt())
        .totalTimeout(AS_LONG_AS_IT_TAKES);
  }

  private TaskPolicy policyFor(AgentEffect effect) {
    return switch (effect) {
      // For crashes only: whether a call that failed is made again is for the core to say.
      case AgentEffect.Infer _ -> TaskPolicy.retrying(TRIES).attemptTimeout(timing.attempt());
      case AgentEffect.Approve _ ->
          TaskPolicy.retrying(TRIES)
              .attemptTimeout(timing.attempt())
              .totalTimeout(timing.approvalPatience());
      case AgentEffect.CallTool call -> callPolicy(call.toolName().value());
    };
  }

  /**
   * A call to another agent is safe to repeat, since it asks once. It waits as long as an approval
   * may, whatever a policy given for it says of that.
   */
  private TaskPolicy callPolicy(String tool) {
    var chosen = bindings.find(tool).flatMap(Binding::policy);
    return subagents.find(tool).isPresent()
        ? chosen
            .orElseGet(() -> TaskPolicy.retrying(TRIES).attemptTimeout(timing.attempt()))
            .totalTimeout(timing.approvalPatience())
        : chosen.orElseGet(() -> TaskPolicy.once(timing.attempt()));
  }

  /**
   * What is thrown here Pawl logs, causes and all, and a message may quote an input, arguments or a
   * result, or a recipient. So only the kind of failure and where it happened goes on, and for a
   * record that cannot be read, what {@link RecordFamily.UnreadableRecord} says of it. At DEBUG, a
   * model call, an approval and a tool call are logged with their messages and causes. The rest are
   * logged as they go on, since their failures could quote a recipient or an input, and so is a
   * call to a subagent, whose question is its input.
   */
  @Override
  public TaskOutcome<AgentCommand> perform(AgentTask task, TaskContext context) {
    var agentId = agent(context);
    try {
      return attempt(agentId, task, context);
    } catch (Exception e) {
      var unquoted = e instanceof Unquoted already ? already : new Unquoted(e);
      LOG.debug(
          "{}/{}: an attempt failed",
          type.value(),
          agentId.value(),
          mayBeLogged(task) ? e : unquoted);
      throw unquoted;
    }
  }

  /** Whether a failure of this task may be logged with what it says. */
  private boolean mayBeLogged(AgentTask task) {
    return task instanceof AgentTask.Perform(var effect)
        && !(effect instanceof AgentEffect.CallTool call
            && subagents.find(call.toolName().value()).isPresent());
  }

  private TaskOutcome<AgentCommand> attempt(AgentId agentId, AgentTask task, TaskContext context) {
    return switch (task) {
      case AgentTask.Perform(var effect) -> {
        var patience = patience(effect, context);
        yield switch (effect) {
          case AgentEffect.Infer infer -> infer(agentId, infer, context, patience);
          case AgentEffect.Approve approve -> approve(agentId, approve, context, patience);
          case AgentEffect.CallTool call -> call(agentId, call, context, patience);
        };
      }
      case AgentTask.ReportTurn(var turn) -> {
        config.whenTurnEnds.accept(agentId, transcript.turn(agentId, turn, events(agentId)));
        yield TaskOutcome.done();
      }
      case AgentTask.TakeNext() -> {
        takeNext.accept(agentId);
        yield TaskOutcome.done();
      }
      case AgentTask.DeliverOutcome(var turn) -> {
        // Before the delivery, while a parent's call still waits for a subagent: so the end is
        // heard within the call. A delivery made again does not tell it again.
        if (context.attempt() == 1) {
          audience.voice(agentId).tell(new TurnEvent.TurnEnded(turn));
        }
        deliverOutcome.accept(agentId, turn);
        yield TaskOutcome.done();
      }
      case AgentTask.AfterTurn() -> {
        turnEnded.accept(agentId);
        yield TaskOutcome.done();
      }
    };
  }

  /** For as long as this attempt has, which its policy and the task's deadline say. */
  private Patience patience(AgentEffect effect, TaskContext context) {
    var ends = Instant.now().plus(policyFor(effect).attemptTimeout());
    return new Patience(
        timing.retryPauses(), ends.isBefore(context.deadline()) ? ends : context.deadline());
  }

  private List<AgentEvent> events(AgentId agentId) {
    return history.apply(agentId).stream().map(Recorded::event).toList();
  }

  /** Tells that a call is over, if anybody listens. */
  private void tellCompleted(
      AgentId agentId, TurnId turn, CallId callId, ToolName toolName, boolean failed) {
    audience.tellAfterCommit(
        agentId, () -> new TurnEvent.ToolCallCompleted(turn, callId, toolName, failed));
  }

  @Override
  public Optional<AgentCommand> onAbandoned(
      AbandonedTask<AgentTask> abandoned, TaskContext context) {
    var agentId = agent(context);
    var command = whatBecomesOf(agentId, abandoned, context);
    var unread = abandoned instanceof AbandonedTask.Unreadable<AgentTask>;
    command.ifPresent(becomes -> tellGivenUp(agentId, becomes, unread));
    return command;
  }

  /**
   * Tells what giving up on a task ends: a call, which then has no result, or a turn whose start
   * nothing has told, because the task of its first model call could not be read and so was never
   * attempted. A task that could be read told the start at its first attempt. Read before the
   * command is applied.
   */
  private void tellGivenUp(AgentId agentId, AgentCommand command, boolean unread) {
    if (!audience.listening()) {
      return;
    }
    if (command instanceof AgentCommand.CompleteToolCall done
        && states.apply(agentId) instanceof AgentState.AwaitingActions awaiting
        && awaiting.outstanding().get(done.callId()) instanceof OutstandingAction call) {
      tellCompleted(agentId, done.turn(), done.callId(), call.toolName(), true);
    } else if (unread
        && command instanceof AgentCommand.CompleteInference done
        && isBeforeItsFirstModelCall(done.turn(), TurnEvents.split(events(agentId)))) {
      audience.voice(agentId).tell(new TurnEvent.TurnStarted(done.turn()));
    }
  }

  /** Whether nothing is saved of a turn but its start, as until its first model call is over. */
  private static boolean isBeforeItsFirstModelCall(TurnId turn, List<TurnEvents> turns) {
    return turns.stream().anyMatch(each -> each.id().equals(turn) && each.events().size() == 1);
  }

  private Optional<AgentCommand> whatBecomesOf(
      AgentId agentId, AbandonedTask<AgentTask> abandoned, TaskContext context) {
    return switch (abandoned) {
      case AbandonedTask.Known<AgentTask> known ->
          switch (known.task()) {
            case AgentTask.Perform(var effect) -> givenUp(agentId, effect, abandoned);
            case AgentTask.ReportTurn _ -> {
              LOG.error(
                  "{}/{}: gave up telling the callback that a turn is over: {}",
                  type.value(),
                  agentId.value(),
                  why(abandoned));
              yield Optional.empty();
            }
            case AgentTask.TakeNext() -> {
              LOG.error(
                  "{}/{}: gave up starting the next input; the next one told will try again: {}",
                  type.value(),
                  agentId.value(),
                  why(abandoned));
              yield Optional.empty();
            }
            case AgentTask.AfterTurn() -> {
              LOG.error(
                  "{}/{}: gave up saying that a turn is over, for the work after it; the next one's"
                      + " end will say so: {}",
                  type.value(),
                  agentId.value(),
                  why(abandoned));
              yield Optional.empty();
            }
            case AgentTask.DeliverOutcome _ -> {
              LOG.error(
                  "{}/{}: gave up delivering the outcome of a turn; its row is kept: {}",
                  type.value(),
                  agentId.value(),
                  why(abandoned));
              yield Optional.empty();
            }
          };
      case AbandonedTask.Unreadable<AgentTask> _ -> unreadable(agentId, context.taskId());
    };
  }

  private Optional<AgentCommand> givenUp(
      AgentId agentId, AgentEffect effect, AbandonedTask<AgentTask> abandoned) {
    return switch (effect) {
      case AgentEffect.Infer infer -> {
        LOG.warn("{}/{}: {} {}", type.value(), agentId.value(), NO_ANSWER, why(abandoned));
        yield Optional.of(failedTurn(infer.turn(), NO_ANSWER));
      }
      case AgentEffect.Approve approve -> {
        LOG.warn(
            "{}/{}: gave up asking about a call to {}: {}",
            type.value(),
            agentId.value(),
            approve.toolName().value(),
            why(abandoned));
        yield Optional.of(
            notApproved(
                agentId,
                approve.turn(),
                approve.requestSeq(),
                approve.callId(),
                approve.idempotencyKey()));
      }
      case AgentEffect.CallTool call -> {
        var tool = call.toolName().value();
        var isAgent = subagents.find(tool).isPresent();
        // Also for a tool that is gone, which may have been another agent.
        var asked =
            (isAgent || bindings.find(tool).isEmpty()) && subagents.remove(call.idempotencyKey());
        yield isAgent
            ? unanswered(agentId, call, abandoned, asked)
            : unfinished(agentId, call, abandoned);
      }
    };
  }

  /**
   * The other agent could not be asked if every attempt threw and none of them saved the question.
   * Otherwise no answer came in the time there was.
   *
   * @param asked whether the question had been saved
   */
  private Optional<AgentCommand> unanswered(
      AgentId agentId,
      AgentEffect.CallTool call,
      AbandonedTask<AgentTask> abandoned,
      boolean asked) {
    if (!isDue(
        agentId, call.turn(), call.requestSeq(), call.callId(), OutstandingAction.Phase.RUNNING)) {
      return Optional.empty();
    }
    LOG.warn(
        "{}/{}: gave up on the answer to a call to {}: {}",
        type.value(),
        agentId.value(),
        call.toolName().value(),
        why(abandoned));
    var notAsked = !asked && abandoned instanceof AbandonedTask.Failed<AgentTask>;
    return Optional.of(
        failedCall(
            call.turn(),
            call.requestSeq(),
            call.callId(),
            notAsked ? CallFailure.FAILED : CallFailure.PAST_DEADLINE,
            notAsked ? NOT_ASKED : NO_SUBAGENT_ANSWER));
  }

  /**
   * A result is saved before its task is done, so a task that is given up on may have nothing left
   * to say.
   */
  private Optional<AgentCommand> unfinished(
      AgentId agentId, AgentEffect.CallTool call, AbandonedTask<AgentTask> abandoned) {
    if (!isDue(
        agentId, call.turn(), call.requestSeq(), call.callId(), OutstandingAction.Phase.RUNNING)) {
      LOG.debug(
          "{}/{}: gave up on a call to {} whose result was already saved",
          type.value(),
          agentId.value(),
          call.toolName());
      return Optional.empty();
    }
    LOG.warn(
        "{}/{}: nobody knows whether a call to {} was made: {}",
        type.value(),
        agentId.value(),
        call.toolName(),
        why(abandoned));
    var kind =
        abandoned instanceof AbandonedTask.Failed<AgentTask>
            ? CallFailure.FAILED
            : CallFailure.PAST_DEADLINE;
    return Optional.of(failedCall(call.turn(), call.requestSeq(), call.callId(), kind, UNKNOWN));
  }

  /**
   * Nobody knows what the task was, unless it was asking for an approval: then its call is failed.
   * Otherwise, where the agent can only be waiting on one thing, that is ended. An unreadable task
   * of a tool call leaves its turn open when other calls are outstanding too, because there is no
   * telling which call was its own.
   *
   * <p>It may also belong to a call whose result is already saved, if the process stopped between
   * that commit and the end of the task. What is ended here may then be something that was well.
   */
  private Optional<AgentCommand> unreadable(AgentId agentId, String taskId) {
    var state = states.apply(agentId);
    LOG.error("{}/{}: {}", type.value(), agentId.value(), UNREADABLE);
    if (state instanceof AgentState.Inferring inferring) {
      return Optional.of(failedTurn(inferring.turn(), UNREADABLE));
    }
    if (!(state instanceof AgentState.AwaitingActions awaiting)) {
      return Optional.empty();
    }
    var asking = approvals.askedBy(agentId, taskId);
    if (asking.isPresent()) {
      return unapproved(agentId, awaiting, asking.get());
    }
    var waiting = subagents.heldBy(agentId, taskId);
    if (waiting.isPresent()) {
      return unanswered(agentId, awaiting, waiting.get());
    }
    if (awaiting.outstanding().size() == 1) {
      var only = awaiting.outstanding().keySet().iterator().next();
      return Optional.of(
          failedCall(awaiting.turn(), awaiting.requestSeq(), only, CallFailure.FAILED, UNKNOWN));
    }
    return Optional.empty();
  }

  private Optional<AgentCommand> unapproved(
      AgentId agentId, AgentState.AwaitingActions awaiting, IdempotencyKey key) {
    Optional<AgentCommand> command =
        awaiting.outstanding().values().stream()
            .filter(action -> action.idempotencyKey().equals(key))
            .filter(action -> action.phase() == OutstandingAction.Phase.AWAITING_APPROVAL)
            .findFirst()
            .map(action ->
                notApproved(agentId, awaiting.turn(), awaiting.requestSeq(), action.callId(), key));
    // Also when the call is decided already, and there is nothing to say.
    approvals.remove(agentId, key);
    return command;
  }

  private Optional<AgentCommand> unanswered(
      AgentId agentId, AgentState.AwaitingActions awaiting, IdempotencyKey key) {
    subagents.remove(key);
    return awaiting.outstanding().values().stream()
        .filter(action -> action.idempotencyKey().equals(key))
        .filter(action -> action.phase() == OutstandingAction.Phase.RUNNING)
        .findFirst()
        .map(action ->
            failedCall(
                awaiting.turn(),
                awaiting.requestSeq(),
                action.callId(),
                CallFailure.PAST_DEADLINE,
                NO_SUBAGENT_ANSWER));
  }

  /**
   * The evidence that was saved for a call, empty if none was or if it can never be read: the call
   * is to end either way.
   */
  private ObjectNode evidenceOf(AgentId agentId, IdempotencyKey key) {
    try {
      return approvals
          .find(agentId, key)
          .map(ApprovalTasks.Asking::evidence)
          .orElseGet(JsonNodeFactory.instance::objectNode);
    } catch (RuntimeException e) {
      if (Failures.mayPass(e)) {
        throw e;
      }
      LOG.error(
          "{}/{}: the evidence of a call cannot be read, so it ends without it ({})",
          type.value(),
          agentId.value(),
          e.getClass().getName());
      return JsonNodeFactory.instance.objectNode();
    }
  }

  /** The approver could not be asked, nobody answered it, or there was nothing to ask it. */
  private AgentCommand notApproved(
      AgentId agentId, TurnId turn, Seq requestSeq, CallId callId, IdempotencyKey key) {
    var evidence = evidenceOf(agentId, key);
    approvals.remove(agentId, key);
    return new AgentCommand.CompleteToolCall(
        turn,
        requestSeq,
        callId,
        new AgentCommand.ToolOutcome.Failed(CallFailure.NOT_AUTHORISED, UNAPPROVED, evidence));
  }

  /** What a model call needs, all read and recorded before the model is asked. */
  private record Shown(
      InferenceContext shown,
      InferenceOptions options,
      Optional<InferenceRequestManifest> record) {}

  private TaskOutcome<AgentCommand> infer(
      AgentId agentId, AgentEffect.Infer effect, TaskContext context, Patience patience) {
    if (!(patience.get(() -> states.apply(agentId)) instanceof AgentState.Inferring inferring)
        || !inferring.turn().equals(effect.turn())) {
      return TaskOutcome.done();
    }
    var turn = effect.turn();
    var events = patience.get(() -> events(agentId));
    var turns = TurnEvents.split(events);
    var voice = audience.voice(agentId);
    // Before anything that can fail, so that a turn that is given up on has told its start.
    if (context.attempt() == 1 && isBeforeItsFirstModelCall(turn, turns)) {
      voice.tell(new TurnEvent.TurnStarted(turn));
    }
    var asking = patience.get(() -> shownFor(agentId, effect, events, turns));
    var shown = asking.shown();
    var options = asking.options();
    var record = asking.record();
    voice.tell(new TurnEvent.ModelCalled(turn));
    // Always with a narrator, so that whether anybody listens never changes how the model is asked.
    var result = config.shared.provider.infer(shown, options, narratorFor(voice, turn));
    var spent = usage(result);
    return TaskOutcome.tell(
        switch (result) {
          case InferenceResult.Answer answer ->
              completed(
                  turn,
                  patience.get(() -> answered(agentId, answer.content(), false, spent, record)));
          case InferenceResult.Truncated cut -> {
            LOG.warn("{}/{}: The answer was cut off.", type.value(), agentId.value());
            yield completed(
                turn, patience.get(() -> answered(agentId, cut.content(), true, spent, record)));
          }
          case InferenceResult.Refusal refusal -> {
            LOG.warn("{}/{}: The model refused.", type.value(), agentId.value());
            yield completed(
                turn, new AgentCommand.InferenceOutcome.Refused(refusal.reason(), spent, record));
          }
          case InferenceResult.Failure failure -> {
            LOG.warn(
                "{}/{}: the model call failed: {}", type.value(), agentId.value(), failure.kind());
            LOG.debug(
                "{}/{}: the model call failed: {}",
                type.value(),
                agentId.value(),
                failure.reason());
            yield failed(effect, events, failureOf(failure), spent, record);
          }
          case InferenceResult.ToolCalls wanted -> {
            if (repeatsACallId(wanted)) {
              LOG.error("{}/{}: the model used one call id twice", type.value(), agentId.value());
              yield failed(
                  effect,
                  events,
                  new Failure.Unknown("the model's response repeated a call id"),
                  spent,
                  record);
            }
            wanted
                .calls()
                .forEach(call ->
                    voice.tell(
                        new TurnEvent.ToolCallRequested(
                            turn, CallId.of(call.id()), ToolName.of(call.tool()))));
            var request = patience.get(() -> contents.put(agentId, wanted.content()));
            yield completed(turn, requested(agentId, wanted, request, spent, record));
          }
        });
  }

  private Shown shownFor(
      AgentId agentId, AgentEffect.Infer effect, List<AgentEvent> events, List<TurnEvents> turns) {
    var turn = effect.turn();
    var shownPast = past.of(agentId, turn, turns);
    var underWay = turns.stream().filter(each -> each.id().equals(turn)).toList();
    var active = transcript.read(agentId, underWay).get(turn);
    var shown = shownContext.of(agentId, turn, events, shownPast, active);
    var options =
        effect.answerOnly()
            ? config.shared.options.withToolChoice(ToolChoice.ANSWER)
            : config.shared.options;
    // Before the model is asked, so that nothing is spent on a call that cannot be recorded.
    return new Shown(
        shown, options, Optional.of(records.write(agentId, shown, options, shownPast, turns)));
  }

  private static InferenceNarrator narratorFor(Audience.Voice voice, TurnId turn) {
    return new InferenceNarrator() {
      @Override
      public void text(String delta) {
        voice.tell(new TurnEvent.TextDelta(turn, delta));
      }

      @Override
      public void thinking(String delta) {
        voice.tell(new TurnEvent.ThinkingDelta(turn, delta));
      }
    };
  }

  private AgentCommand.InferenceOutcome answered(
      AgentId agentId,
      List<Block.AnswerContent> content,
      boolean truncated,
      Usage spent,
      Optional<InferenceRequestManifest> record) {
    return new AgentCommand.InferenceOutcome.Answered(
        contents.put(agentId, content), truncated, spent, record);
  }

  private AgentCommand.InferenceOutcome requested(
      AgentId agentId,
      InferenceResult.ToolCalls wanted,
      PayloadRef request,
      Usage spent,
      Optional<InferenceRequestManifest> record) {
    var lines = actionLines.of(agentId, wanted.calls());
    var actions =
        IntStream.range(0, lines.size())
            .mapToObj(i -> {
              var call = wanted.calls().get(i);
              return (ActionRequest)
                  new ActionRequest.ToolCall(
                      CallId.of(call.id()),
                      ToolName.of(call.tool()),
                      lines.get(i),
                      IdempotencyKey.of(UUID.randomUUID()));
            })
            .toList();
    return new AgentCommand.InferenceOutcome.RequestedActions(request, actions, spent, record);
  }

  /** A failed call is made again, unless it never could succeed or has been tried enough. */
  private static AgentCommand failed(
      AgentEffect.Infer effect,
      List<AgentEvent> history,
      Failure failure,
      Usage spent,
      Optional<InferenceRequestManifest> record) {
    int tries = 1;
    for (int i = history.size() - 1;
        i >= 0 && history.get(i) instanceof AgentEvent.InferenceAttempted;
        i--) {
      tries++;
    }
    if (failure instanceof Failure.Permanent || tries >= TRIES) {
      return completed(
          effect.turn(), new AgentCommand.InferenceOutcome.Failed(failure, spent, record));
    }
    return new AgentCommand.RetryInference(
        effect.turn(), new FailedAttempt(failure, spent, record), effect.answerOnly());
  }

  private TaskOutcome<AgentCommand> approve(
      AgentId agentId, AgentEffect.Approve effect, TaskContext context, Patience patience) {
    var key = effect.idempotencyKey();
    BooleanSupplier due =
        () ->
            patience.get(() ->
                isDue(
                    agentId,
                    effect.turn(),
                    effect.requestSeq(),
                    effect.callId(),
                    OutstandingAction.Phase.AWAITING_APPROVAL));
    if (!due.getAsBoolean()) {
      return TaskOutcome.done();
    }
    var binding = bindings.find(effect.toolName().value());
    if (binding.isEmpty()) {
      // There is a row if an earlier attempt asked while there was such a tool.
      approvals.remove(agentId, key);
      var missing =
          failedCall(
              effect.turn(),
              effect.requestSeq(),
              effect.callId(),
              CallFailure.FAILED,
              "there is no tool named '" + effect.toolName().value() + "'");
      tellCompleted(agentId, effect.turn(), effect.callId(), effect.toolName(), true);
      return TaskOutcome.tell(missing);
    }
    var asked = patience.get(() -> find(agentId, effect.requestSeq(), effect.callId()));
    if (asked.action().equals(ActionLines.UNSAID)) {
      // Nobody is asked: there is nothing to consent to, and a yes would run a call unseen.
      tellCompleted(agentId, effect.turn(), effect.callId(), effect.toolName(), true);
      return TaskOutcome.tell(
          patience.get(() ->
              notApproved(agentId, effect.turn(), effect.requestSeq(), effect.callId(), key)));
    }
    Function<ObjectNode, ApprovalRequest> requestWith =
        evidence ->
            new ApprovalRequest(
                type,
                agentId,
                effect.turn(),
                effect.callId(),
                key,
                effect.toolName(),
                asked.call().arguments(),
                asked.action(),
                Instant.now(),
                context.deadline(),
                evidence);
    // A person may still answer an earlier attempt, so every attempt asks with the same evidence.
    var gathered =
        patience.get(() ->
            approvals
                .find(agentId, key)
                .map(ApprovalTasks.Asking::evidence)
                .orElseGet(() ->
                    knowledge.gather(requestWith.apply(JsonNodeFactory.instance.objectNode()))));
    // Before the approver is asked, because the answer may come before it returns.
    var evidence = patience.get(() -> approvals.save(agentId, key, context.taskId(), gathered));
    // An answer to an earlier attempt may have come while this one was gathering evidence. Looked
    // for once the row is there, so that an answer which comes after this finds and removes it.
    if (!due.getAsBoolean()) {
      approvals.remove(agentId, key);
      return TaskOutcome.done();
    }
    var answer =
        Objects.requireNonNull(
            binding.get().approver().approve(requestWith.apply(ClosedEvidence.of(evidence))),
            "an approver must return an answer");
    return switch (answer) {
      case Awaited.Ready<ApprovalResult>(var result) -> {
        approvals.remove(agentId, key);
        if (result instanceof ApprovalResult.Denied) {
          tellCompleted(agentId, effect.turn(), effect.callId(), effect.toolName(), true);
        }
        yield TaskOutcome.tell(
            decided(effect.turn(), effect.requestSeq(), effect.callId(), result, evidence));
      }
      // If it was answered while the approver was at work, Pawl has dropped the task and this.
      case Awaited.Deferred<ApprovalResult>() -> {
        // A call answered while its approver was at work has no row, and is not said to wait.
        if (approvals.putOff(agentId, key, Instant.now(), context.deadline())) {
          audience.tellAfterCommit(
              agentId,
              () ->
                  new TurnEvent.ApprovalRequested(
                      effect.turn(), effect.callId(), effect.toolName()));
        }
        yield TaskOutcome.tellAndAwaitReply(
            new AgentCommand.DeferApproval(
                effect.turn(), effect.requestSeq(), effect.callId(), context.deadline(), evidence));
      }
    };
  }

  private TaskOutcome<AgentCommand> call(
      AgentId agentId, AgentEffect.CallTool effect, TaskContext context, Patience patience) {
    if (!patience.get(
        () ->
            isDue(
                agentId,
                effect.turn(),
                effect.requestSeq(),
                effect.callId(),
                OutstandingAction.Phase.RUNNING))) {
      return TaskOutcome.done();
    }
    var call = patience.get(() -> find(agentId, effect.requestSeq(), effect.callId()).call());
    var subagent = subagents.find(effect.toolName().value());
    if (subagent.isPresent()) {
      return ask(agentId, effect, context, patience, subagent.get(), call);
    }
    ToolRun<?> run;
    try {
      run =
          patience.get(
              () -> knowledge.forTool(agentId, effect.turn(), call, effect.idempotencyKey()));
    } catch (RecordFamily.UnreadableRecord e) {
      return notRun(agentId, effect, context, patience, e.getMessage());
    }
    ToolResult result;
    try {
      result = run.call(() -> bindings.call(call));
    } catch (RuntimeException e) {
      // The exception may be wrapped, so it is the run that says why.
      if (!run.wrongFamily()) {
        throw e;
      }
      return notRun(
          agentId,
          effect,
          context,
          patience,
          "it asks for facts of "
              + run.askedFor().orElseThrow()
              + ", which this agent does not have");
    }
    // What is thrown, a missing result included, is Pawl's to deal with.
    Objects.requireNonNull(result, "a tool must return a result");
    var text = textOf(result);
    if (result.failed()) {
      var message =
          Truncator.dropMiddle().truncate(text.isEmpty() ? NO_MESSAGE : text, ToolConfig.LINE_CAP);
      Optional<PayloadRef> whole =
          result.content().isEmpty()
              ? Optional.empty()
              : Optional.of(patience.get(() -> contents.put(agentId, result.content())));
      return save(
          agentId,
          patience,
          new AgentCommand.CompleteToolCall(
              effect.turn(),
              effect.requestSeq(),
              effect.callId(),
              new AgentCommand.ToolOutcome.Failed(
                  CallFailure.FAILED, message, whole, JsonNodeFactory.instance.objectNode())),
          _ -> {},
          effect.toolName());
    }
    var filed = patience.get(() -> contents.put(agentId, result.content()));
    var outcome = new AgentCommand.ToolOutcome.Succeeded(filed, line(text));
    return save(
        agentId,
        patience,
        new AgentCommand.CompleteToolCall(
            effect.turn(), effect.requestSeq(), effect.callId(), outcome),
        run::saveAt,
        effect.toolName());
  }

  /**
   * Puts a call to another agent, and leaves the task waiting for its answer. The agent asked is a
   * new one for each call, so the model is never told an id.
   */
  private TaskOutcome<AgentCommand> ask(
      AgentId agentId,
      AgentEffect.CallTool effect,
      TaskContext context,
      Patience patience,
      RunningSubagentHarness<?, ?> subagent,
      Block.ToolCall call) {
    BiConsumer<AgentId, StoredRecipient> question;
    try {
      question = subagent.question(call.arguments());
    } catch (IllegalArgumentException e) {
      var message =
          Truncator.dropMiddle().truncate(BAD_ARGUMENTS + e.getMessage(), ToolConfig.LINE_CAP);
      return save(
          agentId,
          patience,
          failedCall(
              effect.turn(), effect.requestSeq(), effect.callId(), CallFailure.FAILED, message),
          _ -> {},
          effect.toolName());
    }
    var key = effect.idempotencyKey().value();
    var recipient = new CallRecipient(type.value(), key).stored();
    // The question and the row are saved together or not at all, so both can be tried again.
    patience.run(() ->
        subagents.begin(
            agentId, effect, context.taskId(), () -> question.accept(new AgentId(key), recipient)));
    // If the answer is here already, Pawl has dropped the task and this.
    return TaskOutcome.tellAndAwaitReply(
        new AgentCommand.DeferToolCall(
            effect.turn(), effect.requestSeq(), effect.callId(), context.deadline()));
  }

  /**
   * The call fails without this attempt having run its tool, for a cause that only the log names.
   * An earlier attempt may have run it, so only the first can say that nothing was done. A known
   * limit: an attempt that a slow lock lets a later one overtake can still say so although the
   * later one ran the tool.
   */
  private TaskOutcome<AgentCommand> notRun(
      AgentId agentId,
      AgentEffect.CallTool effect,
      TaskContext context,
      Patience patience,
      String cause) {
    LOG.error(
        "{}/{}: {} was not run: {}",
        type.value(),
        agentId.value(),
        effect.toolName().value(),
        cause);
    var said = context.attempt() > 1 ? UNKNOWN : NOT_RUN;
    return save(
        agentId,
        patience,
        failedCall(effect.turn(), effect.requestSeq(), effect.callId(), CallFailure.FAILED, said),
        _ -> {},
        effect.toolName());
  }

  /**
   * Saves the result here, with whatever goes with it, so that there is nothing to hand to Pawl. A
   * result that was recorded is then told.
   */
  private TaskOutcome<AgentCommand> save(
      AgentId agentId,
      Patience patience,
      AgentCommand.CompleteToolCall command,
      Consumer<Seq> ifRecorded,
      ToolName toolName) {
    var recorded = new AtomicBoolean();
    patience.run(() -> {
      // What an earlier try noted was rolled back with it.
      recorded.set(false);
      completion.complete(agentId, command, ifRecorded.andThen(_ -> recorded.set(true)));
    });
    if (recorded.get()) {
      tellCompleted(
          agentId,
          command.turn(),
          command.callId(),
          toolName,
          command.outcome() instanceof AgentCommand.ToolOutcome.Failed);
    }
    return TaskOutcome.done();
  }

  private boolean isDue(
      AgentId agentId, TurnId turn, Seq requestSeq, CallId callId, OutstandingAction.Phase phase) {
    return isDue(states.apply(agentId), turn, requestSeq, callId, phase);
  }

  /** Whether an agent in this state still waits for this of a call. */
  static boolean isDue(
      AgentState state, TurnId turn, Seq requestSeq, CallId callId, OutstandingAction.Phase phase) {
    if (!(state instanceof AgentState.AwaitingActions awaiting)
        || !awaiting.turn().equals(turn)
        || !awaiting.requestSeq().equals(requestSeq)) {
      return false;
    }
    var outstanding = awaiting.outstanding().get(callId);
    return outstanding != null && outstanding.phase() == phase;
  }

  /** A call the model asked for, and the line that says what it would do. */
  record Asked(Block.ToolCall call, String action) {}

  private Asked find(AgentId agentId, Seq requestSeq, CallId callId) {
    return asked(events(agentId), contents, agentId, requestSeq, callId);
  }

  /** The call with this id of the request at {@code requestSeq}, out of the agent's events. */
  static Asked asked(
      List<AgentEvent> events, Contents contents, AgentId agentId, Seq requestSeq, CallId callId) {
    var requested =
        events.stream()
            .filter(AgentEvent.ActionsRequested.class::isInstance)
            .map(AgentEvent.ActionsRequested.class::cast)
            .filter(event -> event.seq().equals(requestSeq))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("no request at " + requestSeq));
    var call =
        contents.get(agentId, List.of(requested.request())).get(requested.request()).stream()
            .filter(Block.ToolCall.class::isInstance)
            .map(Block.ToolCall.class::cast)
            .filter(block -> block.id().equals(callId.value()))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("no call " + callId));
    var action =
        requested.actions().stream()
            .map(ActionRequest.ToolCall.class::cast)
            .filter(request -> request.id().equals(callId))
            .map(ActionRequest.ToolCall::action)
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("no action for " + callId));
    return new Asked(call, action);
  }

  static AgentCommand decided(
      TurnId turn, Seq requestSeq, CallId callId, ApprovalResult result, ObjectNode evidence) {
    return new AgentCommand.CompleteApproval(
        turn,
        requestSeq,
        callId,
        switch (result) {
          case ApprovalResult.Approved(var decidedBy) ->
              new AgentCommand.ApprovalOutcome.Approved(decidedBy, evidence);
          case ApprovalResult.Denied(var reason, var decidedBy) ->
              new AgentCommand.ApprovalOutcome.Denied(reason, decidedBy, evidence);
        });
  }

  private static AgentCommand completed(TurnId turn, AgentCommand.InferenceOutcome outcome) {
    return new AgentCommand.CompleteInference(turn, outcome);
  }

  private static AgentCommand failedTurn(TurnId turn, String reason) {
    return completed(
        turn,
        new AgentCommand.InferenceOutcome.Failed(
            new Failure.Unknown(reason), Usage.unreported(), Optional.empty()));
  }

  private static AgentCommand.CompleteToolCall failedCall(
      TurnId turn, Seq requestSeq, CallId callId, CallFailure kind, String message) {
    return new AgentCommand.CompleteToolCall(
        turn,
        requestSeq,
        callId,
        new AgentCommand.ToolOutcome.Failed(kind, message, JsonNodeFactory.instance.objectNode()));
  }

  private static boolean repeatsACallId(InferenceResult.ToolCalls wanted) {
    var seen = new HashSet<String>();
    return !wanted.calls().stream().allMatch(call -> seen.add(call.id()));
  }

  private static Failure failureOf(InferenceResult.Failure failure) {
    return switch (failure.kind()) {
      case PERMANENT -> new Failure.Permanent(failure.reason());
      case TRANSIENT -> new Failure.Transient(failure.reason());
      case UNKNOWN -> new Failure.Unknown(failure.reason());
    };
  }

  private static Usage usage(InferenceResult result) {
    var spent = result.usage();
    return new Usage(
        spent.model(),
        count(spent.input()),
        count(spent.output()),
        count(spent.cacheRead()),
        count(spent.cacheWrite()),
        count(spent.reasoning()));
  }

  private static Integer count(OptionalInt tokens) {
    return tokens.isPresent() ? tokens.getAsInt() : null;
  }

  private static String textOf(ToolResult result) {
    return result.content().stream()
        .filter(Block.Text.class::isInstance)
        .map(block -> ((Block.Text) block).text())
        .collect(Collectors.joining(" "));
  }

  private static String line(String text) {
    return Truncator.dropMiddle().truncate(text, ToolConfig.DEFAULT_LINE_LIMIT);
  }

  /**
   * What may be logged of why a task was given up on: a failure's message may quote data, unless it
   * is that of a fact or a recipient that cannot be read.
   */
  static <T> String why(AbandonedTask<T> abandoned) {
    return switch (abandoned) {
      case AbandonedTask.Failed<T>(_, var cause) ->
          "It failed with "
              + (cause instanceof Unquoted unquoted ? unquoted.kind : cause.getClass().getName())
              + ".";
      case AbandonedTask.Lost<T> _ -> "It never came back.";
      case AbandonedTask.Expired<T> _ -> "It ran out of time.";
      case AbandonedTask.Unreadable<T> _ -> "It could not be read.";
    };
  }

  static AgentId agent(TaskContext context) {
    return new AgentId(UUID.fromString(context.instanceId()));
  }

  /**
   * A failure with nothing of what it said, which may quote an input, a recipient or other data:
   * its class name and its stack trace. Only what is said of a fact or a recipient that cannot be
   * read is kept, to be logged.
   */
  static final class Unquoted extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String kind;

    Unquoted(Throwable failure) {
      super(failure.getClass().getName(), null, false, true);
      this.kind =
          failure instanceof RecordFamily.UnreadableRecord unreadable
              ? "a " + unreadable.noun() + " that cannot be read: " + unreadable.getMessage()
              : failure.getClass().getName();
      setStackTrace(failure.getStackTrace());
    }
  }
}
