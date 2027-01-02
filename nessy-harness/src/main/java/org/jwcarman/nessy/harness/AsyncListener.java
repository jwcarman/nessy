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
import org.slf4j.LoggerFactory;

/**
 * A listener asked to be told on a thread of its own, as {@link TurnListener#async()} makes it. A
 * harness knows it by its type, and bounds and closes its threads. Called directly, it starts a
 * thread itself.
 */
record AsyncListener(TurnListener delegate) implements TurnListener {

  AsyncListener {
    Objects.requireNonNull(delegate, "delegate");
  }

  @Override
  public void on(AgentId agentId, TurnEvent event) {
    Thread.ofVirtual()
        .name("nessy-listener")
        .start(() -> {
          try {
            delegate.on(agentId, event);
          } catch (RuntimeException e) {
            // Its message may quote what was heard.
            LoggerFactory.getLogger(TurnListener.class)
                .warn(
                    "{}: a listener threw {} on {}",
                    agentId.value(),
                    e.getClass().getName(),
                    event.getClass().getSimpleName());
          }
        });
  }
}
