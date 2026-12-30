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
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.varve.Block;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * What the agents of one harness know. Without {@code knowledge(..)} they know nothing, and nothing
 * is read.
 */
final class AgentKnowledge<I, F> {

  /** What an enricher is given. */
  private record ReadOnly<F>(AgentId agentId, TurnId turn, Knowledge<F> knowledge)
      implements AgentContext<F> {}

  private final AgentType type;
  private final FactFamily<F> family;
  private final Facts<F> facts;
  private final BiConsumer<I, InputContext<F>> factsFromInput;
  private final List<KnowledgeEnricher<F>> enrichers;

  private AgentKnowledge(
      AgentType type,
      FactFamily<F> family,
      Facts<F> facts,
      BiConsumer<I, InputContext<F>> factsFromInput,
      List<KnowledgeEnricher<F>> enrichers) {
    this.type = type;
    this.family = family;
    this.facts = facts;
    this.factsFromInput = factsFromInput;
    this.enrichers = List.copyOf(enrichers);
  }

  /**
   * @param settings what the harness was told of its knowledge, or null if it has none
   */
  static <I> AgentKnowledge<I, ?> of(
      KnowledgeConfig<I, ?> settings, JdbcTemplate jdbc, AgentType type) {
    return settings == null
        ? new AgentKnowledge<I, Object>(type, null, null, null, List.of())
        : having(settings, jdbc, type);
  }

  private static <I, F> AgentKnowledge<I, F> having(
      KnowledgeConfig<I, F> settings, JdbcTemplate jdbc, AgentType type) {
    return new AgentKnowledge<>(
        type,
        settings.family,
        new Facts<>(jdbc, type, settings.family),
        settings.factsFromInput,
        settings.enrichers);
  }

  /**
   * Finds what a new input changes, before its turn starts. What is returned saves it, as of the
   * event that started the turn, and needs what {@link Facts#save} needs.
   *
   * @throws FactFamily.UnreadableFact if the changes need what is known and it cannot be read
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
   * Runs the enrichers that use facts. What is known is read only if there are any.
   *
   * @throws FactFamily.UnreadableFact if a fact that is still known cannot be read
   */
  void enrich(ApprovalRequest request) {
    if (enrichers.isEmpty()) {
      return;
    }
    var context =
        new ReadOnly<F>(request.agentId(), request.turn(), new Known<>(known(request.agentId())));
    enrichers.forEach(enricher -> enricher.enrich(request, context));
  }

  /**
   * Reads what a call of a tool starts from.
   *
   * @throws FactFamily.UnreadableFact if a fact that is still known cannot be read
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
