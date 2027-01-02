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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.TreeSet;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.Tokens;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest.ShownTurns;

/**
 * Sizes as the vendor reported them.
 *
 * @param added what each turn added, where it can be told
 * @param shownFrom the oldest turn of the last unbroken stretch of turns shown in the call that
 *     {@code lastInput} is the size of, or in the last call of all where {@code lastInput} is
 *     empty. A turn left out breaks a stretch. One that was rejected or is not over does not. It is
 *     the call's own turn when it showed no past, and empty before the first call
 * @param lastInput the size of the last call that the model answered or asked for actions in, or
 *     that had its size reported, those of rejected turns aside. Empty when that call has no
 *     reported size, or there is no such call
 */
record TurnSizes(
    Map<TurnId, OptionalInt> added, Optional<TurnId> shownFrom, OptionalInt lastInput) {

  /** A turn of the past as a call was shown it. */
  private record Shown(TurnId turn, Optional<PayloadRef> instead) {}

  static TurnSizes of(List<TurnEvents> turns) {
    NavigableSet<TurnId> handedOn = new TreeSet<>();
    for (TurnEvents turn : turns) {
      if (turn.mayBeShown()) {
        handedOn.add(turn.id());
      }
    }
    Map<TurnId, OptionalInt> added = new LinkedHashMap<>();
    for (int i = 0; i < turns.size(); i++) {
      var next =
          i + 1 < turns.size() ? Optional.of(turns.get(i + 1)) : Optional.<TurnEvents>empty();
      added.put(turns.get(i).id(), added(turns.get(i), next, handedOn));
    }

    List<TurnEvents.Call> calls = new ArrayList<>();
    turns.forEach(turn -> calls.addAll(turn.calls()));
    // A call that failed with no size says nothing of whether the vendor reports them. The size of
    // a
    // rejected turn is no part of what is sent from then on.
    var telling =
        turns.reversed().stream()
            .filter(turn -> !turn.rejected())
            .flatMap(turn -> turn.calls().reversed().stream())
            .filter(call -> call.replied() || sized(call))
            .findFirst();
    var lastInput =
        telling.map(call -> count(call.usage().inputTokens())).orElse(OptionalInt.empty());
    // Where turns are counted, a failed call counts: it may be the one that showed a cut.
    var shown = lastInput.isPresent() ? telling : calls.reversed().stream().findFirst();
    return new TurnSizes(added, shown.map(call -> from(call, handedOn)), lastInput);
  }

  private static OptionalInt added(
      TurnEvents turn, Optional<TurnEvents> next, NavigableSet<TurnId> handedOn) {
    var first = firstSized(turn);
    if (first.isEmpty()) {
      return OptionalInt.empty();
    }
    var following = next.flatMap(TurnSizes::firstSized);
    if (following.isPresent() && samePast(turn, first.get(), following.get(), handedOn)) {
      int grew = input(following.get()) - input(first.get());
      if (grew >= 0) {
        return OptionalInt.of(grew);
      }
    }
    return grownByItsOwnCalls(turn, first.get());
  }

  /** What the turn's own calls grew by, plus its answer. */
  private static OptionalInt grownByItsOwnCalls(TurnEvents turn, TurnEvents.Call first) {
    var sized = turn.calls().stream().filter(TurnSizes::sized).toList();
    int grew = Math.max(0, input(sized.getLast()) - input(first));
    for (AgentEvent event : turn.events()) {
      if (event instanceof AgentEvent.InferenceAnswered answered) {
        return switch (answered.usage().outputTokens()) {
          case Tokens.Counted(int answer) -> OptionalInt.of(grew + answer);
          case Tokens.Uncounted _ -> OptionalInt.empty();
        };
      }
    }
    return OptionalInt.of(grew);
  }

  /** The first call of the turn, before it had done anything, if its size was reported. */
  private static Optional<TurnEvents.Call> firstSized(TurnEvents turn) {
    var events = turn.events();
    var asked = events.stream().filter(AgentEvent.ActionsRequested.class::isInstance).findFirst();
    var beforeActing =
        asked.map(first -> events.subList(0, events.indexOf(first) + 1)).orElse(events);
    return new TurnEvents(turn.id(), beforeActing)
        .calls().stream().filter(TurnSizes::sized).findFirst();
  }

  /** Whether the later call was shown the past of the earlier one, followed by that one's turn. */
  private static boolean samePast(
      TurnEvents turn,
      TurnEvents.Call earlier,
      TurnEvents.Call later,
      NavigableSet<TurnId> handedOn) {
    if (!earlier.manifest().summaries().equals(later.manifest().summaries())) {
      return false;
    }
    var expected = new ArrayList<>(shown(earlier.manifest(), handedOn));
    if (!turn.rejected()) {
      expected.add(new Shown(turn.id(), Optional.empty()));
    }
    return expected.equals(shown(later.manifest(), handedOn));
  }

  /** A run stands for the turns between its ends that are over and not rejected. */
  private static List<Shown> shown(
      InferenceRequestManifest manifest, NavigableSet<TurnId> handedOn) {
    List<Shown> shown = new ArrayList<>();
    for (ShownTurns run : manifest.history()) {
      handedOn
          .subSet(run.turns().from(), true, run.turns().through(), true)
          .forEach(id -> shown.add(new Shown(id, run.instead())));
    }
    return shown;
  }

  /** The oldest turn of the last stretch the call was shown with no turn left out. */
  private static TurnId from(TurnEvents.Call call, NavigableSet<TurnId> handedOn) {
    var runs = call.manifest().history();
    if (runs.isEmpty()) {
      return call.turn();
    }
    int i = runs.size() - 1;
    while (i > 0
        && runs.get(i - 1).turns().through().equals(handedOn.lower(runs.get(i).turns().from()))) {
      i--;
    }
    return runs.get(i).turns().from();
  }

  private static boolean sized(TurnEvents.Call call) {
    return call.usage().inputTokens().counted();
  }

  /** Only for a call whose size was reported. */
  private static int input(TurnEvents.Call call) {
    return count(call.usage().inputTokens()).orElseThrow();
  }

  private static OptionalInt count(Tokens tokens) {
    return switch (tokens) {
      case Tokens.Counted(int count) -> OptionalInt.of(count);
      case Tokens.Uncounted _ -> OptionalInt.empty();
    };
  }
}
