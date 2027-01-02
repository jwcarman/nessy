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
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentStatus;
import org.jwcarman.nessy.api.AgentStatus.Activity;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.AgentWork;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.engine.agent.OutstandingAction;
import org.jwcarman.nessy.engine.core.AgentState;

/**
 * What the agents of one factory are doing, read on every call from what is saved: each agent's
 * state, its backlog, the approvals that were put off and the calls that wait for a subagent.
 * Nothing is locked.
 *
 * <p>An approval's row is read before the state of its agent, so that the state is no older than
 * the row. A row whose call the agent no longer waits for is not listed.
 *
 * <p>Subagents are found from the calls their parent waits for, since the id of a subagent is the
 * key of the call. So no read looks at more agents than it reports on.
 */
final class StoredAgentWork implements AgentWork {

  /** The longest waiting first. */
  private static final Comparator<ApprovalRequest> OLDEST_FIRST =
      Comparator.comparing(ApprovalRequest::askedAt)
          .thenComparing(request -> request.idempotencyKey().value());

  private final Map<AgentType, RunningTellHarness<?>> harnesses;

  /**
   * @param harnesses those of the factory, as it makes them
   */
  StoredAgentWork(Map<AgentType, RunningTellHarness<?>> harnesses) {
    this.harnesses = harnesses;
  }

  /**
   * What is waited for below an agent's calls.
   *
   * @param approvals the agent's own and those of its subagents
   * @param toolCalls how many of its own calls wait for a subagent
   * @param onlyPeople whether every call it waits for waits for a person, here or below
   */
  private record Waits(List<ApprovalRequest> approvals, int toolCalls, boolean onlyPeople) {}

  @Override
  public AgentStatus status(AgentType type, AgentId id) {
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(id, "id");
    var harness = HarnessFactory.require(harnesses, type);
    var rows = harness.approvals().putOff(id, Instant.now());
    var state = harness.state(id);
    var queued = harness.queued(id);
    return switch (state) {
      case AgentState.Terminal _ -> status(Activity.TERMINATED, queued, null);
      case AgentState.Idle _ ->
          status(queued == 0 ? Activity.IDLE : Activity.WORKING, queued, null);
      case AgentState.Inferring inferring -> status(Activity.WORKING, queued, inferring.turn());
      case AgentState.AwaitingActions awaiting -> {
        var waits = waits(harness, awaiting, harness.requests(id, awaiting, rows));
        yield new AgentStatus(
            waits.onlyPeople() ? Activity.WAITING : Activity.WORKING,
            queued,
            Optional.of(awaiting.turn()),
            waits.approvals().stream().sorted(OLDEST_FIRST).toList(),
            waits.toolCalls());
      }
    };
  }

  private static AgentStatus status(Activity activity, int queued, TurnId turn) {
    return new AgentStatus(activity, queued, Optional.ofNullable(turn), List.of(), 0);
  }

  private static Waits waits(
      RunningTellHarness<?> harness,
      AgentState.AwaitingActions awaiting,
      List<ApprovalRequest> own) {
    var asked = own.stream().map(ApprovalRequest::idempotencyKey).collect(Collectors.toSet());
    List<ApprovalRequest> approvals = new ArrayList<>(own);
    int toolCalls = 0;
    boolean onlyPeople = true;
    for (OutstandingAction call : awaiting.outstanding().values()) {
      if (call.phase() == OutstandingAction.Phase.AWAITING_APPROVAL) {
        onlyPeople &= asked.contains(call.idempotencyKey());
        continue;
      }
      var subagent = harness.subagentCalls().find(call.toolName().value());
      if (subagent.isEmpty() || harness.subagentCalls().waiting(call.idempotencyKey()).isEmpty()) {
        onlyPeople = false;
        continue;
      }
      toolCalls++;
      var below = approvalsOf(subagent.get().agents(), new AgentId(call.idempotencyKey().value()));
      onlyPeople &= !below.isEmpty();
      approvals.addAll(below);
    }
    return new Waits(approvals, toolCalls, onlyPeople);
  }

  /** The approvals an agent waits for, its subagents' included. */
  private static List<ApprovalRequest> approvalsOf(RunningTellHarness<?> harness, AgentId id) {
    var rows = harness.approvals().putOff(id, Instant.now());
    if (!(harness.state(id) instanceof AgentState.AwaitingActions awaiting)) {
      return List.of();
    }
    return waits(harness, awaiting, harness.requests(id, awaiting, rows)).approvals();
  }

  @Override
  public List<ApprovalRequest> waitingApprovals() {
    return harnesses.values().stream()
        .flatMap(harness -> waiting(harness).stream())
        .sorted(OLDEST_FIRST)
        .toList();
  }

  @Override
  public List<ApprovalRequest> waitingApprovals(AgentType type) {
    Objects.requireNonNull(type, "type");
    return waiting(HarnessFactory.require(harnesses, type)).stream().sorted(OLDEST_FIRST).toList();
  }

  /** The approvals of the agents of one type, each agent's events read once. */
  private static List<ApprovalRequest> waiting(RunningTellHarness<?> harness) {
    return harness.approvals().putOff(Instant.now()).stream()
        .collect(Collectors.groupingBy(ApprovalTasks.PutOff::agentId))
        .entrySet()
        .stream()
        .flatMap(agent ->
            harness
                .requests(agent.getKey(), harness.state(agent.getKey()), agent.getValue())
                .stream())
        .toList();
  }
}
