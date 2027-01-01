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

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiConsumer;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.Narration;
import org.jwcarman.nessy.api.NarrationListener;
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
 * @param <F> its family of facts, or {@link Void} if they are told none and can learn none
 */
public final class HarnessConfig<I, F> {

  private static final int DEFAULT_CAP = 100_000;

  String instructions;
  InferenceProvider provider;
  InferenceOptions options;
  InputRenderer<I> renderer = InputRenderer.asString();
  TurnPolicy turnPolicy = TurnPolicy.calls(20, 25);
  BiConsumer<AgentId, Turn> whenTurnEnds = (agentId, turn) -> {};
  final List<Bindings.Offer<F>> tools = new ArrayList<>();
  final List<SubagentCalls.Subagent> subagents = new ArrayList<>();
  final List<KnowledgeEnricher<F>> enrichers = new ArrayList<>();
  final List<NarrationListener> listeners = new ArrayList<>();
  BiConsumer<I, InputContext<F>> factsFromInput;
  KnowledgeRenderer<F> knowledgeRenderer;
  Duration answersKept;
  HistoryContributor history;
  SummariesContributor summaries;

  HarnessConfig() {}

  /**
   * These settings as they are now, which nothing set later on this object changes. A harness is
   * built on a copy, so that it shares none with the builder's steps or a customizer.
   */
  HarnessConfig<I, F> copy() {
    var copy = new HarnessConfig<I, F>();
    copy.instructions = instructions;
    copy.provider = provider;
    copy.options = options;
    copy.renderer = renderer;
    copy.turnPolicy = turnPolicy;
    copy.whenTurnEnds = whenTurnEnds;
    copy.tools.addAll(tools);
    copy.subagents.addAll(subagents);
    copy.enrichers.addAll(enrichers);
    copy.listeners.addAll(listeners);
    copy.factsFromInput = factsFromInput;
    copy.knowledgeRenderer = knowledgeRenderer;
    copy.answersKept = answersKept;
    copy.history = history;
    copy.summaries = summaries;
    return copy;
  }

  /**
   * Chooses the turns of the past that the model is shown. Unless told otherwise, {@link
   * HistoryContributor#capped} of 100,000 tokens. The whole history is always stored, whatever is
   * chosen.
   *
   * <p>A rule that moves the start of the history on every turn, such as the last ten turns,
   * defeats the vendor's cache: the vendor cannot reuse any of the history. The turns left out are
   * said to be missing in one line that never changes.
   *
   * <p>A contributor is asked for the turn's first model call, and the later calls of the turn are
   * shown the same. It is asked in a short read-only transaction while the context is built, and
   * must not call a model there.
   *
   * @throws IllegalArgumentException if the history is set already
   */
  public HarnessConfig<I, F> history(HistoryContributor history) {
    return choose(Objects.requireNonNull(history, "history"), null);
  }

  /**
   * Chooses the turns of the past that the model is shown, and what it is told of the others.
   * Summaries are set together with the history that fits them: if the summaries cover turns 1 to
   * 400, the history has to start at 401. The harness adds no line of its own about turns left out,
   * even if the summaries are empty.
   *
   * <p>As for {@link #history(HistoryContributor)}: the whole history is always stored, a rule that
   * moves the start of the history on every turn defeats the vendor's cache, and neither
   * contributor may call a model while the context is built. Both are asked against one view of the
   * database, in one read-only transaction.
   *
   * @throws IllegalArgumentException if the history is set already
   */
  public HarnessConfig<I, F> history(HistoryContributor history, SummariesContributor summaries) {
    return choose(
        Objects.requireNonNull(history, "history"), Objects.requireNonNull(summaries, "summaries"));
  }

  private HarnessConfig<I, F> choose(HistoryContributor chosen, SummariesContributor told) {
    if (this.history != null) {
      throw new IllegalArgumentException(
          "the history is set twice: to " + this.history + " and to " + chosen);
    }
    this.history = chosen;
    this.summaries = told;
    return this;
  }

  HistoryContributor chosenHistory() {
    return history == null ? HistoryContributor.capped(DEFAULT_CAP) : history;
  }

  public HarnessConfig<I, F> instructions(String text) {
    this.instructions = text;
    return this;
  }

  public HarnessConfig<I, F> inference(InferenceProvider model, InferenceOptions settings) {
    this.provider = Objects.requireNonNull(model, "provider");
    this.options = Objects.requireNonNull(settings, "options");
    return this;
  }

  /** How an input becomes content. Unless told otherwise, the model reads its string. */
  public HarnessConfig<I, F> inputRenderer(InputRenderer<I> inputRenderer) {
    this.renderer = Objects.requireNonNull(inputRenderer, "inputRenderer");
    return this;
  }

  /**
   * How long a turn may go on. Unless told otherwise, the model must answer after 20 calls and the
   * turn fails after 25.
   */
  public HarnessConfig<I, F> turnPolicy(TurnPolicy policy) {
    this.turnPolicy = Objects.requireNonNull(policy, "turnPolicy");
    return this;
  }

  /** Tools that run once, and who says whether each call may be made. */
  public HarnessConfig<I, F> tools(ToolSource source, Approver approver) {
    return tools(source, approver, Customizer.withDefaults());
  }

  /** Tools with a policy of their own, as {@link ToolsConfig#taskPolicy} explains. */
  public HarnessConfig<I, F> tools(ToolSource source, Approver approver, TaskPolicy policy) {
    Objects.requireNonNull(policy, "policy");
    return tools(source, approver, settings -> settings.taskPolicy(policy));
  }

  /**
   * Tools with settings of their own, such as when they are offered, and enrichers that only they
   * need.
   */
  public HarnessConfig<I, F> tools(
      ToolSource source, Approver approver, Customizer<ToolsConfig<F>> customizer) {
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(approver, "approver");
    Objects.requireNonNull(customizer, "customizer");
    var settings = new ToolsConfig<F>();
    customizer.customize(settings);
    tools.add(
        new Bindings.Offer<>(
            source,
            new Binding<>(
                approver, List.copyOf(settings.enrichers), settings.taskPolicy, settings.offered)));
    return this;
  }

  /**
   * Makes a subagent a tool of this agent. The model writes what the subagent is asked, and reads
   * its answer as the tool's result. Any other outcome is a failed call. The tool has the name and
   * description the subagent was made with.
   *
   * <p>Each call is put to a new agent, whose id is the call's idempotency key, and a call that is
   * tried again asks once. The call is put aside while it waits, so nothing is held, and both
   * agents can be restarted in the meantime. The outcome is saved until it is delivered, which
   * takes a server that has this harness too. The call is given up on when it has waited as long as
   * an approval may.
   *
   * @param subagent made by the same factory as this harness
   * @param approver says whether each call may be made
   */
  public HarnessConfig<I, F> tools(SubagentHarness<?, ?> subagent, Approver approver) {
    Objects.requireNonNull(subagent, "subagent");
    Objects.requireNonNull(approver, "approver");
    var source = new SubagentCalls.Subagent(subagent);
    subagents.add(source);
    tools.add(
        new Bindings.Offer<>(
            source, new Binding<>(approver, List.of(), Optional.empty(), Optional.empty())));
    return this;
  }

  /**
   * Adds evidence to each approval request before the approver is asked, from what is known or from
   * anywhere else. Each one given runs, in order, before those of {@link ToolsConfig#enricher}. If
   * it throws, the request is tried three times and then the call is not approved.
   *
   * <p>The evidence is then saved and closed. The approver cannot add to it, and if the approver
   * fails it is asked again with the same evidence.
   */
  public HarnessConfig<I, F> enricher(KnowledgeEnricher<F> enricher) {
    enrichers.add(Objects.requireNonNull(enricher, "enricher"));
    return this;
  }

  /** An enricher that uses no facts, in its place among the others. */
  public HarnessConfig<I, F> enricher(ApprovalEnricher enricher) {
    Objects.requireNonNull(enricher, "enricher");
    return enricher((request, _) -> enricher.enrich(request));
  }

  /**
   * Called when a turn is over. It may be called twice for one turn, and is called again if it
   * throws.
   */
  public HarnessConfig<I, F> whenTurnEnds(BiConsumer<AgentId, Turn> callback) {
    this.whenTurnEnds = Objects.requireNonNull(callback, "callback");
    return this;
  }

  /**
   * How long the answer to a question is kept, counted from when it is asked. It has to cover the
   * backlog, the turn, its approvals and the time until somebody reads it. Unless told otherwise,
   * 14 days. Only agents that are asked keep answers.
   *
   * @throws IllegalArgumentException if the time is zero or negative
   */
  public HarnessConfig<I, F> keepAnswersFor(Duration kept) {
    Objects.requireNonNull(kept, "kept");
    if (kept.isZero() || kept.isNegative()) {
      throw new IllegalArgumentException("answers have to be kept for some time, not " + kept);
    }
    this.answersKept = kept;
    return this;
  }

  /**
   * Something that hears what these agents do. Every one given hears.
   *
   * <p>What is saved, such as a turn starting or a call finishing, is told after it commits, with
   * its number in the agent's history. Those may arrive out of order, and the numbers put them in
   * order. A saved event is told at most once, and nothing saved is told again to a listener that
   * was not there. Signals such as the pieces of what the model writes are heard as they happen and
   * are not saved, and one can be told again when a model call or an approval is tried again. A
   * live signal can arrive before the event that says its turn started. Where several servers run
   * these agents, a saved event is told by one of them, whichever it is, and a live signal by the
   * server at work. So give every server the same listeners. Where a reader has to see what every
   * server does, use a listener that writes to a store all the servers share, such as Odyssey's
   * journal.
   *
   * <p>What a subagent does is told to the listeners of the subagent, not to those of the agent
   * that asked it. The subagent's id is the {@code idempotencyKey} of that agent's call, which
   * {@link Narration.ActionsRequested} carries, so a page can follow it.
   *
   * <p>A harness tells its listeners on a thread of its own, one event after another, so a slow
   * listener delays those behind it and never an agent. {@link NarrationListener#async()} gives a
   * listener a thread for each event instead, in no order. Whatever a listener throws is logged. A
   * harness keeps {@value Audience#CAPACITY} events waiting to be told, and each async listener may
   * have that many calls at work. What does not fit is dropped, and the harness warns of that once.
   * Closing the factory interrupts the listeners that are at work, and what is still waiting may be
   * dropped.
   */
  public HarnessConfig<I, F> listener(NarrationListener listener) {
    listeners.add(Objects.requireNonNull(listener, "listener"));
    return this;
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
  public HarnessConfig<I, F> factsFromInput(BiConsumer<I, InputContext<F>> facts) {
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
  public HarnessConfig<I, F> knowledgeRenderer(KnowledgeRenderer<F> renderer) {
    this.knowledgeRenderer = Objects.requireNonNull(renderer, "renderer");
    return this;
  }
}
