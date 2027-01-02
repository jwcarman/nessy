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
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest.ShownTurns;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest.TurnRange;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.ToolChoice;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.Turn;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Writes what a model call was shown, each part stored and named by reference, and reads the past
 * back from it.
 *
 * <p>A run of turns stands for the turns between its ends that {@link TurnEvents#mayBeShown may be
 * shown}. A refused turn, or one that failed for good, does not end a run, and a turn left out
 * does.
 *
 * <p>The documents are built field by field in a fixed order, so the same part always has the same
 * reference.
 */
final class CallRecords {

  private final Contents contents;
  private final Transcript transcript;
  private final TransactionTemplate transactions;

  CallRecords(Contents contents, Transcript transcript, TransactionTemplate transactions) {
    this.contents = contents;
    this.transcript = transcript;
    this.transactions = transactions;
  }

  /**
   * @param shown what the model is shown
   * @param past the past that {@code shown} holds, and which of its turns are shown differently
   * @param turns every turn of the agent
   */
  InferenceRequestManifest write(
      AgentId agentId,
      InferenceContext shown,
      InferenceOptions options,
      ShownPast past,
      List<TurnEvents> turns) {
    // One transaction, so that a record is written whole or not at all.
    return transactions.execute(status ->
        new InferenceRequestManifest(
            HarnessVersion.current(),
            text(agentId, shown.instructions()),
            contents.putDocument(agentId, tools(shown.tools(), options.toolChoice())),
            options
                .answerSchema()
                .map(schema -> contents.putDocument(agentId, parse(schema.json()))),
            contents.putDocument(agentId, options(options)),
            Optional.empty(),
            Optional.empty(),
            named(agentId, shown.memory()),
            named(agentId, shown.state()),
            named(agentId, ambient(shown.activeTurn())),
            named(agentId, past.summaries()),
            runs(agentId, past, turns)));
  }

  /**
   * The past a record names, out of the turns shown and no others.
   *
   * @param turns every turn of the agent
   */
  ShownPast past(AgentId agentId, InferenceRequestManifest manifest, List<TurnEvents> turns) {
    var handedOn = handedOn(turns);
    List<TurnEvents> unchanged = new ArrayList<>();
    for (ShownTurns run : manifest.history()) {
      if (run.instead().isEmpty()) {
        unchanged.addAll(
            handedOn.subMap(run.turns().from(), true, run.turns().through(), true).values());
      }
    }
    var replayed = transcript.read(agentId, unchanged);
    var documents =
        contents.getDocuments(
            agentId, manifest.history().stream().flatMap(run -> run.instead().stream()).toList());
    List<ShownPast.Shown> shown = new ArrayList<>();
    for (ShownTurns run : manifest.history()) {
      var from = run.turns().from();
      run.instead()
          .ifPresentOrElse(
              ref -> shown.add(new ShownPast.Shown(from, turn(from, documents.get(ref)), true)),
              () ->
                  handedOn
                      .subMap(from, true, run.turns().through(), true)
                      .keySet()
                      .forEach(id -> shown.add(new ShownPast.Shown(id, replayed.get(id), false))));
    }
    return new ShownPast(sections(agentId, List.of(manifest.summaries())).getFirst(), shown);
  }

  /**
   * The sections that records name, each list as it was named, all read together.
   *
   * @throws IllegalStateException if any of them is not there
   */
  List<List<Section>> sections(
      AgentId agentId, List<List<InferenceRequestManifest.Section>> named) {
    var content =
        contents.get(
            agentId,
            named.stream()
                .flatMap(List::stream)
                .map(InferenceRequestManifest.Section::content)
                .toList());
    return named.stream()
        .map(sections ->
            sections.stream()
                .map(section ->
                    new Section(
                        section.kind(),
                        ((Block.Text) content.get(section.content()).getFirst()).text()))
                .toList())
        .toList();
  }

  private static Turn turn(TurnId id, JsonNode document) {
    try {
      return StoredJson.MAPPER.treeToValue(document, Turn.class);
    } catch (JacksonException e) {
      // Without the cause, which quotes what was stored.
      throw new IllegalStateException(
          "what was shown in place of turn "
              + id.value()
              + " cannot be read ("
              + e.getClass().getSimpleName()
              + ")");
    }
  }

  private List<ShownTurns> runs(AgentId agentId, ShownPast past, List<TurnEvents> turns) {
    var handedOn = handedOn(turns);
    List<ShownTurns> runs = new ArrayList<>();
    TurnId from = null;
    TurnId through = null;
    for (ShownPast.Shown shown : past.turns()) {
      // The run goes on if this is the very next turn that could have been shown.
      boolean goesOn =
          from != null && !shown.differently() && shown.id().equals(handedOn.higherKey(through));
      if (!goesOn && from != null) {
        runs.add(unchanged(from, through));
        from = null;
      }
      if (shown.differently()) {
        var ref = contents.putDocument(agentId, StoredJson.MAPPER.valueToTree(shown.turn()));
        runs.add(new ShownTurns(new TurnRange(shown.id(), shown.id()), Optional.of(ref)));
      } else {
        from = goesOn ? from : shown.id();
        through = shown.id();
      }
    }
    if (from != null) {
      runs.add(unchanged(from, through));
    }
    return runs;
  }

  private static ShownTurns unchanged(TurnId from, TurnId through) {
    return new ShownTurns(new TurnRange(from, through), Optional.empty());
  }

  /** The turns that {@link TurnEvents#mayBeShown may be shown}, by id. */
  private static NavigableMap<TurnId, TurnEvents> handedOn(List<TurnEvents> turns) {
    NavigableMap<TurnId, TurnEvents> handedOn = new TreeMap<>();
    for (TurnEvents turn : turns) {
      if (turn.mayBeShown()) {
        handedOn.put(turn.id(), turn);
      }
    }
    return handedOn;
  }

  /** What was said with the newest round of the turn under way, or with the turn before any. */
  private static List<Section> ambient(Turn active) {
    List<Exchange> exchanges = active.exchanges();
    return exchanges.isEmpty() ? active.ambient() : exchanges.getLast().ambient();
  }

  private PayloadRef text(AgentId agentId, String text) {
    return contents.put(agentId, List.of(new Block.Text(text)));
  }

  private List<InferenceRequestManifest.Section> named(AgentId agentId, List<Section> sections) {
    return sections.stream()
        .map(section ->
            new InferenceRequestManifest.Section(section.kind(), text(agentId, section.text())))
        .toList();
  }

  /** The tools in the order offered, and the choice this call makes among them. */
  private static JsonNode tools(List<ToolDescriptor> tools, ToolChoice choice) {
    ObjectNode document = StoredJson.MAPPER.createObjectNode();
    ArrayNode offers = document.putArray("offers");
    for (ToolDescriptor tool : tools) {
      ObjectNode offer = offers.addObject();
      offer.put("name", tool.name());
      offer.put("description", tool.description());
      offer.set("arguments", parse(tool.arguments().json()));
      tool.output().ifPresent(output -> offer.set("output", parse(output.json())));
    }
    document.put("choice", choice.name());
    return document;
  }

  /** The model, the limit and the vendor's properties, which are sorted by name. */
  private static JsonNode options(InferenceOptions options) {
    ObjectNode document = StoredJson.MAPPER.createObjectNode();
    document.put("model", options.model());
    options.maxOutputTokens().ifPresent(max -> document.put("maxOutputTokens", max));
    ObjectNode properties = document.putObject("properties");
    Map<String, String> sorted = new TreeMap<>(options.properties());
    sorted.forEach(properties::put);
    return document;
  }

  private static JsonNode parse(String json) {
    return StoredJson.MAPPER.readTree(json);
  }
}
