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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The history of {@link HistoryContributor#capped}. */
final class CappedHistory implements HistoryContributor {

  private static final Logger LOG = LoggerFactory.getLogger(CappedHistory.class);

  /** Where no size was ever reported, turns are counted: past the first, cut to the second. */
  private static final int MOST_TURNS = 40;

  private static final int TURNS_KEPT = 20;

  private final int cap;

  CappedHistory(int cap) {
    if (cap <= 0) {
      throw new IllegalArgumentException("a cap must be more than zero: " + cap);
    }
    this.cap = cap;
  }

  @Override
  public List<PastTurn> history(PastTurns past) {
    var turns = past.turns();
    var shown =
        past.shownFrom()
            .map(from -> turns.stream().dropWhile(turn -> turn.id().compareTo(from) < 0).toList())
            .orElse(turns);
    if (past.lastInput().isEmpty()) {
      return shown.size() > MOST_TURNS ? newest(shown, TURNS_KEPT) : shown;
    }
    int size = past.lastInput().getAsInt();
    if (size <= cap) {
      return shown;
    }
    warnIfNoCutIsEnough(past, shown, size);
    int first = 0;
    while (first < shown.size() - 1 && size > cap / 2) {
      size -= shown.get(first++).tokens().orElse(0);
    }
    return shown.subList(first, shown.size());
  }

  /** Says nothing where a shown turn has no size: what is left over without it is then unknown. */
  private void warnIfNoCutIsEnough(PastTurns past, List<PastTurn> shown, int size) {
    if (shown.stream().anyMatch(turn -> turn.tokens().isEmpty())) {
      return;
    }
    int turnsTogether = shown.stream().mapToInt(turn -> turn.tokens().getAsInt()).sum();
    if (size - turnsTogether > cap) {
      LOG.warn(
          "Without its past, a call of {} agent {} is over the cap of {} tokens: {} were reported"
              + " and the turns shown make up {}. Each turn sees only the one before it.",
          past.agentType().value(),
          past.agentId().value(),
          cap,
          size,
          turnsTogether);
    }
  }

  private static List<PastTurn> newest(List<PastTurn> turns, int count) {
    return turns.subList(turns.size() - count, turns.size());
  }

  @Override
  public String toString() {
    return "HistoryContributor.capped(" + cap + ")";
  }
}
