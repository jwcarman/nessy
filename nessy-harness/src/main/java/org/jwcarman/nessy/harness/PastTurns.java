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

import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;

/**
 * The past of one agent, as a contributor reads it. It holds the finished turns that were not
 * refused.
 */
public interface PastTurns {

  AgentType agentType();

  AgentId agentId();

  /** Every finished turn, oldest first. */
  List<PastTurn> turns();

  /**
   * @param count how many, which is not negative
   * @return the newest {@code count} finished turns, oldest first, or all of them when there are
   *     fewer
   */
  List<PastTurn> last(int count);

  /**
   * The oldest turn shown in the last model call. A call that showed no past began with its own
   * turn. Empty before the agent's first call.
   */
  Optional<TurnId> shownFrom();

  /** How big the vendor said that call was. Empty when no call's size was ever reported. */
  OptionalInt lastInput();
}
