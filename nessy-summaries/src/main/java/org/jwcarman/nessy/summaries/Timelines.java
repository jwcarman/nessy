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
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.OptionalInt;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.harness.HistoryContributor;
import org.jwcarman.nessy.harness.PastTurn;
import org.jwcarman.nessy.harness.PastTurns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.Turn;

/**
 * What an agent's timeline says is to be shown, summarized and folded. Nothing here writes, and a
 * turn is read only to measure it, when what is due is worked out.
 *
 * <p>Summaries cover the turns from the first through {@link Timeline#through}. Every later turn is
 * unsummarized, and is shown whole or said to be left out.
 */
final class Timelines {

  /**
   * Says that turns are missing, where nothing is summarized yet. It reads as the harness's own
   * line does.
   */
  private static final Section NONE_SUMMARIZED =
      new Section("earlier-turns", "Earlier turns of this conversation are not shown.");

  /** Says that some turns are neither summarized nor shown. */
  private static final Section LEFT_OUT =
      new Section(
          "earlier-turns", "Some turns between these summaries and what follows are not shown.");

  private static final int CHARACTERS_PER_TOKEN = 4;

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
   * The turns to summarize now, in runs of whole turns, oldest first. There are none unless the
   * last call was made with the newest summaries, and was over the limit or left out a turn that is
   * not summarized. The newest turns that the call showed and that fit in a quarter of the limit
   * stay whole, and always the last turn. Every older one is due.
   *
   * <p>No turn is read until a run is asked for. A run is then made as it is asked for, and reads
   * the turns up to the first one that does not fit in it.
   */
  Iterator<List<PastTurn>> runsDue(PastTurns past, Timeline timeline) {
    if (!current(past, timeline)) {
      return Collections.emptyIterator();
    }
    var unsummarized = unsummarized(past, timeline);
    boolean over = past.lastInput().isPresent() && past.lastInput().getAsInt() > limit;
    boolean leftOut =
        past.shownFrom()
            .map(from -> unsummarized.stream().anyMatch(turn -> before(turn, from)))
            .orElse(false);
    if (!(over || leftOut) || unsummarized.isEmpty()) {
      return Collections.emptyIterator();
    }
    return new Runs(unsummarized, past.shownFrom());
  }

  /** All of {@link #runsDue}. */
  List<List<PastTurn>> due(PastTurns past, Timeline timeline) {
    var due = new ArrayList<List<PastTurn>>();
    runsDue(past, timeline).forEachRemaining(due::add);
    return due;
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

  /**
   * The summaries, and a line after them if {@link #history} leaves out an unsummarized turn. With
   * no summary yet, the line says only that earlier turns are not shown.
   */
  List<Section> summaries(PastTurns past, Timeline timeline) {
    var sections = new ArrayList<Section>();
    timeline.summaries().forEach(it -> sections.add(new Section("summary", it.text())));
    if (history(past, timeline).size() < unsummarized(past, timeline).size()) {
      sections.add(timeline.summaries().isEmpty() ? NONE_SUMMARIZED : LEFT_OUT);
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

  /**
   * The size of a turn: its text as the history holds it, or what the vendor's counts give it where
   * that is more. Those counts can leave out what was said to begin the turn.
   */
  private static int measure(PastTurn turn) {
    return Math.max(Math.max(1, textTokens(turn.turn())), turn.tokens().orElse(0));
  }

  /** What was said and done, with nothing cut. Ambient information and vendor data are left out. */
  private static int textTokens(Turn turn) {
    var said = new StringBuilder();
    turn.input().forEach(block -> said.append(text(block)));
    for (Exchange exchange : turn.exchanges()) {
      exchange.request().forEach(block -> said.append(text(block)));
      exchange
          .results()
          .forEach(result -> result.content().forEach(block -> said.append(text(block))));
    }
    if (turn.result().orElse(null) instanceof Turn.Result.Answered(var answer)) {
      answer.forEach(block -> said.append(text(block)));
    }
    return tokens(said.toString());
  }

  private static String text(Block block) {
    return switch (block) {
      case Block.Text(String text) -> text;
      case Block.Commentary(String text) -> text;
      case Block.ToolCall call -> call.tool() + call.arguments();
      case Block.Media _, Block.VendorData _ -> "";
    };
  }

  /**
   * The runs of one round. Each turn is measured once, and what it measured goes with the round.
   */
  private final class Runs implements Iterator<List<PastTurn>> {

    private final List<PastTurn> turns;

    /** The oldest turn the last call showed. */
    private final Optional<TurnId> shownFrom;

    private final Map<TurnId, Integer> sizes = new HashMap<>();

    private int next;

    /** How many of the turns are due. Known once the newest have been measured. */
    private OptionalInt end = OptionalInt.empty();

    Runs(List<PastTurn> turns, Optional<TurnId> shownFrom) {
      this.turns = turns;
      this.shownFrom = shownFrom;
    }

    @Override
    public boolean hasNext() {
      if (end.isEmpty()) {
        end = OptionalInt.of(turns.size() - keptWhole());
      }
      return next < end.getAsInt();
    }

    /** Whole turns, up to a quarter of the limit to a run. A turn bigger than that is a run. */
    @Override
    public List<PastTurn> next() {
      if (!hasNext()) {
        throw new NoSuchElementException("no more turns are due");
      }
      int first = next;
      long size = size(turns.get(next++));
      while (next < end.getAsInt()) {
        size += size(turns.get(next));
        if (size > quarter) {
          break;
        }
        next++;
      }
      return turns.subList(first, next);
    }

    /**
     * How many of the newest turns stay whole: the last one, and before it those the last call
     * showed that fit in a quarter of the limit with it.
     */
    private int keptWhole() {
      int kept = 1;
      long size = size(turns.getLast());
      while (kept < turns.size()) {
        var turn = turns.get(turns.size() - 1 - kept);
        if (shownFrom.map(from -> before(turn, from)).orElse(false)) {
          break;
        }
        size += size(turn);
        if (size > quarter) {
          break;
        }
        kept++;
      }
      return kept;
    }

    private int size(PastTurn turn) {
      return sizes.computeIfAbsent(turn.id(), id -> measure(turn));
    }
  }
}
