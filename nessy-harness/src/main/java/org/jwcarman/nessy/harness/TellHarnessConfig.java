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
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.TurnPolicy;
import org.jwcarman.nessy.api.tool.ApprovalEnricher;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.pawl.TaskPolicy;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.tool.ToolSource;

/**
 * What one kind of agent is made of. Instructions and a model are needed.
 *
 * @param <I> what its agents are told
 */
public final class TellHarnessConfig<I> {

  String instructions;
  InferenceProvider provider;
  InferenceOptions options;
  InputRenderer<I> renderer = InputRenderer.asString();
  TurnPolicy turnPolicy = TurnPolicy.calls(20, 25);
  BiConsumer<AgentId, Turn> whenTurnEnds = (agentId, turn) -> {};
  final List<Bindings.Offer> tools = new ArrayList<>();
  final List<ApprovalEnricher> enrichers = new ArrayList<>();
  KnowledgeConfig<I, ?> knowledge;

  TellHarnessConfig() {}

  public TellHarnessConfig<I> instructions(String text) {
    this.instructions = text;
    return this;
  }

  public TellHarnessConfig<I> inference(InferenceProvider model, InferenceOptions settings) {
    this.provider = Objects.requireNonNull(model, "provider");
    this.options = Objects.requireNonNull(settings, "options");
    return this;
  }

  /** How an input becomes content. Unless told otherwise, the model reads its string. */
  public TellHarnessConfig<I> inputRenderer(InputRenderer<I> inputRenderer) {
    this.renderer = Objects.requireNonNull(inputRenderer, "inputRenderer");
    return this;
  }

  /**
   * How long a turn may go on. Unless told otherwise, the model must answer after 20 calls and the
   * turn fails after 25.
   */
  public TellHarnessConfig<I> turnPolicy(TurnPolicy policy) {
    this.turnPolicy = Objects.requireNonNull(policy, "turnPolicy");
    return this;
  }

  /** Tools that run once, and who says whether each call may be made. */
  public TellHarnessConfig<I> tools(ToolSource source, Approver approver) {
    return offer(source, approver, Optional.empty());
  }

  /**
   * Tools with a policy of their own. {@code TaskPolicy.retrying(n)} is for tools that are safe to
   * repeat.
   *
   * <p>The policy replaces the harness's own, attempt timeout included: an attempt has 10 minutes
   * without a policy, and 1 minute with {@code TaskPolicy.retrying(n)} unless {@code
   * attemptTimeout} says otherwise. An attempt that outlives it is presumed lost and nothing stops
   * it, so a tool that takes longer may be running several times at once.
   */
  public TellHarnessConfig<I> tools(ToolSource source, Approver approver, TaskPolicy policy) {
    return offer(source, approver, Optional.of(policy));
  }

  /**
   * Adds evidence to each approval request before the approver is asked. Each one given runs, in
   * order, and before those given in {@link #knowledge}. If it throws, the request is tried three
   * times and then the call is not approved.
   *
   * <p>The evidence is then saved and closed. The approver cannot add to it, and if the approver
   * fails it is asked again with the same evidence.
   */
  public TellHarnessConfig<I> enricher(ApprovalEnricher enricher) {
    enrichers.add(Objects.requireNonNull(enricher, "enricher"));
    return this;
  }

  /**
   * Called when a turn is over. It may be called twice for one turn, and is called again if it
   * throws.
   */
  public TellHarnessConfig<I> whenTurnEnds(BiConsumer<AgentId, Turn> callback) {
    this.whenTurnEnds = Objects.requireNonNull(callback, "callback");
    return this;
  }

  /**
   * Gives its agents knowledge: facts of one sealed family of records, which tools establish and
   * refute.
   *
   * <p>What somebody said and what was looked up should be different records, and evidence for an
   * approval should come from what was looked up. Nothing checks this.
   *
   * @throws IllegalArgumentException if the type is not such a family
   * @throws IllegalStateException the second time
   */
  public <F> TellHarnessConfig<I> knowledge(
      Class<F> type, Customizer<KnowledgeConfig<I, F>> customizer) {
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(customizer, "customizer");
    if (knowledge != null) {
      throw new IllegalStateException("knowledge(..) may be called once");
    }
    var settings = new KnowledgeConfig<I, F>(type);
    customizer.customize(settings);
    this.knowledge = settings;
    return this;
  }

  private TellHarnessConfig<I> offer(
      ToolSource source, Approver approver, Optional<TaskPolicy> policy) {
    tools.add(
        new Bindings.Offer(
            Objects.requireNonNull(source, "source"),
            Objects.requireNonNull(approver, "approver"),
            policy));
    return this;
  }
}
