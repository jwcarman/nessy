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
import java.util.Objects;
import org.jwcarman.nessy.api.Trajectory;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.ToolName;

/**
 * Something that happens in a turn, as a {@link TurnListener} hears it. Listeners watch, and
 * nothing depends on them: an event may be lost, or told twice. The reply goes to the recipient.
 *
 * <p>An event says what happened and no more. Apart from the deltas it carries no content: no
 * arguments, results, inputs or reasons. Those are in the saved turn. The end of a turn does name
 * the tools it called.
 *
 * <p>In JSON, each kind is named by its {@code type}.
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes({
  @JsonSubTypes.Type(value = TurnEvent.TurnStarted.class, name = "turn-started"),
  @JsonSubTypes.Type(value = TurnEvent.ModelCalled.class, name = "model-called"),
  @JsonSubTypes.Type(value = TurnEvent.TextDelta.class, name = "text-delta"),
  @JsonSubTypes.Type(value = TurnEvent.ThinkingDelta.class, name = "thinking-delta"),
  @JsonSubTypes.Type(value = TurnEvent.ToolCallRequested.class, name = "tool-call-requested"),
  @JsonSubTypes.Type(value = TurnEvent.ApprovalRequested.class, name = "approval-requested"),
  @JsonSubTypes.Type(value = TurnEvent.ToolCallCompleted.class, name = "tool-call-completed"),
  @JsonSubTypes.Type(value = TurnEvent.SubagentEvent.class, name = "subagent-event"),
  @JsonSubTypes.Type(value = TurnEvent.TurnEnded.class, name = "turn-ended")
})
public sealed interface TurnEvent {

  /** The turn it happened in. Events of two turns may be heard mixed, and this tells them apart. */
  TurnId turnId();

  /** A turn began. */
  record TurnStarted(TurnId turnId) implements TurnEvent {
    public TurnStarted {
      Objects.requireNonNull(turnId, "turnId");
    }
  }

  /**
   * A model call began, one made again included. What the model writes from here is a new draft.
   */
  record ModelCalled(TurnId turnId) implements TurnEvent {
    public ModelCalled {
      Objects.requireNonNull(turnId, "turnId");
    }
  }

  /** The next words of the answer, or of what the model says while it asks for tools. */
  record TextDelta(TurnId turnId, String text) implements TurnEvent {
    public TextDelta {
      Objects.requireNonNull(turnId, "turnId");
      Objects.requireNonNull(text, "text");
    }
  }

  /** The next words of the model's thinking, where the vendor sends it. */
  record ThinkingDelta(TurnId turnId, String text) implements TurnEvent {
    public ThinkingDelta {
      Objects.requireNonNull(turnId, "turnId");
      Objects.requireNonNull(text, "text");
    }
  }

  /** The model asked for a tool. */
  record ToolCallRequested(TurnId turnId, CallId callId, ToolName toolName) implements TurnEvent {
    public ToolCallRequested {
      Objects.requireNonNull(turnId, "turnId");
      Objects.requireNonNull(callId, "callId");
      Objects.requireNonNull(toolName, "toolName");
    }
  }

  /**
   * The call waits for somebody to decide, because its approver put the answer off. It is not told
   * for an approver that answers at once. Asking for the approval is the approver's work.
   */
  record ApprovalRequested(TurnId turnId, CallId callId, ToolName toolName) implements TurnEvent {
    public ApprovalRequested {
      Objects.requireNonNull(turnId, "turnId");
      Objects.requireNonNull(callId, "callId");
      Objects.requireNonNull(toolName, "toolName");
    }
  }

  /**
   * A call is over.
   *
   * @param failed whether it gave no result: it failed, was denied, or ran out of time
   */
  record ToolCallCompleted(TurnId turnId, CallId callId, ToolName toolName, boolean failed)
      implements TurnEvent {
    public ToolCallCompleted {
      Objects.requireNonNull(turnId, "turnId");
      Objects.requireNonNull(callId, "callId");
      Objects.requireNonNull(toolName, "toolName");
    }
  }

  /**
   * Something that happened in the turn of the subagent that a call went to. An event of a subagent
   * further down is wrapped once for each level.
   *
   * @param turnId this agent's turn; the event inside has the subagent's
   * @param callId the call of this agent that waits for the subagent
   * @param event what happened in the subagent's turn
   */
  record SubagentEvent(TurnId turnId, CallId callId, TurnEvent event) implements TurnEvent {
    public SubagentEvent {
      Objects.requireNonNull(turnId, "turnId");
      Objects.requireNonNull(callId, "callId");
      Objects.requireNonNull(event, "event");
    }
  }

  /**
   * The turn is over, however it ended.
   *
   * @param trajectory the path it took: the calls in their rounds, what each came to, and how the
   *     turn ended
   */
  record TurnEnded(TurnId turnId, Trajectory trajectory) implements TurnEvent {
    public TurnEnded {
      Objects.requireNonNull(turnId, "turnId");
      Objects.requireNonNull(trajectory, "trajectory");
    }
  }
}
