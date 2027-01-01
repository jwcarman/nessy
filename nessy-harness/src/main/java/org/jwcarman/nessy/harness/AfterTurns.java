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
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.pawl.Decider;
import org.jwcarman.pawl.Decision;

/**
 * The rules for the work after the turns of one agent: one at a time, and once more when turns
 * ended meanwhile, however many did. They are a state machine of their own, whose instance id is
 * the agent's.
 */
final class AfterTurns
    implements Decider<AfterTurns.State, AfterTurns.Command, AfterTurns.Event, AfterTurns.Task> {

  /** How much of this work runs at once for an agent type on one server. */
  static final int AT_ONCE = 5;

  private static final String SUFFIX = " after turns";

  /**
   * What the state machine of an agent type is called.
   *
   * @throws IllegalArgumentException if the type's name ends as these names do, so that its agents
   *     would share a name with the work of another type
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

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  @JsonSubTypes({
    @JsonSubTypes.Type(value = State.Idle.class, name = "idle"),
    @JsonSubTypes.Type(value = State.Working.class, name = "working")
  })
  sealed interface State {

    record Idle() implements State {}

    /**
     * @param again whether a turn ended since the work began
     */
    record Working(boolean again) implements State {}
  }

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  @JsonSubTypes({
    @JsonSubTypes.Type(value = Command.TurnEnded.class, name = "turn-ended"),
    @JsonSubTypes.Type(value = Command.Finished.class, name = "finished")
  })
  sealed interface Command {

    record TurnEnded() implements Command {}

    /** The work is over, whether or not it did what it was to do. */
    record Finished() implements Command {}
  }

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  @JsonSubTypes({
    @JsonSubTypes.Type(value = Event.Began.class, name = "began"),
    @JsonSubTypes.Type(value = Event.AnotherEnded.class, name = "another-ended"),
    @JsonSubTypes.Type(value = Event.Stopped.class, name = "stopped")
  })
  sealed interface Event {

    record Began() implements Event {}

    record AnotherEnded() implements Event {}

    record Stopped() implements Event {}
  }

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  @JsonSubTypes(@JsonSubTypes.Type(value = Task.Work.class, name = "work"))
  sealed interface Task {

    /** Do the work that is due after a turn. */
    record Work() implements Task {}
  }

  /** No work runs after the turns of a new agent, whatever its id. */
  static State initial(String instanceId) {
    return new State.Idle();
  }

  @Override
  public Decision<Event, Task> decide(State state, Command command, Instant now) {
    return switch (state) {
      case State.Idle() ->
          switch (command) {
            case Command.TurnEnded() -> begin();
            case Command.Finished() -> ignore();
          };
      case State.Working(var again) ->
          switch (command) {
            case Command.TurnEnded() -> again ? ignore() : happened(new Event.AnotherEnded());
            case Command.Finished() -> again ? begin() : happened(new Event.Stopped());
          };
    };
  }

  static State apply(State state, Event event) {
    return switch (event) {
      case Event.Began() -> new State.Working(false);
      case Event.AnotherEnded() -> new State.Working(true);
      case Event.Stopped() -> new State.Idle();
    };
  }

  private Decision<Event, Task> begin() {
    return happened(new Event.Began()).perform(new Task.Work());
  }
}
