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

import java.util.ArrayList;
import java.util.List;

/**
 * Changes to what is known, waiting to be made. The last change of each fact counts, in the order
 * those were made.
 *
 * <p>Each fact is written down as it is given, and held that way. It is read back afresh each time
 * the changes are looked at, so nothing done to a fact that was given, or to one handed out,
 * changes what is held.
 */
final class Changes<F> {

  /** A fact established, or refuted. */
  record Change<F>(F fact, boolean established) {}

  /**
   * What one change does to what is known: ends the known fact equal to this one, adds this one as
   * the newest, both, or neither.
   */
  record Step<F>(F fact, boolean ends, boolean adds) {

    private void takeOn(List<F> known) {
      if (ends) {
        known.remove(fact);
      }
      if (adds) {
        known.add(fact);
      }
    }
  }

  /** A fact as it was written down, and whether it was established. */
  static final class Written {

    private final String name;
    private final byte[] body;
    private final boolean established;

    private Written(String name, byte[] body, boolean established) {
      this.name = name;
      this.body = body;
      this.established = established;
    }

    String name() {
      return name;
    }

    byte[] body() {
      return body;
    }
  }

  private final RecordFamily<F> family;
  private final List<Written> changes = new ArrayList<>();
  private boolean cleared;

  /**
   * @param family what the facts are written with, or null if there will be no changes
   */
  Changes(RecordFamily<F> family) {
    this.family = family;
  }

  /**
   * @throws IllegalArgumentException if the fact does not read back equal to what is written
   */
  void establish(F fact) {
    put(fact, true);
  }

  /**
   * @throws IllegalArgumentException if the fact does not read back equal to what is written
   */
  void refute(F fact) {
    put(fact, false);
  }

  /** Forgets every known fact, and the changes made until now. */
  void clear() {
    changes.clear();
    cleared = true;
  }

  boolean cleared() {
    return cleared;
  }

  boolean isEmpty() {
    return !cleared && changes.isEmpty();
  }

  List<Change<F>> inOrder() {
    return changes.stream().map(held -> new Change<>(read(held), held.established)).toList();
  }

  /** The held form of a fact that a change establishes. */
  Written written(F fact) {
    return changes.stream().filter(held -> read(held).equals(fact)).findFirst().orElseThrow();
  }

  /**
   * What each change does, in order, each seeing what those before it did. Once cleared, nothing is
   * taken to be known: whoever keeps the facts ends them all first.
   */
  List<Step<F>> stepsFrom(List<F> known) {
    List<F> now = startingFrom(known);
    List<Step<F>> steps = new ArrayList<>();
    for (Change<F> change : inOrder()) {
      Step<F> step = step(change, now);
      step.takeOn(now);
      steps.add(step);
    }
    return steps;
  }

  /** What is known once these changes are made. */
  List<F> appliedTo(List<F> known) {
    List<F> now = startingFrom(known);
    stepsFrom(known).forEach(step -> step.takeOn(now));
    return List.copyOf(now);
  }

  private List<F> startingFrom(List<F> known) {
    return cleared ? new ArrayList<>() : new ArrayList<>(known);
  }

  private void put(F fact, boolean established) {
    var next = new Written(family.nameOf(fact), family.write(fact), established);
    F written = read(next);
    changes.removeIf(held -> read(held).equals(written));
    changes.add(next);
  }

  private F read(Written held) {
    return family.read(held.name, held.body);
  }

  private static <F> Step<F> step(Change<F> change, List<F> known) {
    F fact = change.fact();
    boolean isKnown = known.contains(fact);
    if (!change.established()) {
      return new Step<>(fact, isKnown, false);
    }
    // A known fact with a newer one of its type has been changed back to, so it is made the newest.
    boolean isLatest = isKnown && fact.equals(latestLike(fact, known));
    return new Step<>(fact, isKnown && !isLatest, !isLatest);
  }

  /** The last known fact of the same record. The caller knows there is one. */
  private static <F> F latestLike(F fact, List<F> known) {
    return known.reversed().stream()
        .filter(other -> other.getClass() == fact.getClass())
        .findFirst()
        .orElseThrow();
  }
}
