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

/**
 * Gives what a turn came to, to whoever is owed it. It is called again until it returns, and does
 * nothing for a turn that owes nothing any more.
 */
final class OutcomeDelivery implements BiConsumer<AgentId, TurnId> {

  private final Owed owed;
  private final Contents contents;
  private final Function<AgentId, List<AgentEvent>> events;
  private final AnswerReading<?> reading;
  private final Function<AgentType, RunningTellHarness<?>> harnesses;

  /**
   * @param events everything that happened to an agent of the kind that owes
   * @param reading how that kind of agent's answers are read, or null if it is not a subagent
   * @param harnesses the harness of a type on this server, or null
   */
  OutcomeDelivery(
      Owed owed,
      Contents contents,
      Function<AgentId, List<AgentEvent>> events,
      AnswerReading<?> reading,
      Function<AgentType, RunningTellHarness<?>> harnesses) {
    this.owed = owed;
    this.contents = contents;
    this.events = events;
    this.reading = reading;
    this.harnesses = harnesses;
  }

  /**
   * @throws IllegalStateException if it cannot be delivered by this server, or was not taken
   */
  @Override
  public void accept(AgentId agentId, TurnId turn) {
    var recipient = owed.find(agentId, turn);
    if (recipient.isEmpty()) {
      return;
    }
    if (reading == null) {
      throw new IllegalStateException("this server does not have the subagent");
    }
    var call = CallRecipient.read(recipient.get());
    var parent = harnesses.apply(new AgentType(call.agentType()));
    if (parent == null) {
      throw new IllegalStateException("this server does not have the parent");
    }
    var stored = StoredAnswer.of(agentId, turn, events.apply(agentId), contents);
    parent.deliverToCall(
        IdempotencyKey.of(call.key()),
        reading.outcome(stored),
        stored.body(),
        () -> owed.remove(agentId, turn));
  }
}
