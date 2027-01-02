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
import java.util.Objects;
import java.util.function.BiConsumer;
import org.jwcarman.nessy.api.AgentId;

/**
 * Builds a {@link TurnListener} out of handlers for the events it cares about. Each method may be
 * called more than once, and the handlers of one event run in the order they were added. A handler
 * that throws keeps the handlers after it from hearing that event. Events without a handler are
 * ignored.
 */
public final class TurnListenerConfig {

  /** A handler filed with the kind of the events it takes, so that it is handed one safely. */
  private record Filed<E extends TurnEvent>(Class<E> kind, BiConsumer<AgentId, E> handler) {
    void on(AgentId agentId, TurnEvent event) {
      if (kind.isInstance(event)) {
        handler.accept(agentId, kind.cast(event));
      }
    }
  }

  private final List<Filed<?>> handlers = new ArrayList<>();

  TurnListenerConfig() {}

  /** A turn began. */
  public TurnListenerConfig onTurnStarted(BiConsumer<AgentId, TurnEvent.TurnStarted> handler) {
    return file(TurnEvent.TurnStarted.class, handler);
  }

  /** A model call began. */
  public TurnListenerConfig onModelCalled(BiConsumer<AgentId, TurnEvent.ModelCalled> handler) {
    return file(TurnEvent.ModelCalled.class, handler);
  }

  /** Words of the model, as they come. */
  public TurnListenerConfig onTextDelta(BiConsumer<AgentId, TurnEvent.TextDelta> handler) {
    return file(TurnEvent.TextDelta.class, handler);
  }

  /** Thinking of the model, as it comes. */
  public TurnListenerConfig onThinkingDelta(BiConsumer<AgentId, TurnEvent.ThinkingDelta> handler) {
    return file(TurnEvent.ThinkingDelta.class, handler);
  }

  /** The model asked for a tool. */
  public TurnListenerConfig onToolCallRequested(
      BiConsumer<AgentId, TurnEvent.ToolCallRequested> handler) {
    return file(TurnEvent.ToolCallRequested.class, handler);
  }

  /** A call waits for somebody to decide. */
  public TurnListenerConfig onApprovalRequested(
      BiConsumer<AgentId, TurnEvent.ApprovalRequested> handler) {
    return file(TurnEvent.ApprovalRequested.class, handler);
  }

  /** A call is over. */
  public TurnListenerConfig onToolCallCompleted(
      BiConsumer<AgentId, TurnEvent.ToolCallCompleted> handler) {
    return file(TurnEvent.ToolCallCompleted.class, handler);
  }

  /** Something happened in a subagent's turn. */
  public TurnListenerConfig onSubagentEvent(BiConsumer<AgentId, TurnEvent.SubagentEvent> handler) {
    return file(TurnEvent.SubagentEvent.class, handler);
  }

  /** A turn is over. */
  public TurnListenerConfig onTurnEnded(BiConsumer<AgentId, TurnEvent.TurnEnded> handler) {
    return file(TurnEvent.TurnEnded.class, handler);
  }

  private <E extends TurnEvent> TurnListenerConfig file(
      Class<E> kind, BiConsumer<AgentId, E> handler) {
    handlers.add(new Filed<>(kind, Objects.requireNonNull(handler, "handler")));
    return this;
  }

  TurnListener build() {
    var filed = List.copyOf(handlers);
    return (agentId, event) -> filed.forEach(one -> one.on(agentId, event));
  }
}
