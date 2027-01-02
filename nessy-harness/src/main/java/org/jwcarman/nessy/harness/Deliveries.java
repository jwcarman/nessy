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

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.pawl.Decider;
import org.jwcarman.pawl.Decision;

/**
 * The rules for handing one agent's outcomes to the application: each turn that is handed over is
 * delivered by a task of its own, and one handed over again while it is still waiting changes
 * nothing. They are a state machine of their own, whose instance id is the agent's, so that a
 * handler that hangs takes up none of the room the agents work in.
 */
final class Deliveries
    implements Decider<Deliveries.State, Deliveries.Command, Deliveries.Event, Deliveries.Task> {

  /** How many handlers run at once for an agent type on one server. */
  static final int AT_ONCE = 10;

  private static final String SUFFIX = " deliveries";

  /**
   * What the state machine of an agent type is called.
   *
   * @throws IllegalArgumentException if the type's name ends as these names do
   */
  static String nameFor(AgentType type) {
    requireOwnName(type);
    return type.value() + SUFFIX;
  }

  /**
   * @throws IllegalArgumentException as {@link #nameFor} does
   */
  static void requireOwnName(AgentType type) {
    if (type.value().endsWith(SUFFIX)) {
      throw new IllegalArgumentException(
          type.value() + ": an agent type may not end in \"" + SUFFIX + "\"");
    }
  }

  /**
   * @param waiting the turns whose outcomes are still to be delivered
   */
  record State(Set<TurnId> waiting) {}

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  @JsonSubTypes({
    @JsonSubTypes.Type(value = Command.HandedOver.class, name = "handed-over"),
    @JsonSubTypes.Type(value = Command.Finished.class, name = "finished")
  })
  sealed interface Command {

    record HandedOver(TurnId turn) implements Command {}

    /** The turn's delivery is over, whether the handler took it or it was given up on. */
    record Finished(TurnId turn) implements Command {}
  }

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  @JsonSubTypes({
    @JsonSubTypes.Type(value = Event.Waiting.class, name = "waiting"),
    @JsonSubTypes.Type(value = Event.Over.class, name = "over")
  })
  sealed interface Event {

    record Waiting(TurnId turn) implements Event {}

    record Over(TurnId turn) implements Event {}
  }

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  @JsonSubTypes(@JsonSubTypes.Type(value = Task.Deliver.class, name = "deliver"))
  sealed interface Task {

    /** Call the application's handler with what a turn came to. */
    record Deliver(TurnId turn) implements Task {}
  }

  /** Nothing waits to be delivered for a new agent, whatever its id. */
  static State initial(String instanceId) {
    return new State(Set.of());
  }

  @Override
  public Decision<Event, Task> decide(State state, Command command, Instant now) {
    return switch (command) {
      case Command.HandedOver(var turn) ->
          state.waiting().contains(turn)
              ? ignore()
              : happened(new Event.Waiting(turn)).perform(new Task.Deliver(turn));
      case Command.Finished(var turn) ->
          state.waiting().contains(turn) ? happened(new Event.Over(turn)) : ignore();
    };
  }

  static State apply(State state, Event event) {
    var waiting = new HashSet<>(state.waiting());
    switch (event) {
      case Event.Waiting(var turn) -> waiting.add(turn);
      case Event.Over(var turn) -> waiting.remove(turn);
    }
    return new State(waiting);
  }
}
