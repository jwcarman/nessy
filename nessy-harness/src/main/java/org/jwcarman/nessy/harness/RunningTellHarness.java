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
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jwcarman.codec.Codec;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.CallFailure;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TellOutcome;
import org.jwcarman.nessy.api.Truncator;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.api.tool.ToolConfig;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.agent.OutstandingAction;
import org.jwcarman.nessy.engine.core.AgentCommand;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.pawl.Pawl;
import org.jwcarman.pawl.Recorded;
import org.jwcarman.pawl.ReplyOutcome;
import org.jwcarman.pawl.StateMachine;
import org.jwcarman.varve.Block;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.JsonNodeFactory;

/** One kind of agent, however many of them there are: its state machine and its backlog. */
final class RunningTellHarness<I> implements TellHarness<I> {

  private static final Logger LOG = LoggerFactory.getLogger(RunningTellHarness.class);

  private static final int LABEL_CAP = 256;

  private final AgentType type;
  private final Codec<I> codec;
  private final InputRenderer<I> renderer;
  private final Backlog backlog;
  private final Contents contents;
  private final ApprovalTasks approvals;
  private final Answers answers;
  private final AgentKnowledge<I, ?> knowledge;
  private final TransactionTemplate transactions;
  private final SubagentCalls subagentCalls;
  private final Audience audience;
  private final Duration pollEvery;
  private final StateMachine<AgentState, AgentCommand, AgentEvent> machine;

  /**
   * @param begun whether the factory is started, so that the machine built here performs its tasks
   *     at once
   */
  RunningTellHarness(
      AgentType type,
      Class<I> inputType,
      HarnessConfig<I, ?> config,
      Bindings<?> bindings,
      Timing timing,
      Pawl pawl,
      Tables tables,
      AgentKnowledge<I, ?> knowledge,
      TransactionTemplate transactions,
      Reports reports,
      Function<Function<AgentId, AgentState>, SubagentCalls> subagents,
      boolean begun) {
    this.type = type;
    this.codec = StoredJson.CODECS.create(inputType);
    this.renderer = config.renderer;
    this.backlog = tables.backlog();
    this.contents = tables.contents();
    this.approvals = tables.approvals();
    this.answers = tables.answers();
    this.knowledge = knowledge;
    this.transactions = transactions;
    // It may find work at once, before the machine is assigned.
    var started = new CompletableFuture<RunningTellHarness<I>>();
    this.subagentCalls = subagents.apply(id -> started.join().state(id));
    this.audience = new Audience(type, config.listeners);
    this.pollEvery = timing.pollEvery();
    if (begun) {
      // There for the first event of the machines built below.
      audience.start();
    }
    // The work after turns, which only a harness with a summaries contributor has. Built before
    // the machine that tells it of turns.
    var after =
        Optional.ofNullable(config.summaries)
            .map(summaries ->
                pawl.stateMachine(AfterTurns.nameFor(type))
                    .states(AfterTurns.State.class, AfterTurns::initial)
                    .events(AfterTurns.Event.class, AfterTurns::apply)
                    .tasks(
                        AfterTurns.Task.class,
                        new AfterTurnWork(
                            type,
                            summaries,
                            id -> started.join().history(id),
                            new Transcript(tables.contents()),
                            timing.attempt()))
                    .decider(new AfterTurns())
                    .tasksAtOnce(AfterTurns.AT_ONCE)
                    .build());
    this.machine =
        pawl.stateMachine(type.value())
            .states(AgentState.class, PawlCore::initial)
            .events(AgentEvent.class, PawlCore::apply)
            .tasks(
                AgentTask.class,
                new AgentTasks(
                    type,
                    config,
                    bindings,
                    timing,
                    tables,
                    knowledge,
                    subagentCalls,
                    new Agents(
                        id -> started.join().state(id),
                        id -> started.join().history(id),
                        id -> started.join().takeNext(id),
                        (id, command, ifRecorded) ->
                            started.join().complete(id, command, ifRecorded),
                        // A task may be left from a time when there was a summaries contributor.
                        id ->
                            after.ifPresent(work ->
                                work.tell(
                                    id.value().toString(), new AfterTurns.Command.TurnEnded()))),
                    audience,
                    transactions))
            .decider(
                new PawlCore(
                    config.turnPolicy,
                    timing.retryPauses(),
                    new Reports(reports.answer(), audience.listening(), config.summaries != null)))
            .build();
    started.complete(this);
  }

  /**
   * Starts telling the listeners, and looking for the answers of subagents. Calling it again does
   * nothing.
   */
  void start() {
    audience.start();
    subagentCalls.listen(pollEvery, this::finish);
  }

  @Override
  public TellOutcome tell(AgentId agentId, I input) {
    save(agentId, input, () -> null);
    return new TellOutcome.Accepted();
  }

  /**
   * How an input was saved.
   *
   * @param slot what {@code answerTo} gave
   * @param joined whether it was saved in a transaction that the caller already had
   */
  record Saved(String slot, boolean joined) {}

  /**
   * Saves an input, and starts its turn if the agent is idle.
   *
   * @param answerTo gives the slot that the input's turn has to fill, or null if it is told. It is
   *     called inside the transaction that saves the input.
   */
  Saved save(AgentId agentId, I input, Supplier<String> answerTo) {
    Objects.requireNonNull(agentId, "agentId");
    Objects.requireNonNull(input, "input");
    byte[] written = codec.encode(input);
    // Tried now, so that an input that cannot be used fails for whoever sent it.
    content(codec.decode(written));
    return transactions.execute(status -> {
      backlog.lock(agentId);
      var slot = answerTo.get();
      long place = backlog.add(agentId, written, Instant.now(), slot);
      // A failed statement while feeding would spoil the transaction, and the input just added
      // would be lost at the commit. Going back to here keeps it.
      backlog.savepoint();
      try {
        feed(agentId);
      } catch (Unusable e) {
        if (e.place == place) {
          // Nothing else would start it, so its teller hears of it and nothing is saved.
          throw e.failure;
        }
        // The one at the front is not this sender's fault, and theirs is saved behind it.
        backlog.rollBackToSavepoint();
        report(agentId, e);
      }
      backlog.releaseSavepoint();
      return new Saved(slot, !status.isNewTransaction());
    });
  }

  /** Starts on the input at the front, if there is one and the agent is idle. */
  void takeNext(AgentId agentId) {
    transactions.executeWithoutResult(status -> {
      backlog.lock(agentId);
      try {
        feed(agentId);
      } catch (Unusable e) {
        report(agentId, e);
        throw e;
      }
    });
  }

  /**
   * Records the result of a call, and in the same transaction does what is to be saved with it. A
   * result that comes too late is not recorded, and then nothing is done.
   */
  void complete(AgentId agentId, AgentCommand.CompleteToolCall command, Consumer<Seq> ifRecorded) {
    transactions.executeWithoutResult(status -> {
      backlog.lock(agentId);
      var recorded = machine.tell(agentId.value().toString(), command).events();
      if (!recorded.isEmpty()) {
        ifRecorded.accept(recorded.getFirst().event().seq());
      }
    });
  }

  /**
   * Gives the answer of another agent to the call that waits for it. A call that is waited for no
   * longer is forgotten. One whose answer is not taken stays, to be tried again.
   *
   * @param stored what the other agent answered, or null if its answer is not there any more
   */
  private void finish(SubagentCalls.Open open, StoredAnswer stored) {
    transactions.executeWithoutResult(status -> {
      var agentId = open.agentId();
      backlog.lock(agentId);
      if (!AgentTasks.isDue(
          state(agentId),
          open.turn(),
          open.requestSeq(),
          open.callId(),
          OutstandingAction.Phase.RUNNING)) {
        subagentCalls.remove(open.key());
        return;
      }
      var command =
          new AgentCommand.CompleteToolCall(
              open.turn(), open.requestSeq(), open.callId(), outcomeOf(open, stored));
      if (machine.reply(agentId.value().toString(), open.taskId(), command)
          instanceof ReplyOutcome.Accepted) {
        subagentCalls.remove(open.key());
      } else {
        // Takes back the content of a result that nothing points to.
        status.setRollbackOnly();
      }
    });
  }

  private AgentCommand.ToolOutcome outcomeOf(SubagentCalls.Open open, StoredAnswer stored) {
    AskOutcome<?> outcome =
        stored == null ? new AskOutcome.Expired<>() : subagentCalls.outcome(open.tool(), stored);
    return switch (outcome) {
      case AskOutcome.Answered<?> _ -> answeredCall(open.agentId(), stored.body());
      case AskOutcome.Refused<?> _ ->
          failedCall(CallFailure.FAILED, "The other agent's model declined.");
      case AskOutcome.Failed<?> failed ->
          failedCall(CallFailure.FAILED, "The other agent failed: " + failed.reason());
      case AskOutcome.Terminated<?> _ ->
          failedCall(CallFailure.FAILED, "The other agent failed: it was terminated");
      case AskOutcome.Expired<?> _ ->
          failedCall(CallFailure.PAST_DEADLINE, AgentTasks.NO_SUBAGENT_ANSWER);
    };
  }

  /** The parent's model is given what the other agent's model wrote, as it is. */
  private AgentCommand.ToolOutcome answeredCall(AgentId agentId, String written) {
    List<Block.ToolResultContent> content =
        written.isBlank() ? List.of() : List.of(new Block.Text(written));
    return new AgentCommand.ToolOutcome.Succeeded(
        contents.put(agentId, content),
        Truncator.dropMiddle().truncate(written, ToolConfig.DEFAULT_LINE_LIMIT));
  }

  private static AgentCommand.ToolOutcome failedCall(CallFailure kind, String message) {
    return new AgentCommand.ToolOutcome.Failed(
        kind,
        Truncator.dropMiddle().truncate(message, ToolConfig.LINE_CAP),
        JsonNodeFactory.instance.objectNode());
  }

  SubagentCalls subagentCalls() {
    return subagentCalls;
  }

  Audience audience() {
    return audience;
  }

  <F> Knowledge<F> knowledge(AgentId agentId, Class<F> factType) {
    return knowledge.read(agentId, factType);
  }

  /** Gives an answer to the task that is asking, and says whether it was used. */
  boolean approve(AgentId agentId, IdempotencyKey key, ApprovalResult result) {
    return transactions.execute(status -> {
      // Held so that a caller who goes on to tell this agent takes its locks in the usual order.
      backlog.lock(agentId);
      var asking = approvals.find(agentId, key);
      if (asking.isEmpty() || !(state(agentId) instanceof AgentState.AwaitingActions awaiting)) {
        return false;
      }
      var call =
          awaiting.outstanding().values().stream()
              .filter(action -> action.idempotencyKey().equals(key))
              .findFirst();
      if (call.isEmpty()) {
        return false;
      }
      var command =
          AgentTasks.decided(
              awaiting.turn(),
              awaiting.requestSeq(),
              call.get().callId(),
              result,
              asking.get().evidence());
      if (!(machine.reply(agentId.value().toString(), asking.get().taskId(), command)
          instanceof ReplyOutcome.Accepted)) {
        return false;
      }
      approvals.remove(agentId, key);
      return true;
    });
  }

  AgentState state(AgentId agentId) {
    return machine.state(agentId.value().toString());
  }

  List<AgentEvent> events(AgentId agentId) {
    return history(agentId).stream().map(Recorded::event).toList();
  }

  List<Recorded<AgentEvent>> history(AgentId agentId) {
    return machine.history(agentId.value().toString());
  }

  List<I> waiting(AgentId agentId) {
    return backlog.all(agentId).stream().map(codec::decode).toList();
  }

  private void feed(AgentId agentId) {
    // A busy agent is left alone, and the input is rendered when its turn can begin.
    if (!(state(agentId) instanceof AgentState.Idle idle)) {
      return;
    }
    backlog
        .front(agentId)
        .ifPresent(front -> {
          var turn = idle.seq().next().opensTurn();
          var start = start(agentId, turn, front);
          var recorded = machine.tell(agentId.value().toString(), start.command()).events();
          if (!recorded.isEmpty()) {
            start.facts().accept(recorded.getFirst().event().seq());
            backlog.remove(front);
            if (front.answerTo() != null) {
              answers.owe(agentId, turn, front.answerTo());
            }
          }
        });
  }

  /** The command that starts a turn, and what saves the facts of its input. */
  private record Start(AgentCommand command, Consumer<Seq> facts) {}

  private Start start(AgentId agentId, TurnId turn, Backlog.Waiting front) {
    I input;
    List<Block.InputContent> content;
    Consumer<Seq> facts;
    try {
      input = codec.decode(front.input());
      content = content(input);
      facts = knowledge.fromInput(agentId, turn, input);
    } catch (RuntimeException e) {
      throw new Unusable(front.seq(), e);
    }
    // Stored before the command that points to it.
    return new Start(
        new AgentCommand.StartTurn(
            contents.put(agentId, content), label(input), front.arrivedAt(), Instant.now()),
        facts);
  }

  private List<Block.InputContent> content(I input) {
    var content = renderer.render(input);
    if (content == null || content.isEmpty()) {
      throw new IllegalArgumentException("the input renderer made nothing of the input");
    }
    // A null among them is found here, while it is still this input's fault.
    return List.copyOf(content);
  }

  private static String label(Object input) {
    var simple = input.getClass().getSimpleName();
    var name = simple.isBlank() ? input.getClass().getName() : simple;
    return Truncator.dropTail().truncate(name, LABEL_CAP);
  }

  private void report(AgentId agentId, Unusable e) {
    // Only the kind of failure: its message may quote the input.
    LOG.error(
        "{}/{}: the input at the front of the backlog cannot be read, rendered or made into facts"
            + " ({}); it stays there until it can be",
        type.value(),
        agentId.value(),
        e.failure.getClass().getName());
  }

  /** The input at the front of a backlog cannot be read, rendered or made into facts. */
  private static final class Unusable extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final long place;
    private final transient RuntimeException failure;

    Unusable(long place, RuntimeException failure) {
      super(
          "the input at the front of the backlog cannot be read, rendered or made into facts",
          failure);
      this.place = place;
      this.failure = failure;
    }
  }
}
