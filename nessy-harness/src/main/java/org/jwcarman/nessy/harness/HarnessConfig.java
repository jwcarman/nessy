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
import org.jwcarman.nessy.api.Narration;
import org.jwcarman.nessy.api.NarrationListener;
import org.jwcarman.nessy.api.TurnPolicy;
import org.jwcarman.nessy.api.tool.ApprovalEnricher;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.pawl.TaskPolicy;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.tool.Tool;
import org.jwcarman.varve.tool.ToolSource;

/**
 * The settings that suit every kind of agent, whatever it is told and whatever it knows. What is
 * typed to an agent's inputs or facts is set on the {@link HarnessBuilder}'s steps.
 */
public final class HarnessConfig {

  private static final int DEFAULT_CAP = 100_000;

  /** Tools as they were added, before the agent's family of facts is known. */
  record Tools(ToolSource source, Approver approver, Optional<TaskPolicy> policy) {}

  InferenceProvider provider;
  InferenceOptions options;
  TurnPolicy turnPolicy = TurnPolicy.calls(20, 25);
  final List<Tools> tools = new ArrayList<>();
  final List<ToolMethods> methods = new ArrayList<>();
  final List<ApprovalEnricher> enrichers = new ArrayList<>();
  final List<NarrationListener> listeners = new ArrayList<>();
  HistoryContributor history;
  SummariesContributor summaries;

  HarnessConfig() {}

  HarnessConfig copy() {
    var copy = new HarnessConfig();
    copy.provider = provider;
    copy.options = options;
    copy.turnPolicy = turnPolicy;
    copy.tools.addAll(tools);
    copy.methods.addAll(methods);
    copy.enrichers.addAll(enrichers);
    copy.listeners.addAll(listeners);
    copy.history = history;
    copy.summaries = summaries;
    return copy;
  }

  /** The model, and the options it is called with. */
  public HarnessConfig inference(InferenceProvider model, InferenceOptions settings) {
    this.provider = Objects.requireNonNull(model, "provider");
    this.options = Objects.requireNonNull(settings, "options");
    return this;
  }

  /**
   * Gives the agents one tool, and says who approves each call to it. As {@link
   * HarnessBuilder.Settings#tool(Tool, Approver)} explains.
   */
  public HarnessConfig tool(Tool tool, Approver approver) {
    return add(Objects.requireNonNull(tool, "tool"), approver, Optional.empty());
  }

  /** As {@link #tool(Tool, Approver)}, with a policy as {@link ToolsConfig#taskPolicy} explains. */
  public HarnessConfig tool(Tool tool, Approver approver, TaskPolicy policy) {
    return add(Objects.requireNonNull(tool, "tool"), approver, policyOf(policy));
  }

  /**
   * Gives the agents every tool of a source, such as the tools of an MCP server, with one approver
   * for them all.
   */
  public HarnessConfig toolSource(ToolSource source, Approver approver) {
    return add(Objects.requireNonNull(source, "source"), approver, Optional.empty());
  }

  /**
   * As {@link #toolSource(ToolSource, Approver)}, with a policy as {@link ToolsConfig#taskPolicy}
   * explains.
   */
  public HarnessConfig toolSource(ToolSource source, Approver approver, TaskPolicy policy) {
    return add(Objects.requireNonNull(source, "source"), approver, policyOf(policy));
  }

  /**
   * Gives the agents the {@code @ToolMethod} methods of an object, with one approver for them all.
   * As {@link HarnessBuilder.Settings#toolMethods(Object, Approver)} explains. A method that takes
   * a {@link ToolContext} of one family of facts is refused by the {@code build()} of an agent
   * without those facts.
   *
   * @throws IllegalArgumentException if the object has no such method, or one cannot be a tool
   */
  public HarnessConfig toolMethods(Object annotated, Approver approver) {
    return addMethods(annotated, approver, Optional.empty());
  }

  /**
   * As {@link #toolMethods(Object, Approver)}, with a policy as {@link ToolsConfig#taskPolicy}
   * explains.
   */
  public HarnessConfig toolMethods(Object annotated, Approver approver, TaskPolicy policy) {
    return addMethods(annotated, approver, policyOf(policy));
  }

  private static Optional<TaskPolicy> policyOf(TaskPolicy policy) {
    return Optional.of(Objects.requireNonNull(policy, "policy"));
  }

  private HarnessConfig addMethods(
      Object annotated, Approver approver, Optional<TaskPolicy> policy) {
    var made = ToolMethods.of(annotated);
    add(made, approver, policy);
    methods.add(made);
    return this;
  }

  private HarnessConfig add(ToolSource source, Approver approver, Optional<TaskPolicy> policy) {
    Objects.requireNonNull(approver, "approver");
    tools.add(new Tools(source, approver, policy));
    return this;
  }

  /**
   * Adds evidence to each approval request before the approver is asked. Each one given runs, in
   * order. If it throws, the request is tried three times and then the call is not approved.
   *
   * <p>The evidence is then saved and closed. The approver cannot add to it, and if the approver
   * fails it is asked again with the same evidence.
   */
  public HarnessConfig enricher(ApprovalEnricher enricher) {
    enrichers.add(Objects.requireNonNull(enricher, "enricher"));
    return this;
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
  public HarnessConfig history(HistoryContributor history) {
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
  public HarnessConfig history(HistoryContributor history, SummariesContributor summaries) {
    return choose(
        Objects.requireNonNull(history, "history"), Objects.requireNonNull(summaries, "summaries"));
  }

  private HarnessConfig choose(HistoryContributor chosen, SummariesContributor told) {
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

  /**
   * How long a turn may go on. Unless told otherwise, the model must answer after 20 calls and the
   * turn fails after 25.
   */
  public HarnessConfig turnPolicy(TurnPolicy policy) {
    this.turnPolicy = Objects.requireNonNull(policy, "turnPolicy");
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
  public HarnessConfig listener(NarrationListener listener) {
    listeners.add(Objects.requireNonNull(listener, "listener"));
    return this;
  }
}
