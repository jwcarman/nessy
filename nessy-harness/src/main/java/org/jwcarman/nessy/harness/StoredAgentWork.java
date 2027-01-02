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
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentStatus;
import org.jwcarman.nessy.api.AgentStatus.Activity;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.AgentWork;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.engine.agent.OutstandingAction;
import org.jwcarman.nessy.engine.core.AgentState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What the agents of one factory are doing, read on every call from what is saved: each agent's
 * state, its backlog, the approvals that were put off and the calls that wait for a subagent.
 * Nothing is locked.
 *
 * <p>An approval's row is read before the state of its agent, so that the state is no older than
 * the row. A row whose call the agent no longer waits for is not listed.
 *
 * <p>Subagents are found from the calls their parent waits for, since the id of a subagent is the
 * key of the call.
 *
 * <p>A failure that may pass is thrown to the reader. What can never be read is logged and left
 * out, an agent or a call at a time, so that it hides nothing else.
 */
final class StoredAgentWork implements AgentWork {

  /** The most waiting approvals one list holds. */
  static final int MAXIMUM_WAITING = 500;

  private static final Logger LOG = LoggerFactory.getLogger(StoredAgentWork.class);

  /** The longest waiting first. */
  private static final Comparator<ApprovalRequest> OLDEST_FIRST =
      Comparator.comparing(ApprovalRequest::askedAt)
          .thenComparing(request -> request.idempotencyKey().value());

  private final Map<AgentType, RunningTellHarness<?>> harnesses;

  private final int maximum;

  /**
   * @param harnesses those of the factory, as it makes them
   */
  StoredAgentWork(Map<AgentType, RunningTellHarness<?>> harnesses) {
    this(harnesses, MAXIMUM_WAITING);
  }

  /** With another maximum for a list, so that a test can reach it with few approvals. */
  StoredAgentWork(Map<AgentType, RunningTellHarness<?>> harnesses, int maximum) {
    this.harnesses = harnesses;
    this.maximum = maximum;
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
    if (state instanceof AgentState.Idle && queued == 0) {
      // The next input may have been taken between the two reads, which leaves nothing waiting and
      // a state from before its turn.
      state = harness.state(id);
    }
    return switch (state) {
      case AgentState.Terminal _ -> status(Activity.TERMINATED, queued, null);
      case AgentState.Idle _ ->
          status(queued == 0 ? Activity.IDLE : Activity.WORKING, queued, null);
      case AgentState.Inferring inferring -> status(Activity.WORKING, queued, inferring.turn());
      case AgentState.AwaitingActions awaiting -> {
        var waits = waits(harness, awaiting, requests(harness, id, awaiting, rows));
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
    return readable(
        harness,
        id,
        () -> {
          var rows = harness.approvals().putOff(id, Instant.now());
          if (!(harness.state(id) instanceof AgentState.AwaitingActions awaiting)) {
            return List.of();
          }
          return waits(harness, awaiting, harness.requests(id, awaiting, rows)).approvals();
        });
  }

  private static List<ApprovalRequest> requests(
      RunningTellHarness<?> harness,
      AgentId id,
      AgentState.AwaitingActions awaiting,
      List<ApprovalTasks.PutOff> rows) {
    return readable(harness, id, () -> harness.requests(id, awaiting, rows));
  }

  /** What is read of one agent, or nothing if it can never be read. */
  private static List<ApprovalRequest> readable(
      RunningTellHarness<?> harness, AgentId id, Supplier<List<ApprovalRequest>> read) {
    try {
      return read.get();
    } catch (RuntimeException e) {
      if (Failures.mayPass(e)) {
        throw e;
      }
      // Only the kind of failure: its message may quote the arguments.
      LOG.warn(
          "{}/{}: what this agent waits for cannot be read and is not listed ({})",
          harness.type().value(),
          id.value(),
          e.getClass().getName());
      return List.of();
    }
  }

  @Override
  public List<ApprovalRequest> waitingApprovals() {
    return oldest(harnesses.values().stream().flatMap(harness -> waiting(harness).stream()));
  }

  @Override
  public List<ApprovalRequest> waitingApprovals(AgentType type) {
    Objects.requireNonNull(type, "type");
    return oldest(waiting(HarnessFactory.require(harnesses, type)).stream());
  }

  private List<ApprovalRequest> oldest(Stream<ApprovalRequest> requests) {
    return requests.sorted(OLDEST_FIRST).limit(maximum).toList();
  }

  /**
   * The approvals of the agents of one type, read a page of rows at a time until the maximum is
   * reached or there are no more. Rows that are not listed leave room for later ones.
   */
  private List<ApprovalRequest> waiting(RunningTellHarness<?> harness) {
    var now = Instant.now();
    List<ApprovalRequest> found = new ArrayList<>();
    Optional<ApprovalTasks.PutOff> after = Optional.empty();
    boolean more = true;
    while (more && found.size() < maximum) {
      var page = harness.approvals().putOff(now, after, maximum);
      page.stream()
          .collect(Collectors.groupingBy(ApprovalTasks.PutOff::agentId))
          .forEach((agentId, rows) ->
              found.addAll(
                  readable(
                      harness,
                      agentId,
                      () -> harness.requests(agentId, harness.state(agentId), rows))));
      more = page.size() == maximum;
      after = page.stream().reduce((_, last) -> last);
    }
    return found;
  }
}
