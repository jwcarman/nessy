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
package org.jwcarman.nessy.narration.odyssey;

import java.util.Objects;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.harness.TurnEvent;
import org.jwcarman.nessy.harness.TurnListener;

/**
 * Puts each event of a turn on the agent's own Odyssey stream, so that a page hears it from
 * whichever server it happens on, and hears what it missed when it comes back. Give it to the
 * harness of one agent type. Listeners watch, and nothing depends on them: an event may be lost, or
 * told twice. The reply goes to the recipient.
 *
 * <p>Do not make it {@code async()}: a page reads the events in order.
 */
public class OdysseyTurnListener implements TurnListener {

  private final AgentStreams streams;
  private final AgentType agentType;

  /**
   * @param agentType the type of the harness it is given to, which names the streams
   */
  public OdysseyTurnListener(AgentStreams streams, AgentType agentType) {
    this.streams = Objects.requireNonNull(streams, "streams must not be null");
    this.agentType = Objects.requireNonNull(agentType, "agentType must not be null");
  }

  @Override
  public void on(AgentId agentId, TurnEvent event) {
    streams.stream(agentType, agentId).publish(nameOf(event), event);
  }

  /**
   * The event's name in the stream, which is the kind it declares in its own JSON. Spelled out here
   * rather than read off the annotation on every event; a test holds the two together.
   */
  static String nameOf(TurnEvent event) {
    return switch (event) {
      case TurnEvent.TurnStarted _ -> "turn-started";
      case TurnEvent.ModelCalled _ -> "model-called";
      case TurnEvent.TextDelta _ -> "text-delta";
      case TurnEvent.ThinkingDelta _ -> "thinking-delta";
      case TurnEvent.ToolCallRequested _ -> "tool-call-requested";
      case TurnEvent.ApprovalRequested _ -> "approval-requested";
      case TurnEvent.ToolCallCompleted _ -> "tool-call-completed";
      case TurnEvent.SubagentEvent _ -> "subagent-event";
      case TurnEvent.TurnEnded _ -> "turn-ended";
    };
  }
}
