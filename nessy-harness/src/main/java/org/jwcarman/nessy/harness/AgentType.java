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

/**
 * Names one kind of agent. Everything saved for it is filed under this name.
 *
 * @param value not blank, at most 64 characters, and with no control characters
 */
public record AgentType(String value) {

  private static final int LONGEST = 64;

  public AgentType {
    Objects.requireNonNull(value, "value");
    if (value.isBlank()
        || value.length() > LONGEST
        || value.chars().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException(
          "an agent type must be 1 to "
              + LONGEST
              + " characters, not blank, and with no control characters");
    }
  }
}
