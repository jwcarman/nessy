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

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jwcarman.codec.Codec;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.BacklogPolicy;
import org.jwcarman.nessy.api.CallFailure;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TellOutcome;
import org.jwcarman.nessy.api.Truncator;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.TurnOutcome;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.api.tool.ToolConfig;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.agent.OutstandingAction;
import org.jwcarman.nessy.engine.core.AgentCommand;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.nessy.inference.Failure;
import org.jwcarman.pawl.Pawl;
import org.jwcarman.pawl.Recorded;
import org.jwcarman.pawl.ReplyOutcome;
import org.jwcarman.pawl.StateMachine;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Turn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.JsonNodeFactory;

/** One kind of agent, however many of them there are: its state machine and its backlog. */
final class RunningTellHarness<I> implements TellHarness<I> {

  private static final Logger LOG = LoggerFactory.getLogger(RunningTellHarness.class);

  private static final int LABEL_CAP = 256;

  /** What the history holds of an input that was asked and could not be used. */
  private static final String UNUSABLE_NOTE = "(This input could not be used.)";

  private final AgentType type;

  private final Class<I> inputType;
  private final Codec<I> codec;
  private final InputRenderer<I> renderer;
  private final Backlog backlog;

  /** What decides which inputs wait, or null if every one is kept in order. */
  private final BacklogPolicy<I> backlogPolicy;

  private final Contents contents;
  private final ApprovalTasks approvals;
  private final AgentKnowledge<I, ?> knowledge;
  private final TransactionTemplate transactions;
  private final SubagentCalls subagentCalls;
  private final Audience audience;
  private final Owed owed;
  private final StateMachine<AgentState, AgentCommand, AgentEvent> machine;

  /**
   * @param begun whether the factory is started, so that the machine built here performs its tasks
   *     at once
   */
  RunningTellHarness(
      AgentType type,
      Class<I> inputType,
      BuilderSteps.Chosen<I, ?> config,
      Bindings<?> bindings,
      Timing timing,
      Pawl pawl,
      Tables tables,
      AgentKnowledge<I, ?> knowledge,
      TransactionTemplate transactions,
      Function<Function<AgentId, AgentState>, SubagentCalls> subagents,
      Function<Function<AgentId, List<AgentEvent>>, BiConsumer<AgentId, TurnId>> outcomes,
      boolean begun) {
    this.type = type;
    this.inputType = inputType;
    this.codec = StoredJson.CODECS.create(inputType);
    this.renderer = config.renderer;
    this.backlog = tables.backlog();
    this.backlogPolicy = config.backlogPolicy;
    this.contents = tables.contents();
    this.approvals = tables.approvals();
    this.knowledge = knowledge;
    this.transactions = transactions;
    // Work may be found at once, before the machine is assigned.
    var started = new CompletableFuture<RunningTellHarness<I>>();
    this.subagentCalls = subagents.apply(id -> started.join().state(id));
    this.audience = new Audience(type, config.shared.listeners, config.listeners);
    this.owed = tables.owed();
    var deliverOutcome = outcomes.apply(id -> started.join().events(id));
    if (begun) {
      // There for the first event of the machines built below.
      audience.start();
    }
    // The work after turns, which only a harness with a summaries contributor has. Built before
    // the machine that tells it of turns.
    var after =
        Optional.ofNullable(config.shared.summaries)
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
                                    id.value().toString(), new AfterTurns.Command.TurnEnded())),
                        deliverOutcome),
                    audience,
                    transactions))
            .decider(
                new PawlCore(
                    config.shared.chosenTurnPolicy(),
                    timing.retryPauses(),
                    config.shared.summaries != null))
            .build();
    started.complete(this);
  }

  /** Starts telling the listeners. Calling it again does nothing. */
  void start() {
    audience.start();
  }

  @Override
  public TellOutcome tell(AgentId agentId, I input) {
    save(agentId, input, null);
    return new TellOutcome.Accepted();
  }

  /** Saves an input whose turn owes its outcome to a recipient. */
  void saveOwed(AgentId agentId, I input, StoredRecipient recipient) {
    save(agentId, input, Objects.requireNonNull(recipient, "recipient"));
  }

  /**
   * Saves an input, and starts its turn if the agent is idle.
   *
   * @param recipient who its turn owes an outcome, or null if it is told
   */
  private void save(AgentId agentId, I input, StoredRecipient recipient) {
    Objects.requireNonNull(agentId, "agentId");
    Objects.requireNonNull(input, "input");
    byte[] written = codec.encode(input);
    // Tried now, so that an input that cannot be used fails for whoever sent it.
    content(codec.decode(written));
    var failed = addAndFeed(agentId, written, recipient);
    // One that was asked, ahead of this one, spoiled the transaction: it is ended apart from it,
    // and this one is saved anew.
    while (failed instanceof NotBegun ahead) {
      endApart(agentId, ahead);
      failed = addAndFeed(agentId, written, recipient);
    }
    // Thrown out here, as Spring logs what is thrown inside, and it may quote the input.
    if (failed instanceof Error error) {
      throw error;
    }
    if (failed instanceof RuntimeException e) {
      throw e;
    }
  }

  /**
   * Saves an input, or has the policy decide what is saved, and feeds the agent, in one
   * transaction.
   *
   * @return null if it was saved; a {@link NotBegun} if nothing was, and the one at the front is to
   *     be ended first, in a transaction of its own; or what the sender is to be thrown, which of
   *     an input ahead of theirs says only the class. What the policy threw is returned as it is.
   */
  private Throwable addAndFeed(AgentId agentId, byte[] written, StoredRecipient recipient) {
    return transactions.execute(status -> {
      backlog.lock(agentId);
      Set<UUID> ours;
      try {
        ours = enqueue(agentId, written, recipient);
      } catch (RuntimeException | Error e) {
        status.setRollbackOnly();
        return e;
      }
      // A failed statement while feeding would spoil the transaction, and the input just added
      // would be lost at the commit. Going back to here keeps it.
      backlog.savepoint();
      try {
        feed(agentId, ours, status);
      } catch (NotBegun e) {
        boolean ahead = !ours.contains(e.row);
        // A transaction of the caller's cannot be run again, so then the sender is thrown what
        // spoiled it.
        if (ahead
            && e.asked
            && e.unusable
            && status.isRollbackOnly()
            && status.isNewTransaction()) {
          status.setRollbackOnly();
          return e;
        }
        // Nothing else would start its own input, so its sender hears of it and nothing is
        // saved. So does the sender behind one that was asked, and anyone who meets an Error.
        if (!ahead || e.failure instanceof Error || e.asked) {
          status.setRollbackOnly();
          return ahead ? unquoted(e) : e.failure;
        }
        // The one at the front was told, and is not this sender's fault, so theirs is saved
        // behind it.
        backlog.rollBackToSavepoint();
        report(agentId, e);
      }
      backlog.releaseSavepoint();
      return null;
    });
  }

  /**
   * Adds an input to those that wait, or has the policy decide what waits now that it has arrived.
   * An input that is asked is always added, as no agent that is asked has a policy. Needs the lock.
   *
   * @return the rows that hold what was written for this input
   */
  private Set<UUID> enqueue(AgentId agentId, byte[] written, StoredRecipient recipient) {
    var arrivedAt = Instant.now();
    if (backlogPolicy == null) {
      return Set.of(backlog.add(agentId, written, arrivedAt, recipient));
    }
    var ours =
        new WaitingInputs<>(backlog, agentId, inputType, codec, this::content)
            .arrive(backlogPolicy, written, arrivedAt);
    // The policy may have caught a failed statement, and nothing could then be saved.
    if (backlog.isAborted()) {
      throw new UnexpectedRollbackException("the transaction can no longer commit");
    }
    return ours;
  }

  /**
   * What a sender is thrown for an input ahead of theirs: its class and nothing it says, which may
   * quote that input.
   */
  private static Throwable unquoted(NotBegun ahead) {
    var kind = ahead.failure.getClass().getName();
    if (ahead.failure instanceof Error) {
      return new Error(kind);
    }
    return ahead.unusable
        ? new IllegalStateException("an input ahead of this one cannot be used: " + kind)
        : new DataAccessResourceFailureException(
            "the database failed on an input ahead of this one: " + kind);
  }

  /**
   * Starts on the input at the front, if there is one and the agent is idle. One that was asked and
   * can no longer be used has its turn ended as failed. Called only from a task.
   */
  void takeNext(AgentId agentId) {
    var failed =
        transactions.<NotBegun>execute(status -> {
          backlog.lock(agentId);
          try {
            feed(agentId, null, status);
          } catch (NotBegun e) {
            // Stored facts that cannot be read block the agent until a deploy can read them.
            if (e.unusable
                ? !e.asked
                : Failures.isA(e.failure, RecordFamily.UnreadableRecord.class)) {
              report(agentId, e);
            }
            status.setRollbackOnly();
            return e;
          }
          return null;
        });
    if (failed == null) {
      return;
    }
    if (failed.unusable && failed.asked) {
      // In a transaction of its own, as what the application did may have spoiled the first.
      endApart(agentId, failed);
      return;
    }
    // Pawl would log an Error with its message, which may quote the input.
    if (failed.failure instanceof Error error) {
      throw new AgentTasks.Unquoted(error);
    }
    if (!failed.unusable && failed.failure instanceof RuntimeException e) {
      throw e;
    }
    throw failed;
  }

  /**
   * Ends the turn of an input that cannot be used, in a transaction that runs no code of the
   * application, if the agent is still idle and the input still at the front.
   */
  private void endApart(AgentId agentId, NotBegun why) {
    transactions.executeWithoutResult(status -> {
      backlog.lock(agentId);
      if (state(agentId) instanceof AgentState.Idle idle) {
        backlog
            .front(agentId)
            .filter(front -> front.id().equals(why.row))
            .ifPresent(front -> endAsUnusable(agentId, idle.seq().next().opensTurn(), front, why));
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
   * Gives the outcome of another agent to the call that asked it. A call that is waited for no
   * longer is forgotten, and that is the end of the delivery.
   *
   * @param outcome what the other agent's turn came to
   * @param written what its model wrote, which is what this one's model reads of an answer
   * @param settled notes that nothing is owed any more, in the same transaction
   * @throws IllegalStateException if the outcome was not taken, so that it is tried again
   */
  void deliverToCall(IdempotencyKey key, AskOutcome<?> outcome, String written, Runnable settled) {
    transactions.executeWithoutResult(status -> {
      // Looked for first to learn whose call it is, and again once that agent is locked.
      var asker = subagentCalls.waiting(key);
      if (asker.isPresent()) {
        var agentId = asker.get().agentId();
        backlog.lock(agentId);
        subagentCalls.waiting(key).ifPresent(open -> finish(key, open, outcome, written));
      }
      settled.run();
    });
  }

  /** With the agent locked. */
  private void finish(
      IdempotencyKey key, SubagentCalls.Open open, AskOutcome<?> outcome, String written) {
    var agentId = open.agentId();
    var state = state(agentId);
    if (AgentTasks.isDue(
        state, open.turn(), open.requestSeq(), open.callId(), OutstandingAction.Phase.RUNNING)) {
      // Read while the call is still outstanding.
      var call = ((AgentState.AwaitingActions) state).outstanding().get(open.callId());
      // The agent's own state says which call has this key. A row that was changed says otherwise,
      // and the answer is not for the call it names.
      if (!call.idempotencyKey().equals(key)) {
        throw new OutcomeDelivery.NotTaken();
      }
      var toolName = call.toolName();
      var command =
          new AgentCommand.CompleteToolCall(
              open.turn(),
              open.requestSeq(),
              open.callId(),
              callOutcome(agentId, outcome, written));
      if (!(machine.reply(agentId.value().toString(), open.taskId(), command)
          instanceof ReplyOutcome.Accepted)) {
        // Rolls back, which takes back the content of a result that nothing points to.
        throw new OutcomeDelivery.NotTaken();
      }
      tellCompleted(
          agentId,
          open.turn(),
          open.callId(),
          toolName,
          !(outcome instanceof AskOutcome.Answered<?>));
    }
    subagentCalls.remove(key);
  }

  private AgentCommand.ToolOutcome callOutcome(
      AgentId agentId, AskOutcome<?> outcome, String written) {
    return switch (outcome) {
      case AskOutcome.Answered<?> _ -> answeredCall(agentId, written);
      case AskOutcome.Refused<?> _ ->
          failedCall(CallFailure.FAILED, "The other agent's model declined.");
      case AskOutcome.Failed<?> failed ->
          failedCall(CallFailure.FAILED, "The other agent failed: " + failed.reason());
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

  /** Tells that a call is over, once that has committed. */
  private void tellCompleted(
      AgentId agentId, TurnId turn, CallId callId, ToolName toolName, boolean failed) {
    audience.tellAfterCommit(
        agentId, () -> new TurnEvent.ToolCallCompleted(turn, callId, toolName, failed));
  }

  private static AgentCommand.ToolOutcome failedCall(CallFailure kind, String message) {
    return new AgentCommand.ToolOutcome.Failed(
        kind,
        Truncator.dropMiddle().truncate(message, ToolConfig.LINE_CAP),
        JsonNodeFactory.instance.objectNode());
  }

  /** The call of one of these agents that waits for this subagent, if one does. */
  Optional<Audience.Caller> callerOf(AgentId subagent) {
    return subagentCalls
        .waiting(IdempotencyKey.of(subagent.value()))
        .map(open -> new Audience.Caller(open.agentId(), open.turn(), open.callId()));
  }

  SubagentCalls subagentCalls() {
    return subagentCalls;
  }

  Audience audience() {
    return audience;
  }

  /** Every turn of an agent by its id, oldest first, the one under way included. */
  SequencedMap<TurnId, Turn> turns(AgentId agentId) {
    var turns = TurnEvents.split(events(agentId));
    return Collections.unmodifiableSequencedMap(new Transcript(contents).read(agentId, turns));
  }

  AgentType type() {
    return type;
  }

  /** How many inputs wait behind the turn under way. */
  int queued(AgentId agentId) {
    return backlog.count(agentId);
  }

  ApprovalTasks approvals() {
    return approvals;
  }

  /**
   * The requests that these rows stand for, if the agent, as it is in {@code state}, still waits
   * for them. One that can never be read is logged and left out; a failure that may pass is thrown.
   *
   * @param state read after the rows were, so that it is no older than they are
   */
  List<ApprovalRequest> requests(
      AgentId agentId, AgentState state, List<ApprovalTasks.PutOff> rows) {
    if (rows.isEmpty() || !(state instanceof AgentState.AwaitingActions awaiting)) {
      return List.of();
    }
    var events = events(agentId);
    List<ApprovalRequest> requests = new ArrayList<>();
    for (ApprovalTasks.PutOff row : rows) {
      for (OutstandingAction call : awaiting.outstanding().values()) {
        if (call.idempotencyKey().equals(row.key())
            && call.phase() == OutstandingAction.Phase.AWAITING_APPROVAL) {
          request(events, awaiting, call, row).ifPresent(requests::add);
        }
      }
    }
    return requests;
  }

  private Optional<ApprovalRequest> request(
      List<AgentEvent> events,
      AgentState.AwaitingActions awaiting,
      OutstandingAction call,
      ApprovalTasks.PutOff row) {
    var agentId = row.agentId();
    try {
      var asked = AgentTasks.asked(events, contents, agentId, awaiting.requestSeq(), call.callId());
      return Optional.of(
          new ApprovalRequest(
              type,
              agentId,
              awaiting.turn(),
              call.callId(),
              row.key(),
              call.toolName(),
              asked.call().arguments(),
              asked.action(),
              row.askedAt(),
              row.deadline(),
              row.evidence().get()));
    } catch (RuntimeException e) {
      if (Failures.mayPass(e)) {
        throw e;
      }
      // Only the kind of failure: its message may quote the arguments.
      LOG.warn(
          "{}/{}: a waiting approval cannot be read and is not listed ({})",
          type.value(),
          agentId.value(),
          e.getClass().getName());
      return Optional.empty();
    }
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
      if (result instanceof ApprovalResult.Denied) {
        tellCompleted(agentId, awaiting.turn(), call.get().callId(), call.get().toolName(), true);
      }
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

  /**
   * Starts on the input at the front, if the agent is idle. Needs the lock, and, where an input was
   * added, a savepoint to go back to.
   *
   * @param justAdded the rows that were written in this transaction, whose sender hears of it if
   *     one cannot be used, and empty if the policy kept nothing of theirs, or null if nothing was
   *     sent. An input ahead of them that was asked and cannot be used is ended here, if the
   *     transaction can still commit.
   * @throws NotBegun if the input at the front could not be started on
   */
  private void feed(AgentId agentId, Set<UUID> justAdded, TransactionStatus status) {
    // A busy agent is left alone, and the input is rendered when its turn can begin.
    if (!(state(agentId) instanceof AgentState.Idle idle)) {
      return;
    }
    backlog
        .front(agentId)
        .ifPresent(front -> {
          var turn = idle.seq().next().opensTurn();
          Start start;
          try {
            start = start(agentId, turn, front, status);
          } catch (NotBegun e) {
            if (justAdded != null
                && !justAdded.contains(e.row)
                && e.asked
                && e.unusable
                && !status.isRollbackOnly()) {
              // Whatever was done while it was being looked at is undone.
              backlog.rollBackToSavepoint();
              endAsUnusable(agentId, turn, front, e);
              return;
            }
            throw e;
          }
          begin(agentId, turn, front, start.command()).ifPresent(at -> start.facts().accept(at));
        });
  }

  /** Starts a turn on the input at the front, and says at which event, if it did. */
  private Optional<Seq> begin(
      AgentId agentId, TurnId turn, Backlog.Waiting front, AgentCommand command) {
    var recorded = machine.tell(agentId.value().toString(), command).events();
    if (recorded.isEmpty()) {
      return Optional.empty();
    }
    backlog.remove(front);
    if (front.recipient() != null) {
      owed.add(agentId, turn, front.id(), front.recipient());
    }
    return Optional.of(recorded.getFirst().event().seq());
  }

  /**
   * Ends the turn of an input that was asked and can no longer be used, so that its outcome is
   * delivered and the next input starts. The model call that its start plans finds the turn over.
   */
  private void endAsUnusable(AgentId agentId, TurnId turn, Backlog.Waiting front, NotBegun why) {
    var note = contents.put(agentId, List.of(new Block.Text(UNUSABLE_NOTE)));
    var command =
        new AgentCommand.StartTurn(note, label(inputType), front.arrivedAt(), Instant.now());
    if (begin(agentId, turn, front, command).isEmpty()) {
      return;
    }
    var kind = why.failure.getClass().getName();
    machine.tell(
        agentId.value().toString(),
        new AgentCommand.CompleteInference(
            turn,
            new AgentCommand.InferenceOutcome.Failed(
                new Failure.Permanent("the input could not be used: " + kind),
                Usage.unreported(),
                Optional.empty())));
    // No model call is to tell of this turn, so both ends of it are told from here, in order.
    audience.tellAfterCommit(agentId, () -> new TurnEvent.TurnStarted(turn));
    audience.tellAfterCommit(
        agentId, () -> new TurnEvent.TurnEnded(turn, EndedTurn.withoutCalls(TurnOutcome.FAILED)));
    afterCommit(() ->
        LOG.error(
            "{}/{}: an input that was asked cannot be read, rendered or made into facts ({}); its"
                + " turn {} ends as failed",
            type.value(),
            agentId.value(),
            kind,
            turn.value()));
  }

  /** Runs this once the transaction that is open has committed. */
  private static void afterCommit(Runnable work) {
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            work.run();
          }
        });
  }

  /** The command that starts a turn, and what saves the facts of its input. */
  private record Start(AgentCommand command, Consumer<Seq> facts) {}

  private Start start(
      AgentId agentId, TurnId turn, Backlog.Waiting front, TransactionStatus status) {
    I input;
    List<Block.InputContent> content;
    Consumer<Seq> facts;
    boolean spoiled = status.isRollbackOnly();
    try {
      input = codec.decode(front.input());
      content = content(input);
      // Looked at before the facts are, whose statements would fail and seem to be at fault.
      requireSound(front, status, spoiled);
      facts = knowledge.fromInput(agentId, turn, input);
      if (knowledge.takesFactsFromInput()) {
        requireSound(front, status, spoiled);
      }
    } catch (NotBegun e) {
      throw e;
    } catch (RuntimeException e) {
      throw new NotBegun(front, e, !Failures.mayPass(e));
    } catch (Error e) {
      // Carried out like the others, so that Spring does not log it. It says nothing of the input.
      throw new NotBegun(front, e, false);
    }
    // Stored before the command that points to it.
    return new Start(
        new AgentCommand.StartTurn(
            contents.put(agentId, content),
            label(input.getClass()),
            front.arrivedAt(),
            Instant.now()),
        facts);
  }

  /**
   * The application's code may have caught a failure that leaves the transaction unable to commit.
   *
   * @param spoiled whether it could not commit before that code ran
   * @throws NotBegun if it can no longer commit, and that is the input's doing
   */
  private void requireSound(Backlog.Waiting front, TransactionStatus status, boolean spoiled) {
    if (!spoiled && (status.isRollbackOnly() || backlog.isAborted())) {
      throw new NotBegun(
          front, new UnexpectedRollbackException("the transaction can no longer commit"), true);
    }
  }

  private List<Block.InputContent> content(I input) {
    var content = renderer.render(input);
    if (content == null || content.isEmpty()) {
      throw new IllegalArgumentException("the input renderer made nothing of the input");
    }
    // A null among them is found here, while it is still this input's fault.
    return List.copyOf(content);
  }

  private static String label(Class<?> input) {
    var simple = input.getSimpleName();
    var name = simple.isBlank() ? input.getName() : simple;
    return Truncator.dropTail().truncate(name, LABEL_CAP);
  }

  private void report(AgentId agentId, NotBegun e) {
    // Only the kind of failure: its message may quote the input.
    LOG.error(
        "{}/{}: the input at the front of the backlog cannot be read, rendered or made into facts"
            + " ({}); it stays there until it can be",
        type.value(),
        agentId.value(),
        e.failure.getClass().getName());
  }

  /** The input at the front of a backlog could not be started on. */
  private static final class NotBegun extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final UUID row;
    private final boolean asked;
    private final transient Throwable failure;

    /** Whether it is the input that is at fault. */
    private final boolean unusable;

    NotBegun(Backlog.Waiting front, Throwable failure, boolean unusable) {
      super(
          "the input at the front of the backlog cannot be read, rendered or made into facts",
          failure);
      this.row = front.id();
      this.asked = front.recipient() != null;
      this.failure = failure;
      this.unusable = unusable;
    }
  }
}
