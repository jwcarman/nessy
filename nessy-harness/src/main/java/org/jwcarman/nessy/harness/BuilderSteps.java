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

import java.util.Objects;
import java.util.function.BiConsumer;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.NarrationListener;
import org.jwcarman.nessy.api.TurnPolicy;
import org.jwcarman.nessy.api.tool.ApprovalEnricher;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.pawl.TaskPolicy;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.tool.ToolSource;

/** The {@link HarnessBuilder}'s steps. Each call to {@code harness(..)} has its own settings. */
final class BuilderSteps {

  private BuilderSteps() {}

  static HarnessBuilder.Input start(HarnessFactory factory, AgentType type) {
    return new Input(factory, type);
  }

  private record Input(HarnessFactory factory, AgentType type) implements HarnessBuilder.Input {

    @Override
    public <I> HarnessBuilder.Facts<I> input(Class<I> inputType) {
      return input(inputType, InputRenderer.asString());
    }

    @Override
    public <I> HarnessBuilder.Facts<I> input(Class<I> inputType, InputRenderer<I> shownAs) {
      Objects.requireNonNull(inputType, "inputType");
      Objects.requireNonNull(shownAs, "shownAs");
      return new Facts<>(factory, type, inputType, shownAs);
    }
  }

  private record Facts<I>(
      HarnessFactory factory, AgentType type, Class<I> inputType, InputRenderer<I> shownAs)
      implements HarnessBuilder.Facts<I> {

    @Override
    public <F> HarnessBuilder.Instructions<I, F> facts(
        Class<F> factType, Customizer<FactsConfig<I, F>> facts) {
      Objects.requireNonNull(factType, "factType");
      Objects.requireNonNull(facts, "facts");
      HarnessConfig<I, F> config = config(shownAs);
      facts.customize(new FactsConfig<>(config));
      return text -> new Settings<>(factory, type, inputType, factType, config.copy(), text);
    }

    @Override
    public HarnessBuilder.Settings<I, Void> instructions(String text) {
      return new Settings<>(factory, type, inputType, null, config(shownAs), text);
    }

    private static <I, F> HarnessConfig<I, F> config(InputRenderer<I> shownAs) {
      return new HarnessConfig<I, F>().inputRenderer(shownAs);
    }
  }

  private static final class Settings<I, F> implements HarnessBuilder.Settings<I, F> {

    private final HarnessFactory factory;
    private final AgentType type;
    private final Class<I> inputType;
    private final Class<F> factType;
    private final HarnessConfig<I, F> config;

    /**
     * @param factType the family of facts, or null if the agents have no knowledge
     */
    private Settings(
        HarnessFactory factory,
        AgentType type,
        Class<I> inputType,
        Class<F> factType,
        HarnessConfig<I, F> config,
        String instructions) {
      this.factory = factory;
      this.type = type;
      this.inputType = inputType;
      this.factType = factType;
      this.config = config.instructions(instructions);
    }

    @Override
    public HarnessBuilder.Settings<I, F> inference(
        InferenceProvider model, InferenceOptions settings) {
      config.inference(model, settings);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> tools(ToolSource source, Approver approver) {
      config.tools(source, approver);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> tools(
        ToolSource source, Approver approver, TaskPolicy policy) {
      config.tools(source, approver, policy);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> tools(
        ToolSource source, Approver approver, Customizer<ToolsConfig<F>> customizer) {
      config.tools(source, approver, customizer);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> tools(SubagentHarness<?, ?> subagent, Approver approver) {
      config.tools(subagent, approver);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> enricher(KnowledgeEnricher<F> enricher) {
      config.enricher(enricher);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> enricher(ApprovalEnricher enricher) {
      config.enricher(enricher);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> history(HistoryContributor history) {
      config.history(history);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> history(
        HistoryContributor history, SummariesContributor summaries) {
      config.history(history, summaries);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> turnPolicy(TurnPolicy policy) {
      config.turnPolicy(policy);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> whenTurnEnds(BiConsumer<AgentId, Turn> callback) {
      config.whenTurnEnds(callback);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> listener(NarrationListener listener) {
      config.listener(listener);
      return this;
    }

    @Override
    public <O> HarnessBuilder.Answer<I, O> answer(Class<O> outputType) {
      Objects.requireNonNull(outputType, "outputType");
      return (name, description) -> {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(description, "description");
        return () ->
            factory.subagentHarness(
                type, inputType, factType, config, outputType, name, description);
      };
    }

    @Override
    public TellHarness<I> build() {
      return factory.tellHarness(type, inputType, factType, config);
    }
  }
}
