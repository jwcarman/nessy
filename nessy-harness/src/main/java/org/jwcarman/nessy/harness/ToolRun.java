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
import java.util.function.Supplier;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolResult;

/**
 * One call of one tool: what was known when it started, and what it has changed since. The changes
 * are kept aside until {@link #saveAt} is called.
 */
final class ToolRun<F> implements ToolContext<F> {

  private final AgentId agentId;
  private final TurnId turn;
  private final Block.ToolCall toolCall;
  private final IdempotencyKey key;
  private final RecordFamily<F> family;
  private final Facts<F> facts;
  private final List<F> known;
  private final Changes<F> changes;
  private boolean closed;
  private String askedFor;

  /**
   * @param toolCall the very call that the tool is given, which tells its own parameters from those
   *     of a tool that it calls
   * @param family the harness's family of facts, or null if it has no knowledge
   * @param facts where they are saved, or null if it has no knowledge
   * @param known what was known when the call started
   */
  ToolRun(
      AgentId agentId,
      TurnId turn,
      Block.ToolCall toolCall,
      IdempotencyKey key,
      RecordFamily<F> family,
      Facts<F> facts,
      List<F> known) {
    this.agentId = agentId;
    this.turn = turn;
    this.toolCall = toolCall;
    this.key = key;
    this.family = family;
    this.facts = facts;
    this.changes = new Changes<>(family);
    this.known = List.copyOf(known);
  }

  @Override
  public AgentId agentId() {
    return agentId;
  }

  @Override
  public TurnId turn() {
    return turn;
  }

  @Override
  public IdempotencyKey idempotencyKey() {
    return key;
  }

  @Override
  public synchronized Knowledge<F> knowledge() {
    return new Known<>(changes.appliedTo(known));
  }

  /**
   * @throws IllegalArgumentException if the fact does not read back equal to what is written
   * @throws IllegalStateException if the tool has returned or thrown
   */
  @Override
  public synchronized void establish(F fact) {
    Objects.requireNonNull(fact, "fact");
    requireOpen();
    if (family == null) {
      throw new IllegalStateException("this agent has no knowledge");
    }
    // Written now, so that a fact that cannot be kept is refused while its tool can still hear it.
    changes.establish(fact);
  }

  /**
   * @throws IllegalArgumentException if the fact does not read back equal to what is written
   * @throws IllegalStateException if the tool has returned or thrown
   */
  @Override
  public synchronized void refute(F fact) {
    Objects.requireNonNull(fact, "fact");
    requireOpen();
    // Without a family nothing is known or saved, so there is nothing to refute.
    if (family != null) {
      changes.refute(fact);
    }
  }

  /**
   * Runs the tool where {@link ToolContexts#resolver()} finds this, and takes no more changes once
   * it has returned or thrown.
   */
  ToolResult call(Supplier<ToolResult> tool) {
    try {
      return ScopedValue.where(ToolContexts.RUNNING, this).call(tool::get);
    } finally {
      close();
    }
  }

  /**
   * @param resolving the call whose parameter is being filled in
   * @throws IllegalStateException unless the type is this harness's family of facts, which also
   *     marks this run if the parameter is one of its own tool's
   */
  synchronized void requireFamily(Class<?> wanted, Object resolving) {
    if (family == null || family.type() != wanted) {
      // A tool may have done its work before it calls another, which is given a call of its own.
      if (resolving == toolCall) {
        askedFor = wanted.getSimpleName();
      }
      throw new IllegalStateException(
          "this agent does not have facts of " + wanted.getSimpleName());
    }
  }

  /** Whether a parameter of this run's tool asked for facts this harness does not have. */
  synchronized boolean wrongFamily() {
    return askedFor != null;
  }

  /** The family that was asked for and is not this harness's. */
  synchronized Optional<String> askedFor() {
    return Optional.ofNullable(askedFor);
  }

  /** Saves the changes, as of the event they came with. Needs what {@link Facts#save} needs. */
  synchronized void saveAt(Seq at) {
    if (facts != null) {
      facts.save(agentId, at, turn, Optional.of(CallId.of(toolCall.id())), changes);
    }
  }

  private synchronized void close() {
    closed = true;
  }

  private void requireOpen() {
    if (closed) {
      throw new IllegalStateException("the call is over, and takes no more changes");
    }
  }
}
