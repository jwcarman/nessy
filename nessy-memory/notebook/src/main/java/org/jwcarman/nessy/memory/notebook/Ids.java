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
package org.jwcarman.nessy.memory.notebook;

import com.fasterxml.uuid.Generators;
import com.fasterxml.uuid.impl.TimeBasedEpochGenerator;
import java.util.UUID;

/** Makes the id of each row this module saves. No id comes from the database. */
final class Ids {

  /** One for all, so that ids made within one millisecond are in order too. */
  private static final TimeBasedEpochGenerator GENERATOR = Generators.timeBasedEpochGenerator();

  private Ids() {}

  /**
   * A UUID of version 7, which sorts after those made before it. The generator's own lock is not
   * enough: it reads the clock before it takes that lock, so a thread that holds an older
   * millisecond can set it back, and another thread's next id then sorts before one it already has.
   */
  static synchronized UUID next() {
    return GENERATOR.generate();
  }
}
