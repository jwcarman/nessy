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
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.TurnPolicy;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.backend.effect.AgentEffect;
import org.jwcarman.nessy.backend.event.ActionRequest;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.core.AgentCommand;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.nessy.engine.core.TurnTrajectory;
import org.jwcarman.pawl.Decider;
import org.jwcarman.pawl.Decision;

/**
 * Nessy's core as the rules of a Pawl state machine. A command means what {@link
 * AgentState#execute} says, an event leads where {@link AgentState#apply} says, and each effect of
 * the core is a task. A turn that ends is also reported, and the next input taken. For agents that
 * are asked, its answer is also put in its slot, and for a subagent what it came to is delivered to
 * whoever is owed it. Where somebody listens, what a decision saves is also told, by a task that
 * comes before the others.
 */
final class PawlCore implements Decider<AgentState, AgentCommand, AgentEvent, AgentTask> {

  private final TurnPolicy policy;
  private final List<Duration> retryPauses;
  private final Reports reports;

  /**
   * @param retryPauses how long to wait before a failed model call is made again: the first pause
   *     before the first retry of a turn, and so on. The last one serves for every retry after it.
   */
  PawlCore(TurnPolicy policy, List<Duration> retryPauses, Reports reports) {
    this.policy = Objects.requireNonNull(policy, "policy");
    this.retryPauses = List.copyOf(retryPauses);
    this.reports = Objects.requireNonNull(reports, "reports");
    if (this.retryPauses.isEmpty()) {
      throw new IllegalArgumentException("a pause to retry after is needed");
    }
  }

  /** Every agent starts idle, whatever its id. */
  static AgentState initial(String instanceId) {
    return AgentState.idle(Seq.NONE);
  }

  static AgentState apply(AgentState state, AgentEvent event) {
    return state.apply(event);
  }

  /**
   * @throws IllegalArgumentException if the command is a model's request for calls of which two
   *     share a call id or an idempotency key. Calls are filed by id, so approving one would run
   *     the other. Nothing is recorded and no work is planned.
   */
  @Override
  public Decision<AgentEvent, AgentTask> decide(
      AgentState state, AgentCommand command, Instant now) {
    requireDistinctCalls(command);
    if (isRefusedLoudly(state, command)) {
      return ignore();
    }
    var decided = state.execute(command, policy, now);
    List<Decision.Planned<AgentTask>> tasks = new ArrayList<>();
    if (reports.story() && !decided.events().isEmpty()) {
      tasks.add(
          immediately(
              new AgentTask.Narrate(
                  decided.events().getFirst().seq(), decided.events().getLast().seq())));
    }
    for (AgentEffect effect : decided.effects()) {
      tasks.add(
          new Decision.Planned<>(new AgentTask.Perform(effect), whenToPerform(state, command)));
    }
    for (AgentEvent event : decided.events()) {
      if (TurnTrajectory.endingOf(event).isPresent()) {
        if (reports.answer()) {
          // A task of its own, so that a callback that keeps failing cannot hold up an answer.
          tasks.add(immediately(new AgentTask.DeliverAnswer(openTurn(state))));
        }
        if (reports.outcome()) {
          tasks.add(immediately(new AgentTask.DeliverOutcome(openTurn(state))));
        }
        tasks.add(immediately(new AgentTask.ReportTurn(openTurn(state))));
        tasks.add(immediately(new AgentTask.TakeNext()));
        if (reports.summaries()) {
          tasks.add(immediately(new AgentTask.AfterTurn()));
        }
      }
    }
    return new Decision<>(decided.events(), tasks);
  }

  private static void requireDistinctCalls(AgentCommand command) {
    if (!(command instanceof AgentCommand.CompleteInference done)
        || !(done.outcome() instanceof AgentCommand.InferenceOutcome.RequestedActions asked)) {
      return;
    }
    Set<CallId> ids = new HashSet<>();
    Set<IdempotencyKey> keys = new HashSet<>();
    for (ActionRequest action : asked.actions()) {
      switch (action) {
        case ActionRequest.ToolCall call -> {
          if (!ids.add(call.id()) || !keys.add(call.idempotencyKey())) {
            throw new IllegalArgumentException(
                "two calls of one request share a call id or an idempotency key");
          }
        }
      }
    }
  }

  /**
   * A terminated agent throws on these. Pawl hands the rules whatever arrives, so here they are
   * ignored like anything else that comes too late.
   */
  private static boolean isRefusedLoudly(AgentState state, AgentCommand command) {
    return state instanceof AgentState.Terminal
        && (command instanceof AgentCommand.StartTurn || command instanceof AgentCommand.Terminate);
  }

  private Decision.When whenToPerform(AgentState state, AgentCommand command) {
    if (command instanceof AgentCommand.RetryInference
        && state instanceof AgentState.Inferring inferring) {
      int retry = Math.min(inferring.trajectory().retries(), retryPauses.size() - 1);
      return new Decision.When.After(retryPauses.get(retry));
    }
    return new Decision.When.Immediate();
  }

  private static TurnId openTurn(AgentState state) {
    return switch (state) {
      case AgentState.Inferring inferring -> inferring.turn();
      case AgentState.AwaitingActions awaiting -> awaiting.turn();
      case AgentState.Idle _, AgentState.Terminal _ ->
          throw new IllegalStateException("no turn is open to end");
    };
  }

  private static Decision.Planned<AgentTask> immediately(AgentTask task) {
    return new Decision.Planned<>(task, new Decision.When.Immediate());
  }
}
