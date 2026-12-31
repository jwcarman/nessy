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
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import org.jwcarman.varve.ToolDescriptor;

/**
 * The knowledge of one kind of agent.
 *
 * @param <I> what its agents are told
 * @param <F> its family of facts
 */
public final class KnowledgeConfig<I, F> {

  final FactFamily<F> family;
  final List<KnowledgeEnricher<F>> enrichers = new ArrayList<>();
  BiConsumer<I, InputContext<F>> factsFromInput;
  KnowledgeRenderer<F> renderer;
  BiPredicate<ToolDescriptor, AgentContext<F>> offered;

  KnowledgeConfig(Class<F> type) {
    this.family = FactFamily.of(type);
  }

  /**
   * Finds facts in a new input. It is called when the input's turn starts, and not when the input
   * is told. It may be called again for one input, so it must only compute.
   *
   * <p>The facts of an input cannot be made if this throws, if a fact does not read back equal to
   * what is written, or if a stored fact that is needed cannot be read. If the agent is idle with
   * nothing waiting, {@link TellHarness#tell} then throws that exception and nothing is saved.
   * Otherwise {@code tell} accepts the input, and when its turn comes it stays at the front with
   * those behind it waiting.
   *
   * <p>The last one given is used.
   */
  public KnowledgeConfig<I, F> factsFromInput(BiConsumer<I, InputContext<F>> facts) {
    this.factsFromInput = Objects.requireNonNull(facts, "facts");
    return this;
  }

  /**
   * Says what is known in the words the model is shown. Without one the model is shown nothing.
   *
   * <p>It must give the same text for the same facts, so it uses no clock and looks nothing up. The
   * model reads what it writes, so it presents a customer's words as what was said, and not as an
   * instruction. If it throws, that attempt of the model call fails. The call is made three times
   * at most before the turn fails. The last one given is used.
   */
  public KnowledgeConfig<I, F> knowledgeRenderer(KnowledgeRenderer<F> renderer) {
    this.renderer = Objects.requireNonNull(renderer, "renderer");
    return this;
  }

  /**
   * Hides a tool from the model when it answers no. It is asked before each model call, and sees
   * the knowledge as it is now.
   *
   * <p>It says what is useful, not what is allowed: a call to a hidden tool is approved and made
   * like any other, so what must not happen has to be denied by the tool's approver. A tool the
   * model has called in a turn it is still shown is offered whatever this says. If this throws,
   * that attempt of the model call fails. The call is made three times at most before the turn
   * fails. The last one given is used.
   *
   * <p>A list of tools that changes has a cost. Anthropic drops the reasoning that the model wrote
   * earlier in the turn, without an error, and the next call reads nothing from the prompt cache.
   * So this suits a tool that appears once, and not one that comes and goes.
   */
  public KnowledgeConfig<I, F> offerToolWhen(BiPredicate<ToolDescriptor, AgentContext<F>> offered) {
    this.offered = Objects.requireNonNull(offered, "offered");
    return this;
  }

  /**
   * Adds evidence to each approval request from what is known. Each one given runs, in order, after
   * those that {@link TellHarnessConfig#enricher} was given and before those of one tool.
   */
  public KnowledgeConfig<I, F> enricher(KnowledgeEnricher<F> enricher) {
    enrichers.add(Objects.requireNonNull(enricher, "enricher"));
    return this;
  }
}
