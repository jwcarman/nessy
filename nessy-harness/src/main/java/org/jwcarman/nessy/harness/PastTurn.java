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

import java.util.OptionalInt;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.varve.Turn;

/** One finished turn of an agent's past. */
public interface PastTurn {

  TurnId id();

  /** What the turn added, by the vendor's count. Empty when the vendor did not say. */
  OptionalInt tokens();

  /** What was said and done. It is read from the database when asked for. */
  Turn turn();

  /**
   * The same turn, shown differently.
   *
   * @param instead what to show in its place: a finished turn that was not refused
   * @throws IllegalArgumentException if {@code instead} is not over, or was refused
   */
  PastTurn showing(Turn instead);
}
