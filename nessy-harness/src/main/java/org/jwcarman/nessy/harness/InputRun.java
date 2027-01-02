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
import java.util.function.BiConsumer;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;

/**
 * The facts found in one new input. The changes are kept aside until {@link #saveAt} is called.
 * What is known is read only when it is needed, and once.
 */
final class InputRun<F> implements InputContext<F> {

  private final AgentId agentId;
  private final TurnId turn;
  private final RecordFamily<F> family;
  private final Facts<F> facts;
  private final Changes<F> changes;
  private List<F> known;
  private boolean closed;

  /**
   * @param turn the turn that the input will start
   */
  InputRun(AgentId agentId, TurnId turn, RecordFamily<F> family, Facts<F> facts) {
    this.agentId = agentId;
    this.turn = turn;
    this.family = family;
    this.facts = facts;
    this.changes = new Changes<>(family);
  }

  @Override
  public AgentId agentId() {
    return agentId;
  }

  @Override
  public TurnId turn() {
    return turn;
  }

  /**
   * @throws RecordFamily.UnreadableRecord if a fact that is still known cannot be read
   */
  @Override
  public synchronized Knowledge<F> knowledge() {
    // Once cleared, what was stored does not count, so it is not read.
    return new Known<>(changes.appliedTo(changes.cleared() ? List.of() : known()));
  }

  /**
   * @throws IllegalArgumentException if the fact does not read back equal to what is written
   * @throws IllegalStateException if the facts have been found
   */
  @Override
  public synchronized void establish(F fact) {
    Objects.requireNonNull(fact, "fact");
    requireOpen();
    changes.establish(fact);
  }

  /**
   * @throws IllegalArgumentException if the fact does not read back equal to what is written
   * @throws IllegalStateException if the facts have been found
   */
  @Override
  public synchronized void refute(F fact) {
    Objects.requireNonNull(fact, "fact");
    requireOpen();
    changes.refute(fact);
  }

  /**
   * @throws IllegalStateException if the facts have been found
   */
  @Override
  public synchronized void clearKnowledge() {
    requireOpen();
    changes.clear();
  }

  /**
   * Has the facts of the input found, and takes no more changes afterwards.
   *
   * @throws RecordFamily.UnreadableRecord if the changes need what is known and it cannot be read
   */
  <I> void find(I input, BiConsumer<I, InputContext<F>> finder) {
    try {
      finder.accept(input, this);
    } finally {
      close();
    }
    readWhatSavingNeeds();
  }

  /** Saves the changes, as of the event they came with. Needs what {@link Facts#save} needs. */
  synchronized void saveAt(Seq at) {
    facts.save(agentId, at, turn, Optional.empty(), changes);
  }

  /**
   * Read now, so that a fact that cannot be read is found while this is still the input's fault.
   */
  private synchronized void readWhatSavingNeeds() {
    if (!changes.isEmpty() && !changes.cleared()) {
      known();
    }
  }

  private List<F> known() {
    if (known == null) {
      known = facts.read(agentId).knownNow();
    }
    return known;
  }

  private synchronized void close() {
    closed = true;
  }

  private void requireOpen() {
    if (closed) {
      throw new IllegalStateException("the facts have been found, and take no more changes");
    }
  }
}
