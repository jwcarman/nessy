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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.backend.event.ActionRequest;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.varve.Section;

/**
 * What the model is told of the tools it called in turns that were refused, or that failed for
 * good. Such a turn is left out of what it is shown, and what its tools did still stands. Only
 * their names and how each came out are said, all of it out of the agent's events.
 */
final class RefusedTurns {

  /** The kind of the section that says it, in the state. */
  static final String KIND = "refused-turns";

  private static final int NEWEST = 10;

  private static final String HEADER =
      "You no longer see some earlier messages, because a request with them in it was refused or failed."
          + " While working on them you called these tools, oldest first. What they did still"
          + " stands:";
  private static final String EARLIER = "There were earlier ones too.";

  private static final String NO_RESULT = "no result";

  /** One call, and how it came out. */
  private record Called(String tool, String outcome) {}

  private RefusedTurns() {}

  /**
   * @param underWay the turn under way, which is not told of
   * @param events everything that has happened to the agent
   */
  static Optional<Section> section(TurnId underWay, List<AgentEvent> events) {
    var calls =
        TurnEvents.split(events).stream()
            .filter(turn -> !turn.id().equals(underWay) && turn.rejected())
            .flatMap(turn -> calls(turn).stream())
            // The model made up a name of any other form, and it may say anything.
            .filter(call -> ShownContext.NAME.matcher(call.tool()).matches())
            .toList();
    if (calls.isEmpty()) {
      return Optional.empty();
    }
    var text = new StringBuilder(HEADER);
    calls
        .subList(Math.max(0, calls.size() - NEWEST), calls.size())
        .forEach(
            call -> text.append("\n- ").append(call.tool()).append(": ").append(call.outcome()));
    if (calls.size() > NEWEST) {
      text.append('\n').append(EARLIER);
    }
    return Optional.of(new Section(KIND, text.toString()));
  }

  /** The turn's calls, in the order asked. */
  private static List<Called> calls(TurnEvents turn) {
    List<Called> calls = new ArrayList<>();
    // Where each call of the newest request is. A later request may use an id again.
    Map<CallId, Integer> asked = new LinkedHashMap<>();
    for (AgentEvent event : turn.events()) {
      switch (event) {
        case AgentEvent.ActionsRequested requested -> {
          asked.clear();
          for (ActionRequest action : requested.actions()) {
            switch (action) {
              case ActionRequest.ToolCall call -> {
                asked.put(call.id(), calls.size());
                calls.add(new Called(call.name().value(), NO_RESULT));
              }
            }
          }
        }
        case AgentEvent.ToolSucceeded e -> cameOut(calls, asked.get(e.callId()), "succeeded");
        case AgentEvent.ToolFailed e -> cameOut(calls, asked.get(e.callId()), failure(e));
        case AgentEvent.ToolDenied e -> cameOut(calls, asked.get(e.callId()), "denied");
        case AgentEvent.TurnStarted _,
            AgentEvent.InferenceAnswered _,
            AgentEvent.InferenceRefused _,
            AgentEvent.InferenceFailed _,
            AgentEvent.InferenceAttempted _,
            AgentEvent.TurnStopped _,
            AgentEvent.ToolApproved _,
            AgentEvent.ApprovalDeferred _,
            AgentEvent.ToolDeferred _,
            AgentEvent.Terminated _ -> {}
      }
    }
    return calls;
  }

  /**
   * A call that may have been made is not said to have failed, or the model might make it again.
   */
  private static String failure(AgentEvent.ToolFailed failed) {
    return switch (failed.message()) {
      case AgentTasks.UNKNOWN, AgentTasks.NO_SUBAGENT_ANSWER -> "nobody knows whether it was done";
      default -> "failed";
    };
  }

  private static void cameOut(List<Called> calls, Integer at, String outcome) {
    if (at != null) {
      calls.set(at, new Called(calls.get(at).tool(), outcome));
    }
  }
}
