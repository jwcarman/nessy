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
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * What the agents of one harness know. Without {@code knowledge(..)} they know nothing, and nothing
 * is read.
 */
final class AgentKnowledge<I, F> {

  private final AgentType type;
  private final FactFamily<F> family;
  private final Facts<F> facts;

  private AgentKnowledge(AgentType type, FactFamily<F> family, Facts<F> facts) {
    this.type = type;
    this.family = family;
    this.facts = facts;
  }

  /**
   * @param settings what the harness was told of its knowledge, or null if it has none
   */
  static <I> AgentKnowledge<I, ?> of(
      KnowledgeConfig<I, ?> settings, JdbcTemplate jdbc, AgentType type) {
    return settings == null
        ? new AgentKnowledge<I, Object>(type, null, null)
        : having(settings, jdbc, type);
  }

  private static <I, F> AgentKnowledge<I, F> having(
      KnowledgeConfig<I, F> settings, JdbcTemplate jdbc, AgentType type) {
    return new AgentKnowledge<>(type, settings.family, new Facts<>(jdbc, type, settings.family));
  }

  /**
   * Reads what a call of a tool starts from.
   *
   * @throws FactFamily.UnreadableFact if a fact that is still known cannot be read
   */
  ToolRun<F> forTool(AgentId agentId, TurnId turn, CallId callId, IdempotencyKey key) {
    return new ToolRun<>(agentId, turn, callId, key, family, facts, known(agentId));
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
