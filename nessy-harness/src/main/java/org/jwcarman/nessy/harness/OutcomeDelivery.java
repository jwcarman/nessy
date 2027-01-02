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
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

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

  /** Where the outcomes of one kind of agent go, and how each is taken off what is owed. */
  interface Destination {

    /**
     * @param stored reads what the turn came to
     * @param settled notes that nothing is owed any more, in the transaction that is open then
     * @throws IllegalStateException if it was not delivered, so that it is tried again
     */
    void deliver(
        Delivery delivery,
        StoredRecipient recipient,
        Supplier<StoredAnswer> stored,
        Runnable settled);
  }

  private static final Logger LOG = LoggerFactory.getLogger(OutcomeDelivery.class);

  private final AgentType type;
  private final Owed owed;
  private final Contents contents;
  private final Function<AgentId, List<AgentEvent>> events;
  private final Destination destination;

  /**
   * @param type the kind of agent that owes
   * @param events everything that happened to an agent of the kind that owes
   */
  OutcomeDelivery(
      AgentType type,
      Owed owed,
      Contents contents,
      Function<AgentId, List<AgentEvent>> events,
      Destination destination) {
    this.type = type;
    this.owed = owed;
    this.contents = contents;
    this.events = events;
    this.destination = destination;
  }

  /**
   * @throws IllegalStateException if it cannot be delivered by this server, or was not taken. A
   *     warning or an error says which.
   */
  @Override
  public void accept(AgentId agentId, TurnId turn) {
    var recipient = find(agentId, turn);
    if (recipient.isEmpty()) {
      return;
    }
    var key = type.value() + "/" + agentId.value() + "/" + turn.value();
    destination.deliver(
        new Delivery(agentId, turn, key),
        recipient.get(),
        () -> StoredAnswer.of(agentId, turn, events.apply(agentId), contents),
        () -> owed.remove(agentId, turn));
  }

  private Optional<StoredRecipient> find(AgentId agentId, TurnId turn) {
    try {
      return owed.find(agentId, turn);
    } catch (RuntimeException e) {
      // A database or a key service that is down says so itself, and is soon back.
      if (!Failures.mayPass(e)) {
        unreadable(type, e.getClass().getSimpleName());
      }
      throw e;
    }
  }

  private static void unreadable(AgentType type, String why) {
    LOG.error(
        "an outcome of {} stays owed, to be tried again, as its recipient cannot be read: {}",
        type.value(),
        why);
  }

  /**
   * For agents that are only told, which owe nothing. An outcome can still come to such a server
   * while others run the same type of agent as another kind.
   */
  static Destination nowhere(AgentType type) {
    return (delivery, recipient, stored, settled) -> {
      throw elsewhere(type, recipient);
    };
  }

  /** Logs that an outcome is for a server that runs these agents as another kind. */
  private static IllegalStateException elsewhere(AgentType type, StoredRecipient recipient) {
    if (StoredRecipient.CALL.equals(recipient.kind())) {
      return warned(
          type,
          new AgentType(CallRecipient.read(recipient).agentType()),
          new IllegalStateException("this server does not have the subagent"));
    }
    var refusal = new IllegalStateException("this server does not have the handler");
    LOG.warn("an outcome of {} is to be tried again: {}", type.value(), refusal.getMessage());
    return refusal;
  }

  /**
   * For a subagent: the call that asked is given the outcome, all in one transaction.
   *
   * @param reading how the subagent's answers are read
   * @param harnesses the harness of a type on this server, or null
   */
  static Destination toCall(
      AgentType type,
      AnswerReading<?> reading,
      Function<AgentType, RunningTellHarness<?>> harnesses) {
    return (delivery, recipient, stored, settled) -> {
      if (!StoredRecipient.CALL.equals(recipient.kind())) {
        throw elsewhere(type, recipient);
      }
      var call = CallRecipient.read(recipient);
      var parentType = new AgentType(call.agentType());
      var parent = harnesses.apply(parentType);
      if (parent == null) {
        throw warned(
            type, parentType, new IllegalStateException("this server does not have the parent"));
      }
      var answer = stored.get();
      try {
        parent.deliverToCall(
            IdempotencyKey.of(call.key()), reading.outcome(answer), answer.body(), settled);
      } catch (NotTaken refusal) {
        throw warned(type, parentType, refusal);
      }
    };
  }

  /**
   * For agents that are asked, on the way to the application: what is owed is handed to where it is
   * delivered from, and stays owed until that is done.
   */
  static Destination toDeliveries(AgentType type, Consumer<Delivery> handOver) {
    return (delivery, recipient, stored, settled) -> {
      if (StoredRecipient.CALL.equals(recipient.kind())) {
        throw elsewhere(type, recipient);
      }
      handOver.accept(delivery);
    };
  }

  /**
   * For agents that are asked: the application's handler is called with no transaction open, and
   * what was owed is removed once it has returned.
   */
  static <R, O> Destination toApplication(
      AgentType type,
      RecordFamily<R> recipients,
      AnswerReading<O> reading,
      OutcomeHandler<R, O> handler,
      TransactionTemplate transactions) {
    return (delivery, recipient, stored, settled) -> {
      if (StoredRecipient.CALL.equals(recipient.kind())) {
        throw elsewhere(type, recipient);
      }
      try {
        R to = read(type, recipients, recipient);
        handler.deliver(to, reading.outcome(stored.get()), delivery);
      } catch (Error e) {
        // Pawl would log it with its message, which may quote the recipient.
        throw new AgentTasks.Unquoted(e);
      }
      transactions.executeWithoutResult(status -> settled.run());
    };
  }

  private static <R> R read(AgentType type, RecordFamily<R> recipients, StoredRecipient stored) {
    try {
      return recipients.read(stored.body());
    } catch (RecordFamily.UnreadableRecord e) {
      // It says the type's name and nothing of what was stored.
      unreadable(type, e.getMessage());
      throw e;
    }
  }

  /** Logs why an outcome stays owed, which Pawl's own log does not say. */
  private static IllegalStateException warned(
      AgentType type, AgentType parent, IllegalStateException refusal) {
    LOG.warn(
        "an outcome of the subagent {} for its parent {} is to be tried again: {}",
        type.value(),
        parent.value(),
        refusal.getMessage());
    return refusal;
  }
}
