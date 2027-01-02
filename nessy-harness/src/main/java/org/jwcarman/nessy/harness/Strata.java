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
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.Turn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What the application and its features add to the state, the memory and the ambient of each call,
 * after what the harness puts there itself.
 *
 * <p>The sources of state and memory are asked for the first call of a turn, and every later call
 * of it shows what the record of the first one names. The sources of ambient are asked before each
 * call. A point that the turn has passed shows what the call that went on from it was shown.
 */
final class Strata {

  private static final Logger LOG = LoggerFactory.getLogger(Strata.class);

  /** One source of one stratum, and the kind of the section it gives. */
  record Source(String name, BiFunction<AgentId, Turn, String> source) {

    /**
     * @throws IllegalArgumentException if the name cannot be a section's kind
     */
    Source {
      // By the rule a section has. Its text does not matter here.
      new Section(Objects.requireNonNull(name, "name"), name);
      Objects.requireNonNull(source, "source");
    }
  }

  private final AgentType type;
  private final List<Source> state;
  private final List<Source> memory;
  private final List<Source> ambient;
  private final CallRecords records;

  Strata(AgentType type, HarnessConfig settings, CallRecords records) {
    this.type = type;
    this.state = List.copyOf(settings.state);
    this.memory = List.copyOf(settings.memory);
    this.ambient = List.copyOf(settings.ambient);
    this.records = records;
  }

  /**
   * @throws IllegalArgumentException if a stratum has one name twice, or a name that the harness
   *     uses there itself
   */
  static void requireNames(AgentType type, HarnessConfig settings) {
    requireNames(type, "state", settings.state, Optional.of(AgentKnowledge.KIND));
    requireNames(type, "memory", settings.memory, Optional.empty());
    requireNames(type, "ambient", settings.ambient, Optional.of(AgentKnowledge.KIND));
  }

  private static void requireNames(
      AgentType type, String stratum, List<Source> sources, Optional<String> own) {
    var names = new HashSet<String>();
    for (Source source : sources) {
      if (own.filter(source.name()::equals).isPresent()) {
        throw new IllegalArgumentException(
            type.value() + ": the harness uses the name " + source.name() + " in " + stratum);
      }
      if (!names.add(source.name())) {
        throw new IllegalArgumentException(
            type.value() + ": " + stratum + " has the name " + source.name() + " twice");
      }
    }
  }

  /**
   * @param turn the events of the turn under way
   * @param active the turn under way, as far as it has got
   * @param shown what the harness itself shows
   * @throws RuntimeException if a source throws, with nothing of what it said
   */
  InferenceContext addTo(InferenceContext shown, AgentId agentId, TurnEvents turn, Turn active) {
    var first = turn.calls().stream().findFirst().map(TurnEvents.Call::manifest);
    var known =
        first
            .map(manifest -> recorded(agentId, List.of(manifest.state(), manifest.memory())))
            .orElseGet(() ->
                List.of(
                    ask("state", state, agentId, active), ask("memory", memory, agentId, active)));
    var points = new ArrayList<>(recorded(agentId, passed(turn)));
    points.add(ask("ambient", ambient, agentId, active));
    return shown
        .withState(joined(shown.state(), known.getFirst()))
        .withMemory(joined(shown.memory(), known.getLast()))
        .withActiveTurn(withAmbient(shown.activeTurn(), points));
  }

  /**
   * What was ambient at each point the turn has passed, out of the record of the call that asked
   * for the actions of that round.
   */
  private static List<List<InferenceRequestManifest.Section>> passed(TurnEvents turn) {
    return turn.events().stream()
        .filter(AgentEvent.ActionsRequested.class::isInstance)
        .map(AgentEvent.ActionsRequested.class::cast)
        .map(asked -> asked.manifest().map(InferenceRequestManifest::ambient).orElseGet(List::of))
        .toList();
  }

  /** What the sources gave, out of records that name the harness's own sections too. */
  private List<List<Section>> recorded(
      AgentId agentId, List<List<InferenceRequestManifest.Section>> named) {
    return records.sections(
        agentId,
        named.stream()
            .map(sections ->
                sections.stream()
                    .filter(section -> !AgentKnowledge.KIND.equals(section.kind()))
                    .toList())
            .toList());
  }

  private List<Section> ask(String stratum, List<Source> sources, AgentId agentId, Turn active) {
    List<Section> given = new ArrayList<>();
    for (Source source : sources) {
      String text;
      try {
        text = source.source().apply(agentId, active);
      } catch (RuntimeException e) {
        LOG.error(
            "{}/{}: the {} source {} threw {}",
            type.value(),
            agentId.value(),
            stratum,
            source.name(),
            e.getClass().getName());
        throw new AgentTasks.Unquoted(e);
      }
      if (text != null && !text.isBlank()) {
        given.add(new Section(source.name(), text));
      }
    }
    return given;
  }

  /** The points are before the first call and after each round. */
  private static Turn withAmbient(Turn turn, List<List<Section>> points) {
    List<Exchange> exchanges = new ArrayList<>();
    for (Exchange exchange : turn.exchanges()) {
      var point = points.get(exchanges.size() + 1);
      exchanges.add(
          new Exchange(exchange.request(), exchange.results(), joined(exchange.ambient(), point)));
    }
    return new Turn(
        turn.input(), joined(turn.ambient(), points.getFirst()), exchanges, turn.result());
  }

  private static List<Section> joined(List<Section> own, List<Section> given) {
    return Stream.concat(own.stream(), given.stream()).toList();
  }
}
