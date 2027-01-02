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

/**
 * Chooses the turns of the past that a model is shown. It changes nothing that is stored.
 *
 * <p>The turns come from the {@link PastTurns} it is handed, oldest first, each of them once. It
 * may show a turn differently with {@link PastTurn#showing}.
 */
@FunctionalInterface
public interface HistoryContributor {

  /**
   * @param past every finished turn of the agent
   * @return the turns to show, oldest first
   */
  List<PastTurn> history(PastTurns past);

  /**
   * History capped by the size of the whole model call, instructions and tools included.
   *
   * <p>The past goes on from {@link PastTurns#shownFrom}, until the vendor reports more than {@code
   * tokens} input tokens for a call. Then the oldest turns are left out until the next call should
   * come to about half of {@code tokens}. The last turn always stays. While the vendor reports no
   * size, whether it never did or has stopped, turns are counted instead: past 40, the newest 20
   * are shown.
   *
   * <p>What the state and memory sections show counts toward the cap too, so a large section that
   * comes and goes makes the past be cut more often.
   *
   * @param tokens the cap, which is more than zero
   */
  static HistoryContributor capped(int tokens) {
    return new CappedHistory(tokens);
  }
}
