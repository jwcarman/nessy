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
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.pawl.AbandonedTask;
import org.jwcarman.pawl.Recorded;
import org.jwcarman.pawl.TaskContext;
import org.jwcarman.pawl.TaskHandler;
import org.jwcarman.pawl.TaskOutcome;
import org.jwcarman.pawl.TaskPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Gives the summaries contributor its chance to work after a turn. It runs with no transaction
 * open, so nothing is locked however long the contributor takes. It is tried once, and however it
 * ends the rules are told that it is over.
 */
final class AfterTurnWork implements TaskHandler<AfterTurns.Task, AfterTurns.Command> {

  private static final Logger LOG = LoggerFactory.getLogger(AfterTurnWork.class);

  private final AgentType type;
  private final SummariesContributor summaries;
  private final Function<AgentId, List<Recorded<AgentEvent>>> history;
  private final Transcript transcript;
  private final Duration attempt;

  AfterTurnWork(
      AgentType type,
      SummariesContributor summaries,
      Function<AgentId, List<Recorded<AgentEvent>>> history,
      Transcript transcript,
      Duration attempt) {
    this.type = type;
    this.summaries = summaries;
    this.history = history;
    this.transcript = transcript;
    this.attempt = attempt;
  }

  @Override
  public TaskPolicy policyFor(AfterTurns.Task task) {
    return TaskPolicy.once(attempt);
  }

  /** What is thrown here Pawl logs, so only the kind of failure goes on. */
  @Override
  public TaskOutcome<AfterTurns.Command> perform(AfterTurns.Task task, TaskContext context) {
    var agentId = AgentTasks.agent(context);
    try {
      var events = history.apply(agentId).stream().map(Recorded::event).toList();
      summaries.afterTurn(new StoredPastTurns(type, agentId, TurnEvents.split(events), transcript));
    } catch (Exception | Error e) {
      // An Error too: Pawl would log it with its message, which may quote the turn.
      LOG.debug("{}/{}: the work after a turn failed", type.value(), agentId.value(), e);
      throw new AgentTasks.Unquoted(e);
    }
    return TaskOutcome.tell(new AfterTurns.Command.Finished());
  }

  @Override
  public Optional<AfterTurns.Command> onAbandoned(
      AbandonedTask<AfterTurns.Task> abandoned, TaskContext context) {
    LOG.warn(
        "{}/{}: the summaries contributor did not finish after a turn: {}",
        type.value(),
        AgentTasks.agent(context).value(),
        AgentTasks.why(abandoned));
    return Optional.of(new AfterTurns.Command.Finished());
  }
}
