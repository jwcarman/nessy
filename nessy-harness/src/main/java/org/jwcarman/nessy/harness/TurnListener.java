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

import java.util.Objects;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.Customizer;

/**
 * Something that hears what an agent does as it happens. Listeners watch, and nothing depends on
 * them: an event may be lost, or told twice. The reply goes to the recipient.
 *
 * <p>A listener is how an application hears that a turn has ended. {@link TurnEvent.TurnEnded} is
 * told once the turn is saved, and {@link HarnessFactory#turns} reads it.
 *
 * <p>Give one to an agent with {@code listener(..)} on its builder, or to every agent with {@link
 * HarnessConfig#listener}.
 */
@FunctionalInterface
public interface TurnListener {

  /**
   * @param agentId the agent whose turn it is
   * @param event what happened
   */
  void on(AgentId agentId, TurnEvent event);

  /**
   * A listener that reacts to the events it names and ignores the rest:
   *
   * <pre>{@code
   * TurnListener.of(l -> l.onTurnEnded((agentId, event) -> page(agentId).done()))
   * }</pre>
   */
  static TurnListener of(Customizer<TurnListenerConfig> customizer) {
    Objects.requireNonNull(customizer, "customizer");
    var config = new TurnListenerConfig();
    customizer.customize(config);
    return config.build();
  }

  /**
   * This listener, told on a virtual thread of its own for every event, so that however long it
   * takes nothing waits for it. Order is not kept: two events may be handled at once, and the later
   * may be handled first. Do not give a page's stream a thread of its own.
   */
  default TurnListener async() {
    return this instanceof AsyncListener ? this : new AsyncListener(this);
  }
}
