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
package org.jwcarman.nessy.test;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentStatus;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.ReplyOutcome;
import org.jwcarman.nessy.harness.HarnessFactory;
import org.jwcarman.varve.Turn;

/**
 * One agent, for a test to wait for and to answer the approvals of. It reads only what its {@link
 * HarnessFactory} offers, and answers through {@code replies()}.
 *
 * <p>A call that waits looks again every 20 milliseconds, for 10 seconds unless {@link #within}
 * says otherwise. Out of time is an {@link AssertionError} that says what the agent was doing: its
 * activity, how many inputs wait, and the names of the tools that wait for approval.
 *
 * <p>No work is done until the factory is started. Until then an agent that was told something
 * looks as if it is working.
 *
 * <p>An input told in a transaction that has not committed is not worked on, so a test must not be
 * {@code @Transactional}.
 *
 * <p>Some things come after a turn has ended: the outcome of an {@code ask}, the turn's trajectory,
 * its summary, and what listeners are told. A test waits for those itself.
 */
public final class TestAgent {

  private static final Duration USUAL = Duration.ofSeconds(10);
  private static final long LOOK_EVERY_MILLIS = 20;

  private final HarnessFactory factory;
  private final AgentType type;
  private final AgentId id;
  private final Duration duration;

  private TestAgent(HarnessFactory factory, AgentType type, AgentId id, Duration duration) {
    this.factory = factory;
    this.type = type;
    this.id = id;
    this.duration = duration;
  }

  /** The agent of this type and id, among those of this factory. */
  public static TestAgent of(HarnessFactory factory, AgentType type, AgentId id) {
    Objects.requireNonNull(factory, "factory");
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(id, "id");
    return new TestAgent(factory, type, id, USUAL);
  }

  /** The same agent, waiting this long in place of 10 seconds. */
  public TestAgent within(Duration duration) {
    Objects.requireNonNull(duration, "duration");
    return new TestAgent(factory, type, id, duration);
  }

  /**
   * Waits until the agent has an approval request waiting, and returns the oldest. Those of its
   * subagents are found too.
   */
  public ApprovalRequest awaitApproval() {
    return await("no approval request", status -> status.waitingApprovals().stream().findFirst());
  }

  /**
   * Approves the request, naming nobody as the one who did.
   *
   * @throws AssertionError if nothing waits for this answer
   */
  public void approve(ApprovalRequest request) {
    answer(request, ApprovalResult.approved());
  }

  /**
   * Denies the request, naming nobody as the one who did.
   *
   * @throws AssertionError if nothing waits for this answer
   */
  public void deny(ApprovalRequest request, String reason) {
    answer(request, ApprovalResult.denied(reason));
  }

  /**
   * Waits until the agent is idle with no input waiting, and returns its last turn. An agent that
   * was never told anything has no turn, so waiting for one runs out of time.
   */
  public Turn awaitTurn() {
    return await("no turn that is over", this::lastTurn);
  }

  /**
   * Waits as {@link #awaitTurn} does, and returns the text of the answer.
   *
   * @throws AssertionError also if the last turn was refused or failed
   */
  public String awaitAnswer() {
    var result = awaitTurn().result().orElseThrow();
    return switch (result) {
      case Turn.Result.Answered answered -> answered.text();
      case Turn.Result.Refused _ -> throw noAnswer("was refused");
      case Turn.Result.Failed _ -> throw noAnswer("failed");
    };
  }

  private Optional<Turn> lastTurn(AgentStatus status) {
    if (status.activity() != AgentStatus.Activity.IDLE) {
      return Optional.empty();
    }
    var turns = factory.turns(type, id);
    // An input told since the status was read may have begun a turn that is not over.
    return turns.isEmpty()
        ? Optional.empty()
        : Optional.of(turns.lastEntry().getValue()).filter(turn -> turn.result().isPresent());
  }

  private void answer(ApprovalRequest request, ApprovalResult result) {
    var outcome =
        factory
            .replies()
            .approve(request.agentType(), request.agentId(), request.idempotencyKey(), result);
    if (outcome instanceof ReplyOutcome.Ignored) {
      throw new AssertionError(
          "no approval of "
              + request.toolName().value()
              + " waits any more for "
              + name(request.agentType(), request.agentId()));
    }
  }

  private <T> T await(String missing, Function<AgentStatus, Optional<T>> look) {
    long end = System.nanoTime() + duration.toNanos();
    while (true) {
      var status = factory.work().status(type, id);
      var found = look.apply(status);
      if (found.isPresent()) {
        return found.get();
      }
      if (System.nanoTime() - end >= 0) {
        throw outOfTime(missing, status);
      }
      pause();
    }
  }

  /** What the agent was doing, and nothing of what was said to it or by it. */
  private AssertionError outOfTime(String missing, AgentStatus status) {
    var tools =
        status.waitingApprovals().stream()
            .map(request -> request.toolName().value())
            .collect(Collectors.joining(", "));
    return new AssertionError(
        missing
            + " after "
            + duration
            + ": "
            + name(type, id)
            + " is "
            + status.activity()
            + ", inputs waiting: "
            + status.queued()
            + ", tools waiting for approval: "
            + (tools.isEmpty() ? "none" : tools));
  }

  private AssertionError noAnswer(String how) {
    return new AssertionError("the last turn of " + name(type, id) + " " + how);
  }

  private static String name(AgentType type, AgentId id) {
    return type.value() + "/" + id.value();
  }

  private static void pause() {
    try {
      Thread.sleep(LOOK_EVERY_MILLIS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted while waiting for an agent", e);
    }
  }
}
