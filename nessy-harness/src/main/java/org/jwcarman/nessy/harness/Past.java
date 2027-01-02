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

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.harness.StoredPastTurns.StoredPastTurn;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.Turn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Chooses what the turn under way is shown of the past. The contributors are asked once for a turn,
 * and every later call of it is shown what the record of the first one names.
 */
final class Past {

  private static final Logger LOG = LoggerFactory.getLogger(Past.class);

  private final AgentType type;
  private final HistoryContributor history;
  private final Optional<SummariesContributor> summaries;
  private final Transcript transcript;
  private final CallRecords records;

  /** One view of the database for both contributors, in which nothing is written. */
  private final TransactionTemplate snapshot;

  /** What the contributors chose, not yet read. */
  private record Chosen(List<Section> summaries, List<StoredPastTurn> turns) {}

  Past(
      AgentType type,
      HistoryContributor history,
      Optional<SummariesContributor> summaries,
      Transcript transcript,
      CallRecords records,
      PlatformTransactionManager transactions) {
    this.type = type;
    this.history = history;
    this.summaries = summaries;
    this.transcript = transcript;
    this.records = records;
    this.snapshot = new TransactionTemplate(transactions);
    snapshot.setReadOnly(true);
    snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
  }

  /**
   * From the record of the turn's first call, if it has one. Otherwise the contributors are asked.
   *
   * @param active the turn under way
   * @param turns every turn of the agent
   * @throws IllegalStateException if a contributor returns what it may not
   */
  ShownPast of(AgentId agentId, TurnId active, List<TurnEvents> turns) {
    var first =
        turns.stream()
            .filter(turn -> turn.id().equals(active))
            .flatMap(turn -> turn.calls().stream())
            .findFirst();
    if (first.isPresent()) {
      return records.past(agentId, first.get().manifest(), turns);
    }
    var chosen = snapshot.execute(status -> choose(agentId, turns(agentId, turns)));
    return read(agentId, chosen);
  }

  /** The agent's finished turns, as a contributor reads them. */
  StoredPastTurns turns(AgentId agentId, List<TurnEvents> turns) {
    return new StoredPastTurns(type, agentId, turns, transcript);
  }

  private Chosen choose(AgentId agentId, StoredPastTurns past) {
    var shown = checkedTurns(agentId, past, history.history(past));
    var said =
        summaries
            .map(contributor -> checkedSummaries(agentId, contributor, contributor.summaries(past)))
            .orElseGet(() ->
                shown.size() < past.turns().size() ? List.of(ShownPast.NOTE) : List.<Section>of());
    return new Chosen(said, shown);
  }

  /** The turns shown as they were are all read together. */
  private ShownPast read(AgentId agentId, Chosen chosen) {
    var unchanged =
        chosen.turns().stream()
            .filter(turn -> turn.instead().isEmpty())
            .map(StoredPastTurn::events)
            .toList();
    Map<TurnId, Turn> said = transcript.read(agentId, unchanged);
    var shown =
        chosen.turns().stream()
            .map(turn ->
                new ShownPast.Shown(
                    turn.id(),
                    turn.instead().orElseGet(() -> said.get(turn.id())),
                    turn.instead().isPresent()))
            .toList();
    return new ShownPast(chosen.summaries(), shown);
  }

  private List<StoredPastTurn> checkedTurns(
      AgentId agentId, StoredPastTurns handed, List<PastTurn> returned) {
    if (returned == null || returned.stream().anyMatch(Objects::isNull)) {
      throw broken(agentId, "history", history, "null, or a list with null in it");
    }
    var seen = new HashSet<TurnId>();
    TurnId previous = null;
    for (PastTurn turn : returned) {
      // A rejected or unfinished turn is never handed over, so this keeps it out.
      if (!(turn instanceof StoredPastTurn stored && stored.past() == handed)) {
        throw broken(agentId, "history", history, "a turn that was not handed to it");
      }
      if (!seen.add(turn.id())) {
        throw broken(agentId, "history", history, "a turn twice");
      }
      if (previous != null && turn.id().compareTo(previous) < 0) {
        throw broken(agentId, "history", history, "turns out of order");
      }
      previous = turn.id();
    }
    return returned.stream().map(StoredPastTurn.class::cast).toList();
  }

  private List<Section> checkedSummaries(
      AgentId agentId, SummariesContributor contributor, List<Section> returned) {
    if (returned == null || returned.stream().anyMatch(Objects::isNull)) {
      throw broken(agentId, "summaries", contributor, "null, or a list with null in it");
    }
    return List.copyOf(returned);
  }

  /** Says which rule was broken, and nothing of what was said in any turn. */
  private IllegalStateException broken(
      AgentId agentId, String kind, Object contributor, String returned) {
    var name = contributor.getClass().getName();
    LOG.error(
        "{}/{}: the {} contributor {} returned {}",
        type.value(),
        agentId.value(),
        kind,
        name,
        returned);
    return new IllegalStateException(
        "the " + kind + " contributor " + name + " returned " + returned);
  }
}
