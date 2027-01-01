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
import java.util.function.BiConsumer;
import java.util.function.Function;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Gives what a turn came to, to whoever is owed it. It is called again until it returns, and does
 * nothing for a turn that owes nothing any more.
 */
final class OutcomeDelivery implements BiConsumer<AgentId, TurnId> {

  /** The agent that was to be given an outcome did not take it. */
  static final class NotTaken extends IllegalStateException {
    NotTaken() {
      super("the outcome was not taken");
    }
  }

  private static final Logger LOG = LoggerFactory.getLogger(OutcomeDelivery.class);

  private final AgentType type;
  private final Owed owed;
  private final Contents contents;
  private final Function<AgentId, List<AgentEvent>> events;
  private final AnswerReading<?> reading;
  private final Function<AgentType, RunningTellHarness<?>> harnesses;

  /**
   * @param type the kind of agent that owes
   * @param events everything that happened to an agent of the kind that owes
   * @param reading how that kind of agent's answers are read, or null if it is not a subagent
   * @param harnesses the harness of a type on this server, or null
   */
  OutcomeDelivery(
      AgentType type,
      Owed owed,
      Contents contents,
      Function<AgentId, List<AgentEvent>> events,
      AnswerReading<?> reading,
      Function<AgentType, RunningTellHarness<?>> harnesses) {
    this.type = type;
    this.owed = owed;
    this.contents = contents;
    this.events = events;
    this.reading = reading;
    this.harnesses = harnesses;
  }

  /**
   * @throws IllegalStateException if it cannot be delivered by this server, or was not taken. A
   *     warning says which.
   */
  @Override
  public void accept(AgentId agentId, TurnId turn) {
    var recipient = owed.find(agentId, turn);
    if (recipient.isEmpty()) {
      return;
    }
    var call = CallRecipient.read(recipient.get());
    var parentType = new AgentType(call.agentType());
    if (reading == null) {
      throw warned(parentType, new IllegalStateException("this server does not have the subagent"));
    }
    var parent = harnesses.apply(parentType);
    if (parent == null) {
      throw warned(parentType, new IllegalStateException("this server does not have the parent"));
    }
    var stored = StoredAnswer.of(agentId, turn, events.apply(agentId), contents);
    try {
      parent.deliverToCall(
          IdempotencyKey.of(call.key()),
          reading.outcome(stored),
          stored.body(),
          () -> owed.remove(agentId, turn));
    } catch (NotTaken refusal) {
      throw warned(parentType, refusal);
    }
  }

  /** Logs why an outcome stays owed, which Pawl's own log does not say. */
  private IllegalStateException warned(AgentType parent, IllegalStateException refusal) {
    LOG.warn(
        "an outcome of the subagent {} for its parent {} is to be tried again: {}",
        type.value(),
        parent.value(),
        refusal.getMessage());
    return refusal;
  }
}
