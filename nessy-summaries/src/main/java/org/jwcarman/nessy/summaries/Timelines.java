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
package org.jwcarman.nessy.summaries;

import java.util.ArrayList;
import java.util.List;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.harness.HistoryContributor;
import org.jwcarman.nessy.harness.PastTurn;
import org.jwcarman.nessy.harness.PastTurns;
import org.jwcarman.varve.Section;

/**
 * What an agent's timeline says is to be shown, summarized and folded. Nothing here reads or
 * writes.
 *
 * <p>Summaries cover the turns from the first through {@link Timeline#through}. Every later turn is
 * unsummarized, and is shown whole or said to be left out.
 */
final class Timelines {

  /** Says that some turns are neither summarized nor shown. */
  private static final Section LEFT_OUT =
      new Section(
          "earlier-turns", "Some turns between these summaries and what follows are not shown.");

  private static final int CHARACTERS_PER_TOKEN = 4;

  /** A turn of unknown size counts as one of this many that fill a run. */
  private static final int UNSIZED_TURNS_PER_RUN = 20;

  private static final int SMALLEST_LIMIT = 4;

  private final int limit;

  /** How many tokens are kept whole, make a run, and are room for summaries. */
  private final int quarter;

  /**
   * @throws IllegalArgumentException if a quarter of the limit is nothing, or twice the limit is
   *     more than a number of tokens can be
   */
  Timelines(int limit) {
    if (limit < SMALLEST_LIMIT || limit > Integer.MAX_VALUE / 2) {
      throw new IllegalArgumentException(
          "a limit must be from "
              + SMALLEST_LIMIT
              + " through "
              + Integer.MAX_VALUE / 2
              + ": "
              + limit);
    }
    this.limit = limit;
    this.quarter = limit / 4;
  }

  int limit() {
    return limit;
  }

  /** The size of a summary. */
  static int tokens(String text) {
    return (int) ((text.length() + CHARACTERS_PER_TOKEN - 1L) / CHARACTERS_PER_TOKEN);
  }

  /**
   * The turns to summarize now, in runs, oldest first. There are none unless the last call was made
   * with the newest summaries, and was over the limit or left out a turn that is not summarized.
   */
  List<List<PastTurn>> due(PastTurns past, Timeline timeline) {
    if (!current(past, timeline)) {
      return List.of();
    }
    var unsummarized = unsummarized(past, timeline);
    boolean over = past.lastInput().isPresent() && past.lastInput().getAsInt() > limit;
    boolean leftOut =
        past.shownFrom()
            .map(from -> unsummarized.stream().anyMatch(turn -> before(turn, from)))
            .orElse(false);
    if (!(over || leftOut) || unsummarized.isEmpty()) {
      return List.of();
    }
    return runs(unsummarized.subList(0, unsummarized.size() - keptWhole(unsummarized)));
  }

  /**
   * The oldest summaries, until they make up half of all of them and are at least two. There are
   * none while all of them fit in a quarter of the limit, or where there is only one.
   */
  List<Written> toFold(List<Written> summaries) {
    long total = summaries.stream().mapToLong(summary -> tokens(summary.text())).sum();
    if (summaries.size() < 2 || total <= quarter) {
      return List.of();
    }
    int count = 0;
    long taken = 0;
    while (count < 2 || taken * 2 < total) {
      taken += tokens(summaries.get(count++).text());
    }
    return summaries.subList(0, count);
  }

  /**
   * The unsummarized turns to show. Where the last call was made with the newest summaries, they
   * are cut at twice the limit, and turns left out before stay out.
   */
  List<PastTurn> history(PastTurns past, Timeline timeline) {
    // A current call began after the summaries, so what is capped from there is unsummarized.
    return current(past, timeline)
        ? HistoryContributor.capped(2 * limit).history(past)
        : unsummarized(past, timeline);
  }

  /** The summaries, and a line after them if {@link #history} leaves out an unsummarized turn. */
  List<Section> summaries(PastTurns past, Timeline timeline) {
    var sections = new ArrayList<Section>();
    timeline.summaries().forEach(it -> sections.add(new Section("summary", it.text())));
    if (history(past, timeline).size() < unsummarized(past, timeline).size()) {
      sections.add(LEFT_OUT);
    }
    return sections;
  }

  /**
   * Whether the last call showed no turn that is summarized now. A call made before the newest
   * summaries were saved is not current, so the growth it reports is not acted on twice.
   */
  private static boolean current(PastTurns past, Timeline timeline) {
    return timeline
        .through()
        .map(through -> past.shownFrom().map(from -> from.compareTo(through) > 0).orElse(false))
        .orElse(true);
  }

  private static List<PastTurn> unsummarized(PastTurns past, Timeline timeline) {
    var turns = past.turns();
    return timeline
        .through()
        .map(
            through -> turns.stream().dropWhile(turn -> turn.id().compareTo(through) <= 0).toList())
        .orElse(turns);
  }

  private static boolean before(PastTurn turn, TurnId from) {
    return turn.id().compareTo(from) < 0;
  }

  private int size(PastTurn turn) {
    return turn.tokens().orElse(Math.max(1, quarter / UNSIZED_TURNS_PER_RUN));
  }

  /** How many of the newest turns fit in a quarter of the limit, and never fewer than one. */
  private int keptWhole(List<PastTurn> turns) {
    int kept = 1;
    long size = size(turns.getLast());
    while (kept < turns.size()) {
      size += size(turns.get(turns.size() - 1 - kept));
      if (size > quarter) {
        break;
      }
      kept++;
    }
    return kept;
  }

  /** Whole turns, up to a quarter of the limit to a run. A turn bigger than that is a run. */
  private List<List<PastTurn>> runs(List<PastTurn> turns) {
    var runs = new ArrayList<List<PastTurn>>();
    int first = 0;
    long size = 0;
    for (int i = 0; i < turns.size(); i++) {
      int next = size(turns.get(i));
      if (i > first && size + next > quarter) {
        runs.add(turns.subList(first, i));
        first = i;
        size = 0;
      }
      size += next;
    }
    if (first < turns.size()) {
      runs.add(turns.subList(first, turns.size()));
    }
    return runs;
  }
}
