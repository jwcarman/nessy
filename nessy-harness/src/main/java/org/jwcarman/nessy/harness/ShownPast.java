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
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.Turn;

/**
 * The past as one turn is shown it.
 *
 * @param summaries what is said of the turns that are not shown, in order
 * @param turns the turns shown, oldest first
 */
record ShownPast(List<Section> summaries, List<Shown> turns) {

  /** Says that turns are missing, where nothing else does. */
  static final Section NOTE =
      new Section("earlier-turns", "Earlier turns of this conversation are not shown.");

  /**
   * One turn as it is shown.
   *
   * @param differently whether {@code turn} stands in for what happened
   */
  record Shown(TurnId id, Turn turn, boolean differently) {}

  ShownPast {
    summaries = List.copyOf(summaries);
    turns = List.copyOf(turns);
  }

  List<Turn> history() {
    return turns.stream().map(Shown::turn).toList();
  }

  /** Whether there is any section but the {@link #NOTE}. */
  boolean summarized() {
    return summaries.stream().anyMatch(section -> !NOTE.equals(section));
  }
}
