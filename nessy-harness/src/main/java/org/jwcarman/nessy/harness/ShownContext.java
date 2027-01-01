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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.Schema;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.Turn;

/**
 * Makes what the model is shown and offered in one call.
 *
 * <p>Within a turn, a later call begins as the earlier one did. What is known is said as of the
 * turn's start, and again after each round that changed it, as of the end of that round. A round
 * lasts until the model asks for the next one.
 */
final class ShownContext {

  /** The names that a vendor takes. */
  private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9_-]{1,64}");

  private static final String GONE = "No longer available";
  private static final Schema ANY_OBJECT = new Schema("{\"type\":\"object\"}");

  private final String instructions;
  private final List<ToolDescriptor> tools;
  private final AgentKnowledge<?, ?> knowledge;

  ShownContext(String instructions, List<ToolDescriptor> tools, AgentKnowledge<?, ?> knowledge) {
    this.instructions = instructions;
    this.tools = List.copyOf(tools);
    this.knowledge = knowledge;
  }

  /**
   * @param turn the turn under way
   * @param events everything that has happened to the agent
   * @param past what is shown of the turns before it
   * @param active the turn under way, as far as it has got
   */
  InferenceContext of(
      AgentId agentId, TurnId turn, List<AgentEvent> events, ShownPast past, Turn active) {
    var began = began(turn, events);
    var reading = knowledge.reading(agentId, turn, began, factsFrom(turn, events, past));
    return new InferenceContext(
        instructions,
        offered(reading, called(past.history(), active)),
        past.summaries(),
        past.history(),
        reading.asOf(began).stream().toList(),
        List.of(),
        withWhatChanged(reading, turn, events, active));
  }

  private static Seq began(TurnId turn, List<AgentEvent> events) {
    return events.stream()
        .filter(AgentEvent.TurnStarted.class::isInstance)
        .map(AgentEvent.TurnStarted.class::cast)
        .filter(started -> started.turn().equals(turn))
        .map(AgentEvent.TurnStarted::seq)
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("turn " + turn + " never started"));
  }

  /**
   * The turns whose facts are told of: those shown and the one under way. A summary may repeat a
   * fact from any turn, so with summaries it is every turn that was not refused.
   */
  private static Set<TurnId> factsFrom(TurnId turn, List<AgentEvent> events, ShownPast past) {
    if (past.summarized()) {
      return notRefused(events);
    }
    return Stream.concat(past.turns().stream().map(ShownPast.Shown::id), Stream.of(turn))
        .collect(Collectors.toSet());
  }

  private static Set<TurnId> notRefused(List<AgentEvent> events) {
    var refused =
        events.stream()
            .filter(AgentEvent.InferenceRefused.class::isInstance)
            .map(event -> ((AgentEvent.InferenceRefused) event).turn())
            .collect(Collectors.toSet());
    return events.stream()
        .filter(AgentEvent.TurnStarted.class::isInstance)
        .map(event -> ((AgentEvent.TurnStarted) event).turn())
        .filter(turn -> !refused.contains(turn))
        .collect(Collectors.toSet());
  }

  /** The names of the tools called in the turns the model is shown, in the order first called. */
  private static Set<String> called(List<Turn> history, Turn active) {
    return Stream.concat(history.stream(), Stream.of(active))
        .flatMap(turn -> turn.exchanges().stream())
        .flatMap(exchange -> exchange.calls().stream())
        .map(Block.ToolCall::tool)
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }

  /**
   * The harness's tools that are said yes to or were called, then a stand-in for each tool that was
   * called and is gone.
   */
  private List<ToolDescriptor> offered(AgentKnowledge.Reading reading, Set<String> called) {
    List<ToolDescriptor> offered = new ArrayList<>();
    for (ToolDescriptor tool : tools) {
      if (called.contains(tool.name()) || reading.offers(tool)) {
        offered.add(tool);
      }
    }
    var own = tools.stream().map(ToolDescriptor::name).collect(Collectors.toSet());
    called.stream()
        .filter(name -> !own.contains(name) && NAME.matcher(name).matches())
        .forEach(name -> offered.add(new ToolDescriptor(name, GONE, ANY_OBJECT)));
    return offered;
  }

  /** The turn under way, with what is known said again after each round that changed it. */
  private static Turn withWhatChanged(
      AgentKnowledge.Reading reading, TurnId turn, List<AgentEvent> events, Turn active) {
    var requests = requests(turn, events);
    List<Exchange> exchanges = new ArrayList<>(active.exchanges());
    for (int round = 0; round < exchanges.size(); round++) {
      var asked = events.get(requests.get(round)).seq();
      int after = round + 1 < requests.size() ? requests.get(round + 1) : events.size();
      var end = events.get(after - 1).seq();
      if (reading.changed(asked, end)) {
        var exchange = exchanges.get(round);
        exchanges.set(
            round,
            new Exchange(
                exchange.request(), exchange.results(), reading.asOf(end).stream().toList()));
      }
    }
    return new Turn(active.input(), active.ambient(), exchanges, active.result());
  }

  /** Where in the events each of the turn's requests for actions is. */
  private static List<Integer> requests(TurnId turn, List<AgentEvent> events) {
    List<Integer> requests = new ArrayList<>();
    for (int i = 0; i < events.size(); i++) {
      if (events.get(i) instanceof AgentEvent.ActionsRequested requested
          && requested.turn().equals(turn)) {
        requests.add(i);
      }
    }
    return requests;
  }
}
