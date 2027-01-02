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
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jwcarman.codec.BoundCodecFactory;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.BacklogPolicy;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.Stringifier;
import org.jwcarman.nessy.api.TurnPolicy;
import org.jwcarman.nessy.api.tool.ApprovalEnricher;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.tool.Tool;
import org.jwcarman.varve.tool.ToolSource;

/** The {@link HarnessBuilder}'s steps. Each call to {@code harness(..)} has its own settings. */
final class BuilderSteps {

  private BuilderSteps() {}

  static HarnessBuilder.Input start(HarnessFactory factory, AgentType type) {
    return new Input(factory, type);
  }

  /**
   * What has been chosen for one kind of agent: what suits every agent, and what is typed to its
   * inputs and facts.
   *
   * @param <I> what its agents are told
   * @param <F> its family of facts, or {@link Void} if they are told none and can learn none
   */
  static final class Chosen<I, F> {

    final HarnessConfig shared;
    String instructions;
    InputRenderer<I> renderer = InputRenderer.asString();

    /** What an input is called, or null if it is called by its class. */
    Stringifier<I> label;

    /** What decides which inputs wait, or null if every one is kept in order. */
    BacklogPolicy<I> backlogPolicy;

    final List<Bindings.Offer<F>> tools = new ArrayList<>();
    final List<ToolMethods> methods = new ArrayList<>();
    final List<Subagent> subagents = new ArrayList<>();
    final List<KnowledgeEnricher<F>> enrichers = new ArrayList<>();
    final List<TurnListener> listeners = new ArrayList<>();
    final List<Customizer<HarnessConfig>> features = new ArrayList<>();
    BiConsumer<I, InputContext<F>> factsFromInput;
    KnowledgeRenderer<F> knowledgeRenderer;

    Chosen() {
      this(new HarnessConfig());
    }

    private Chosen(HarnessConfig shared) {
      this.shared = shared;
    }

    /**
     * What is chosen now, which nothing chosen later on this object changes. A harness is built on
     * a copy, so that it shares none with the builder's steps or a customizer.
     */
    Chosen<I, F> copy() {
      var copy = new Chosen<I, F>(shared.copy());
      copy.own(this);
      copy.features.addAll(features);
      return copy;
    }

    /**
     * A copy with the features applied, those of every agent first, and what was chosen here over
     * them. The listeners of every agent's features stay with those of every agent, and those of
     * this agent's features join this one's.
     *
     * @throws IllegalArgumentException if two features set the same single value
     */
    Chosen<I, F> featured(AgentType type, List<Customizer<HarnessConfig>> everyAgents) {
      var set = new HarnessConfig(type);
      set.apply(everyAgents);
      int heardByEach = set.listeners.size();
      set.apply(features);
      var ofThisOne = set.listeners.subList(heardByEach, set.listeners.size());
      var featured = new Chosen<I, F>(set);
      featured.listeners.addAll(ofThisOne);
      ofThisOne.clear();
      set.take(shared);
      set.tools.addAll(shared.tools);
      set.methods.addAll(shared.methods);
      set.enrichers.addAll(shared.enrichers);
      set.listeners.addAll(shared.listeners);
      set.addShown(shared);
      featured.own(this);
      return featured;
    }

    /** Takes what is typed to this agent's inputs and facts, after what its features added. */
    private void own(Chosen<I, F> chosen) {
      instructions = chosen.instructions;
      renderer = chosen.renderer;
      label = chosen.label;
      backlogPolicy = chosen.backlogPolicy;
      tools.addAll(chosen.tools);
      methods.addAll(chosen.methods);
      subagents.addAll(chosen.subagents);
      enrichers.addAll(chosen.enrichers);
      listeners.addAll(chosen.listeners);
      factsFromInput = chosen.factsFromInput;
      knowledgeRenderer = chosen.knowledgeRenderer;
    }

    /** Every source of tools and how its calls are handled, those of every agent first. */
    List<Bindings.Offer<F>> offers() {
      Stream<Bindings.Offer<F>> everyAgents =
          shared.tools.stream()
              .map(added ->
                  new Bindings.Offer<>(
                      added.source(),
                      new Binding<F>(
                          added.approver(),
                          List.of(),
                          added.policy(),
                          Optional.empty(),
                          Optional.empty())));
      return Stream.concat(everyAgents, tools.stream()).toList();
    }

    /** The objects whose methods are tools, those of every agent first. */
    List<ToolMethods> allMethods() {
      return Stream.concat(shared.methods.stream(), methods.stream()).toList();
    }

    /** What adds evidence to every approval request, in order, those of every agent first. */
    List<KnowledgeEnricher<F>> allEnrichers() {
      Stream<KnowledgeEnricher<F>> everyAgents =
          shared.enrichers.stream().map(enricher -> without(enricher));
      return Stream.concat(everyAgents, enrichers.stream()).toList();
    }

    private static <F> KnowledgeEnricher<F> without(ApprovalEnricher enricher) {
      return (request, context) -> enricher.enrich(request);
    }

    Chosen<I, F> instructions(String text) {
      this.instructions = text;
      return this;
    }

    Chosen<I, F> inputRenderer(InputRenderer<I> inputRenderer) {
      this.renderer = Objects.requireNonNull(inputRenderer, "inputRenderer");
      return this;
    }

    Chosen<I, F> inputLabel(Stringifier<I> inputLabel) {
      this.label = Objects.requireNonNull(inputLabel, "label");
      return this;
    }

    Chosen<I, F> inference(InferenceProvider model, InferenceOptions settings) {
      shared.inference(model, settings);
      return this;
    }

    Chosen<I, F> tool(Tool tool, Approver approver) {
      return tool(tool, approver, Customizer.withDefaults());
    }

    Chosen<I, F> tool(Tool tool, Approver approver, Customizer<ToolsConfig<F>> customizer) {
      return offer(Objects.requireNonNull(tool, "tool"), approver, customizer);
    }

    Chosen<I, F> tool(Subagent subagent, Approver approver, Customizer<ToolsConfig<F>> customizer) {
      Objects.requireNonNull(subagent, "subagent");
      offer(subagent.running().tool(), approver, customizer);
      subagents.add(subagent);
      return this;
    }

    Chosen<I, F> toolSource(
        ToolSource source, Approver approver, Customizer<ToolsConfig<F>> customizer) {
      return offer(Objects.requireNonNull(source, "source"), approver, customizer);
    }

    Chosen<I, F> toolMethods(
        Object annotated, Approver approver, Customizer<ToolsConfig<F>> customizer) {
      var made = ToolMethods.of(annotated);
      offer(made, approver, customizer);
      methods.add(made);
      return this;
    }

    private Chosen<I, F> offer(
        ToolSource source, Approver approver, Customizer<ToolsConfig<F>> customizer) {
      Objects.requireNonNull(approver, "approver");
      Objects.requireNonNull(customizer, "settings");
      var settings = new ToolsConfig<F>();
      customizer.customize(settings);
      tools.add(
          new Bindings.Offer<>(
              source,
              new Binding<>(
                  approver,
                  List.copyOf(settings.enrichers),
                  settings.taskPolicy,
                  settings.offered,
                  settings.description)));
      return this;
    }

    Chosen<I, F> enricher(KnowledgeEnricher<F> enricher) {
      enrichers.add(Objects.requireNonNull(enricher, "enricher"));
      return this;
    }

    Chosen<I, F> enricher(ApprovalEnricher enricher) {
      Objects.requireNonNull(enricher, "enricher");
      return enricher((request, _) -> enricher.enrich(request));
    }

    Chosen<I, F> history(HistoryContributor history) {
      shared.history(history);
      return this;
    }

    Chosen<I, F> history(HistoryContributor history, SummariesContributor summaries) {
      shared.history(history, summaries);
      return this;
    }

    Chosen<I, F> encryption(BoundCodecFactory<? super Saved, byte[]> encryption) {
      shared.encryption(encryption);
      return this;
    }

    Chosen<I, F> state(String name, BiFunction<AgentId, Turn, String> source) {
      shared.state(name, source);
      return this;
    }

    Chosen<I, F> memory(String name, BiFunction<AgentId, Turn, String> source) {
      shared.memory(name, source);
      return this;
    }

    Chosen<I, F> ambient(String name, BiFunction<AgentId, Turn, String> source) {
      shared.ambient(name, source);
      return this;
    }

    /** The agents' own instructions, then those added to them, with a blank line before each. */
    String allInstructions() {
      return Stream.concat(Stream.of(instructions), shared.instructions.stream())
          .collect(Collectors.joining("\n\n"));
    }

    Chosen<I, F> turnPolicy(TurnPolicy policy) {
      shared.turnPolicy(policy);
      return this;
    }

    Chosen<I, F> feature(Customizer<HarnessConfig> feature) {
      features.add(Objects.requireNonNull(feature, "feature"));
      return this;
    }

    Chosen<I, F> listener(TurnListener listener) {
      listeners.add(Objects.requireNonNull(listener, "listener"));
      return this;
    }

    Chosen<I, F> factsFromInput(BiConsumer<I, InputContext<F>> facts) {
      this.factsFromInput = Objects.requireNonNull(facts, "facts");
      return this;
    }

    Chosen<I, F> knowledgeRenderer(KnowledgeRenderer<F> renderer) {
      this.knowledgeRenderer = Objects.requireNonNull(renderer, "renderer");
      return this;
    }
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
      RecordFamily.facts(factType);
      Chosen<I, F> chosen = chosen(shownAs);
      facts.customize(new FactsConfig<>(chosen));
      return text -> new Settings<>(factory, type, inputType, factType, chosen.copy(), text);
    }

    @Override
    public HarnessBuilder.Settings<I, Void> instructions(String text) {
      return new Settings<>(factory, type, inputType, null, chosen(shownAs), text);
    }

    private static <I, F> Chosen<I, F> chosen(InputRenderer<I> shownAs) {
      return new Chosen<I, F>().inputRenderer(shownAs);
    }
  }

  private static final class Settings<I, F> implements HarnessBuilder.Settings<I, F> {

    private final HarnessFactory factory;
    private final AgentType type;
    private final Class<I> inputType;
    private final Class<F> factType;
    private final Chosen<I, F> chosen;

    /**
     * @param factType the family of facts, or null if the agents have no knowledge
     */
    private Settings(
        HarnessFactory factory,
        AgentType type,
        Class<I> inputType,
        Class<F> factType,
        Chosen<I, F> chosen,
        String instructions) {
      this.factory = factory;
      this.type = type;
      this.inputType = inputType;
      this.factType = factType;
      this.chosen = chosen.instructions(instructions);
    }

    @Override
    public HarnessBuilder.Settings<I, F> inputLabel(Stringifier<I> label) {
      chosen.inputLabel(label);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> inference(
        InferenceProvider model, InferenceOptions settings) {
      chosen.inference(model, settings);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> tool(
        Tool tool, Approver approver, Customizer<ToolsConfig<F>> settings) {
      chosen.tool(tool, approver, settings);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> tool(
        Subagent subagent, Approver approver, Customizer<ToolsConfig<F>> settings) {
      chosen.tool(subagent, approver, settings);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> toolSource(
        ToolSource source, Approver approver, Customizer<ToolsConfig<F>> settings) {
      chosen.toolSource(source, approver, settings);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> toolMethods(
        Object annotated, Approver approver, Customizer<ToolsConfig<F>> settings) {
      chosen.toolMethods(annotated, approver, settings);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> enricher(KnowledgeEnricher<F> enricher) {
      chosen.enricher(enricher);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> enricher(ApprovalEnricher enricher) {
      chosen.enricher(enricher);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> history(HistoryContributor history) {
      chosen.history(history);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> history(
        HistoryContributor history, SummariesContributor summaries) {
      chosen.history(history, summaries);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> encryption(
        BoundCodecFactory<? super Saved, byte[]> encryption) {
      chosen.encryption(encryption);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> state(
        String name, BiFunction<AgentId, Turn, String> source) {
      chosen.state(name, source);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> memory(
        String name, BiFunction<AgentId, Turn, String> source) {
      chosen.memory(name, source);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> ambient(
        String name, BiFunction<AgentId, Turn, String> source) {
      chosen.ambient(name, source);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> turnPolicy(TurnPolicy policy) {
      chosen.turnPolicy(policy);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> feature(Customizer<HarnessConfig> feature) {
      chosen.feature(feature);
      return this;
    }

    @Override
    public HarnessBuilder.Settings<I, F> listener(TurnListener listener) {
      chosen.listener(listener);
      return this;
    }

    @Override
    public <R> HarnessBuilder.Finish<AskHarness<I, String, R>> deliver(
        Class<R> recipientType, BiConsumer<? super R, ? super AskOutcome<String>> handler) {
      return answer(String.class).deliver(recipientType, handler);
    }

    @Override
    public <R> HarnessBuilder.Finish<AskHarness<I, String, R>> deliver(
        Class<R> recipientType, OutcomeHandler<R, String> handler) {
      return answer(String.class).deliver(recipientType, handler);
    }

    @Override
    public <O> HarnessBuilder.Answer<I, O> answer(Class<O> outputType) {
      Objects.requireNonNull(outputType, "outputType");
      return new Answering<>(this, outputType);
    }

    @Override
    public HarnessBuilder.Finish<TellHarness<I>> backlogPolicy(BacklogPolicy<I> policy) {
      Objects.requireNonNull(policy, "policy");
      return () -> {
        // Set on a copy, so that the builder's steps, which can still be asked for answers, have no
        // policy.
        var told = chosen.copy();
        told.backlogPolicy = policy;
        return factory.tellHarness(type, inputType, factType, told);
      };
    }

    @Override
    public TellHarness<I> build() {
      return factory.tellHarness(type, inputType, factType, chosen);
    }
  }

  private record Answering<I, F, O>(Settings<I, F> settings, Class<O> outputType)
      implements HarnessBuilder.Answer<I, O> {

    @Override
    public <R> HarnessBuilder.Finish<AskHarness<I, O, R>> deliver(
        Class<R> recipientType, BiConsumer<? super R, ? super AskOutcome<O>> handler) {
      Objects.requireNonNull(handler, "handler");
      return deliver(
          recipientType, (recipient, outcome, delivery) -> handler.accept(recipient, outcome));
    }

    @Override
    public <R> HarnessBuilder.Finish<AskHarness<I, O, R>> deliver(
        Class<R> recipientType, OutcomeHandler<R, O> handler) {
      // Looked at now, so that a type that cannot be a recipient is refused where it is named.
      var recipients = RecordFamily.recipients(recipientType);
      Objects.requireNonNull(handler, "handler");
      return () ->
          settings.factory.askHarness(
              settings.type,
              settings.inputType,
              settings.factType,
              settings.chosen,
              outputType,
              recipients,
              handler);
    }

    @Override
    public HarnessBuilder.Finish<Subagent> subagent(String name, String description) {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(description, "description");
      return () ->
          settings.factory.subagent(
              settings.type,
              settings.inputType,
              settings.factType,
              settings.chosen,
              outputType,
              name,
              description);
    }
  }
}
