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

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;

/**
 * Every fact an agent has had, oldest first, with the events each was established, refuted and
 * cleared at. A row's fact is read only when an answer needs it, and a row that cannot be read
 * fails only that answer.
 */
record FactLog<F>(List<Row<F>> rows) {

  /**
   * One fact as it was saved.
   *
   * @param fact reads the fact, and throws {@link FactFamily.UnreadableFact} if it cannot
   * @param turn the turn that established it
   */
  record Row<F>(
      Supplier<F> fact,
      TurnId turn,
      Seq establishedAt,
      Optional<Seq> refutedAt,
      Optional<Seq> clearedAt) {

    private boolean knownAt(Seq at) {
      return reached(establishedAt, at) && !refutedBy(at) && !clearedBy(at);
    }

    private boolean refutedBy(Seq at) {
      return refutedAt.filter(refuted -> reached(refuted, at)).isPresent();
    }

    private boolean clearedBy(Seq at) {
      return clearedAt.filter(cleared -> reached(cleared, at)).isPresent();
    }

    private boolean changed(Seq after, Seq upTo) {
      return Stream.concat(
              Stream.of(establishedAt), Stream.concat(refutedAt.stream(), clearedAt.stream()))
          .anyMatch(event -> !reached(event, after) && reached(event, upTo));
    }

    private static boolean reached(Seq event, Seq at) {
      return event.compareTo(at) <= 0;
    }
  }

  /** The events a turn runs over, from the one that began it to its last. */
  record Span(Seq began, Seq last) {

    /** Whether the fact was known at some point during these events. */
    private boolean saw(Row<?> row) {
      return Row.reached(row.establishedAt(), last)
          && row.refutedAt().filter(refuted -> Row.reached(refuted, began)).isEmpty();
    }
  }

  FactLog {
    rows = List.copyOf(rows);
  }

  /** The facts established by then, and neither refuted nor cleared. */
  List<F> known(Seq at) {
    return rows.stream().filter(row -> row.knownAt(at)).map(row -> row.fact().get()).toList();
  }

  List<F> knownNow() {
    return rows.stream()
        .filter(row -> row.refutedAt().isEmpty() && row.clearedAt().isEmpty())
        .map(row -> row.fact().get())
        .toList();
  }

  /**
   * The facts to say are no longer so: refuted by then, not cleared and not known again, and known
   * at some point during a turn of the context. They are in the order they were refuted, each equal
   * fact once.
   *
   * @param turnBegan the event that began the turn under way, which so far runs to {@code at}
   * @param past the turns of the context before it
   */
  List<F> refuted(Seq at, Seq turnBegan, List<Span> past) {
    List<F> known = known(at);
    var underWay = new Span(turnBegan, at);
    return rows.stream()
        .filter(row -> row.refutedBy(at) && !row.clearedBy(at))
        .filter(row -> underWay.saw(row) || past.stream().anyMatch(turn -> turn.saw(row)))
        .sorted(Comparator.comparing((Row<F> row) -> row.refutedAt().orElseThrow()))
        .map(row -> row.fact().get())
        .filter(fact -> !known.contains(fact))
        .distinct()
        .toList();
  }

  /** Whether anything was established, refuted or cleared after one event and by another. */
  boolean changed(Seq after, Seq upTo) {
    return rows.stream().anyMatch(row -> row.changed(after, upTo));
  }
}
