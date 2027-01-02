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
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.ToolDescriptor;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.node.ObjectNode;

/**
 * What the agents of one harness know, and what the harness does with it. Without a family of facts
 * they know nothing, and nothing is read.
 */
final class AgentKnowledge<I, F> {

  /** The kind of the section that says what is known, in the state and in the ambient. */
  static final String KIND = "knowledge";

  /** What is known, read once, for making the context of one model call. */
  interface Reading {

    /** The section that says what was known at an event, if there is anything to say. */
    Optional<Section> asOf(Seq event);

    /** Whether anything was established, refuted or cleared after one event and by another. */
    boolean changed(Seq after, Seq upTo);

    boolean offers(ToolDescriptor tool);
  }

  /** A harness with nothing to show, which offers every tool. */
  private static final Reading NOTHING =
      new Reading() {
        @Override
        public Optional<Section> asOf(Seq event) {
          return Optional.empty();
        }

        @Override
        public boolean changed(Seq after, Seq upTo) {
          return false;
        }

        @Override
        public boolean offers(ToolDescriptor tool) {
          return true;
        }
      };

  /** What an enricher, and whoever chooses the tools, is given. */
  private record ReadOnly<F>(AgentId agentId, TurnId turn, Knowledge<F> knowledge)
      implements AgentContext<F> {}

  private final AgentType type;
  private final RecordFamily<F> family;
  private final Facts<F> facts;
  private final BiConsumer<I, InputContext<F>> factsFromInput;
  private final List<KnowledgeEnricher<F>> enrichers;
  private final KnowledgeRenderer<F> renderer;
  private final Bindings<F> bindings;

  private AgentKnowledge(
      AgentType type,
      RecordFamily<F> family,
      Facts<F> facts,
      BiConsumer<I, InputContext<F>> factsFromInput,
      List<KnowledgeEnricher<F>> enrichers,
      KnowledgeRenderer<F> renderer,
      Bindings<F> bindings) {
    this.type = type;
    this.family = family;
    this.facts = facts;
    this.factsFromInput = factsFromInput;
    this.enrichers = List.copyOf(enrichers);
    this.renderer = renderer;
    this.bindings = bindings;
  }

  /**
   * @param family its facts, or null if it has none
   */
  static <I, F> AgentKnowledge<I, F> of(
      BuilderSteps.Chosen<I, F> settings,
      RecordFamily<F> family,
      Bindings<F> bindings,
      JdbcTemplate jdbc,
      Codecs codecs) {
    return new AgentKnowledge<>(
        codecs.type(),
        family,
        family == null ? null : new Facts<>(jdbc, codecs, family),
        settings.factsFromInput,
        settings.allEnrichers(),
        settings.knowledgeRenderer,
        bindings);
  }

  /** Whether a new input is looked at for facts, which runs the application's code. */
  boolean takesFactsFromInput() {
    return factsFromInput != null;
  }

  /**
   * Finds what a new input changes, before its turn starts. What is returned saves it, as of the
   * event that started the turn, and needs what {@link Facts#save} needs.
   *
   * @throws RecordFamily.UnreadableRecord if the changes need what is known and it cannot be read
   */
  Consumer<Seq> fromInput(AgentId agentId, TurnId turn, I input) {
    if (factsFromInput == null) {
      return _ -> {};
    }
    var run = new InputRun<>(agentId, turn, family, facts);
    run.find(input, factsFromInput);
    return run::saveAt;
  }

  /**
   * Reads what a model call is shown and offered. Nothing is read unless there is something to show
   * or to choose with it.
   *
   * @param turnBegan the event that started the turn
   * @param past the turns before it whose facts are told of
   * @throws RecordFamily.UnreadableRecord from here or from what is returned, if a fact that is
   *     needed cannot be read
   */
  Reading reading(AgentId agentId, TurnId turn, Seq turnBegan, List<FactLog.Span> past) {
    boolean choosing = bindings.anyHidden();
    if (renderer == null && !choosing) {
      return NOTHING;
    }
    var log = facts == null ? new FactLog<F>(List.of()) : facts.read(agentId);
    AgentContext<F> now =
        choosing ? new ReadOnly<>(agentId, turn, new Known<>(log.knownNow())) : null;
    return new Reading() {
      @Override
      public Optional<Section> asOf(Seq event) {
        if (renderer == null) {
          return Optional.empty();
        }
        var text =
            renderer.render(new Known<>(log.known(event)), log.refuted(event, turnBegan, past));
        return text.isBlank() ? Optional.empty() : Optional.of(new Section(KIND, text));
      }

      @Override
      public boolean changed(Seq after, Seq upTo) {
        return log.changed(after, upTo);
      }

      @Override
      public boolean offers(ToolDescriptor tool) {
        return bindings
            .find(tool.name())
            .flatMap(Binding::offered)
            .map(offered -> offered.test(tool, now))
            .orElse(true);
      }
    };
  }

  /**
   * Runs the harness's enrichers and then those of the tool, and gives the evidence. What is known
   * is read only if there are any.
   *
   * @throws RecordFamily.UnreadableRecord if a fact that is still known cannot be read
   */
  ObjectNode gather(ApprovalRequest request) {
    var ofTheTool =
        bindings.find(request.toolName().value()).map(Binding::enrichers).orElse(List.of());
    if (!enrichers.isEmpty() || !ofTheTool.isEmpty()) {
      var context =
          new ReadOnly<F>(request.agentId(), request.turn(), new Known<>(known(request.agentId())));
      enrichers.forEach(enricher -> enricher.enrich(request, context));
      ofTheTool.forEach(enricher -> enricher.enrich(request, context));
    }
    return request.evidence();
  }

  /**
   * Reads what a call of a tool starts from.
   *
   * @throws RecordFamily.UnreadableRecord if a fact that is still known cannot be read
   */
  ToolRun<F> forTool(AgentId agentId, TurnId turn, Block.ToolCall call, IdempotencyKey key) {
    return new ToolRun<>(agentId, turn, call, key, family, facts, known(agentId));
  }

  /**
   * @throws IllegalArgumentException unless the type is this harness's family of facts
   */
  <T> Knowledge<T> read(AgentId agentId, Class<T> factType) {
    if (family == null || family.type() != factType) {
      throw new IllegalArgumentException(
          type.value() + " has no knowledge of " + factType.getName());
    }
    return new Known<>(known(agentId).stream().map(factType::cast).toList());
  }

  private List<F> known(AgentId agentId) {
    return facts == null ? List.of() : facts.read(agentId).knownNow();
  }
}
