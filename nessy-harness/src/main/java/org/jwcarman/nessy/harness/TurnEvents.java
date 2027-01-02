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

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest;
import org.jwcarman.nessy.inference.Failure;

/** One turn's events, oldest first, the one that started it included. */
record TurnEvents(TurnId id, List<AgentEvent> events) {

  /**
   * A model call that left a record of what it was shown.
   *
   * @param replied whether the model answered or asked for actions, so that a size missing here
   *     says the vendor does not report it. A refusal says nothing: some vendors turn a prompt away
   *     with no usage.
   */
  record Call(TurnId turn, Usage usage, InferenceRequestManifest manifest, boolean replied) {}

  TurnEvents {
    events = List.copyOf(events);
  }

  /** An agent's events as its turns, oldest first. */
  static List<TurnEvents> split(List<AgentEvent> events) {
    List<TurnEvents> turns = new ArrayList<>();
    List<AgentEvent> its = new ArrayList<>();
    TurnId id = null;
    for (AgentEvent event : events) {
      if (event instanceof AgentEvent.TurnStarted started) {
        if (id != null) {
          turns.add(new TurnEvents(id, its));
        }
        id = started.turn();
        its = new ArrayList<>();
        its.add(event);
      } else if (!(event instanceof AgentEvent.Terminated)) {
        // Termination is part of the agent's life and of none of its turns.
        if (id == null) {
          throw new IllegalStateException(
              event.getClass().getSimpleName() + " with no turn open at " + event.seq());
        }
        its.add(event);
      }
    }
    if (id != null) {
      turns.add(new TurnEvents(id, its));
    }
    return List.copyOf(turns);
  }

  boolean over() {
    return events.stream()
        .anyMatch(event ->
            event instanceof AgentEvent.InferenceAnswered
                || event instanceof AgentEvent.InferenceRefused
                || event instanceof AgentEvent.InferenceFailed
                || event instanceof AgentEvent.TurnStopped);
  }

  /**
   * Whether the model refused the turn, or a call of it failed in a way that the same call would
   * again. Such a turn is never sent again, or every later call might fail too. One whose input
   * could not be used made no call, so it has no record of one and may be shown.
   */
  boolean rejected() {
    return events.stream()
        .anyMatch(event ->
            event instanceof AgentEvent.InferenceRefused
                || (event instanceof AgentEvent.InferenceFailed failed
                    && failed.failure() instanceof Failure.Permanent
                    && failed.manifest().isPresent()));
  }

  /**
   * Whether a model may be shown this turn: it is over and was not rejected. A run of turns in a
   * call's record stands for the turns between its ends that pass this test, so changing it changes
   * what saved records mean.
   */
  boolean mayBeShown() {
    return over() && !rejected();
  }

  /** The calls that hold a record, in order, failed and retried attempts included. */
  List<Call> calls() {
    return events.stream().flatMap(event -> call(event).stream()).toList();
  }

  private Optional<Call> call(AgentEvent event) {
    return switch (event) {
      case AgentEvent.InferenceAnswered e -> call(e.usage(), e.manifest(), true);
      case AgentEvent.InferenceRefused e -> call(e.usage(), e.manifest(), false);
      case AgentEvent.InferenceFailed e -> call(e.usage(), e.manifest(), false);
      case AgentEvent.InferenceAttempted e -> call(e.usage(), e.manifest(), false);
      case AgentEvent.ActionsRequested e -> call(e.usage(), e.manifest(), true);
      case AgentEvent.TurnStarted _,
          AgentEvent.TurnStopped _,
          AgentEvent.ToolApproved _,
          AgentEvent.ToolDenied _,
          AgentEvent.ToolSucceeded _,
          AgentEvent.ToolFailed _,
          AgentEvent.ApprovalDeferred _,
          AgentEvent.ToolDeferred _,
          AgentEvent.Terminated _ ->
          Optional.empty();
    };
  }

  private Optional<Call> call(
      Usage usage, Optional<InferenceRequestManifest> manifest, boolean replied) {
    return manifest.map(shown -> new Call(id, usage, shown, replied));
  }
}
