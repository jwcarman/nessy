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
import java.util.UUID;

/** Names one agent of its type. */
public record AgentId(UUID value) {

  public AgentId {
    Objects.requireNonNull(value, "value");
  }

  /** An id no other agent has. */
  public static AgentId random() {
    return new AgentId(UUID.randomUUID());
  }

  @Override
  public String toString() {
    return value.toString();
  }
}
