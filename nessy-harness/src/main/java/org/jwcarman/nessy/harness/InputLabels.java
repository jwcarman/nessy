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
import java.util.Optional;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Stringifier;
import org.jwcarman.nessy.api.Truncator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What an input is called when it starts a turn.
 *
 * <p>The application's {@link Stringifier} when it gave one, made one line and cut to 256
 * characters; the input's simple class name when it did not, when the stringifier throws, and when
 * it returns null or a blank string (the full class name for a class with no simple name, such as
 * an anonymous one). A label never fails a turn, so a stringifier that gives no label is told as a
 * warning naming the agent, and the turn goes on. An application that gave none has chosen the
 * default, and is not warned.
 *
 * @param <I> what a caller hands in
 */
final class InputLabels<I> {

  /** A label keys a known trajectory, so it is short enough to always fit in a key. */
  private static final int LABEL_CAP = 256;

  private static final Logger LOG = LoggerFactory.getLogger(InputLabels.class);

  private final AgentType agentType;
  private final Optional<Stringifier<I>> configured;

  InputLabels(AgentType agentType, Optional<Stringifier<I>> configured) {
    this.agentType = Objects.requireNonNull(agentType, "agentType must not be null");
    this.configured =
        Objects.requireNonNull(configured, "configured must not be null")
            .map(label -> label.dropTail(LABEL_CAP));
  }

  /** The label for {@code input}, which is for this agent, never null and never blank. */
  String of(AgentId agentId, I input) {
    if (configured.isPresent()) {
      try {
        String label = configured.get().stringify(input);
        if (label != null && !label.isBlank()) {
          return label;
        }
        LOG.warn(
            "{}/{}: the input label is null or blank; the input's class name is used",
            agentType.value(),
            agentId.value());
      } catch (RuntimeException e) {
        LOG.warn(
            "{}/{}: the input label failed; the input's class name is used",
            agentType.value(),
            agentId.value(),
            e);
      }
    }
    return classNamed(input.getClass());
  }

  /** The label of an input of this class, when nothing else names it. */
  static String classNamed(Class<?> input) {
    var simple = input.getSimpleName();
    var name = simple.isBlank() ? input.getName() : simple;
    return Truncator.dropTail().truncate(name, LABEL_CAP);
  }
}
