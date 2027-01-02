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
import java.util.function.BiFunction;
import org.jwcarman.codec.BoundCodecFactory;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.TurnPolicy;
import org.jwcarman.nessy.api.tool.ApprovalEnricher;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.pawl.TaskPolicy;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.tool.Tool;
import org.jwcarman.varve.tool.ToolSource;

/**
 * The settings that suit every kind of agent, whatever it is told and whatever it knows. What is
 * typed to an agent's inputs or facts is set on the {@link HarnessBuilder}'s steps.
 *
 * <p>A feature is a {@link Customizer} of this, which gives a harness everything one module needs
 * there. Give it to {@link HarnessFactory#feature} for every agent, or to {@link
 * HarnessBuilder.Settings#feature} for one.
 */
public final class HarnessConfig {

  private static final int DEFAULT_CAP = 100_000;

  /** Tools as they were added, before the agent's family of facts is known. */
  record Tools(ToolSource source, Approver approver, Optional<TaskPolicy> policy) {}

  InferenceProvider provider;
  InferenceOptions options;

  /** Null if nobody has chosen one. */
  TurnPolicy turnPolicy;

  final List<Tools> tools = new ArrayList<>();
  final List<ToolMethods> methods = new ArrayList<>();
  final List<ApprovalEnricher> enrichers = new ArrayList<>();
  final List<TurnListener> listeners = new ArrayList<>();
  final List<Strata.Source> state = new ArrayList<>();
  final List<Strata.Source> memory = new ArrayList<>();
  final List<Strata.Source> ambient = new ArrayList<>();
  final List<String> instructions = new ArrayList<>();
  HistoryContributor history;
  SummariesContributor summaries;

  /** What encrypts what is saved, or null if it is saved as it is written. */
  BoundCodecFactory<? super Saved, byte[]> encryption;

  /** Null where no feature is to see this. */
  private final AgentType type;

  /** The settings of an agent's own, which no feature sees. */
  HarnessConfig() {
    this.type = null;
  }

  /**
   * @param type the agents a feature is to set up
   */
  HarnessConfig(AgentType type) {
    this.type = Objects.requireNonNull(type, "type");
  }

  /**
   * The type of the agents this is given to set up, which a feature reads to keep what it saves for
   * one type apart from what it saves for another.
   */
  public AgentType agentType() {
    return type;
  }

  /**
   * What one agent's features set, one after another. Each is given an object of its own, so that
   * two that set the same thing are told apart from one that sets it over.
   *
   * @throws IllegalArgumentException if two of them set the same single value
   */
  void apply(List<Customizer<HarnessConfig>> features) {
    for (var feature : features) {
      var set = new HarnessConfig(type);
      feature.customize(set);
      add(set);
    }
  }

  private void add(HarnessConfig feature) {
    requireOnce(provider, feature.provider, "model");
    requireOnce(turnPolicy, feature.turnPolicy, "turn policy");
    requireOnce(history, feature.history, "history");
    requireOnce(encryption, feature.encryption, "encryption");
    take(feature);
    tools.addAll(feature.tools);
    methods.addAll(feature.methods);
    enrichers.addAll(feature.enrichers);
    listeners.addAll(feature.listeners);
    addShown(feature);
  }

  /** What is added to what the model is shown adds up, as tools do. */
  void addShown(HarnessConfig other) {
    state.addAll(other.state);
    memory.addAll(other.memory);
    ambient.addAll(other.ambient);
    instructions.addAll(other.instructions);
  }

  private void requireOnce(Object already, Object now, String what) {
    if (already != null && now != null) {
      throw new IllegalArgumentException(type.value() + ": two features set the " + what);
    }
  }

  /** Takes each single value that the other has set, in place of this one's. */
  void take(HarnessConfig other) {
    if (other.provider != null) {
      provider = other.provider;
      options = other.options;
    }
    if (other.turnPolicy != null) {
      turnPolicy = other.turnPolicy;
    }
    // Summaries go with the history they fit.
    if (other.history != null) {
      history = other.history;
      summaries = other.summaries;
    }
    if (other.encryption != null) {
      encryption = other.encryption;
    }
  }

  private HarnessConfig(HarnessConfig copied) {
    this.type = copied.type;
  }

  HarnessConfig copy() {
    var copy = new HarnessConfig(this);
    copy.provider = provider;
    copy.options = options;
    copy.turnPolicy = turnPolicy;
    copy.tools.addAll(tools);
    copy.methods.addAll(methods);
    copy.enrichers.addAll(enrichers);
    copy.listeners.addAll(listeners);
    copy.addShown(this);
    copy.history = history;
    copy.summaries = summaries;
    copy.encryption = encryption;
    return copy;
  }

  /** The model, and the options it is called with. Given twice, the last one holds. */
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
   * Adds to the state the model is shown: how things stand, whatever the input is. The source is
   * asked for the first model call of a turn, and the later calls of the turn are shown the same,
   * even if the source would say something else by then.
   *
   * <p>The source is given the agent and the turn under way as far as it has got. What it returns
   * is one section of the state, whose kind is the name; null or blank adds nothing. Sections are
   * in the order the sources were given: those of features, then those given on the harness's
   * builder, and what is known of the agent's facts comes before them all.
   *
   * <p>A source is asked on the thread of the model call, outside any transaction. If it throws,
   * the attempt fails and is made again as a failed attempt is. The log names the source and the
   * class of what was thrown, and nothing it said.
   *
   * @param name lowercase words joined by hyphens, such as {@code account}. A stratum has each name
   *     once, {@code knowledge} is the harness's own in state and ambient, and {@code
   *     refused-turns} is its own in state: {@code build()} refuses anything else.
   * @param source must be safe to call from several threads
   * @throws IllegalArgumentException if the name cannot be a section's kind
   */
  public HarnessConfig state(String name, BiFunction<AgentId, Turn, String> source) {
    state.add(new Strata.Source(name, source));
    return this;
  }

  /**
   * Adds to the memory the model is shown: what is recalled because it bears on the input, which
   * the source reads from {@link Turn#input()}. Otherwise as {@link #state}.
   *
   * @throws IllegalArgumentException if the name cannot be a section's kind
   */
  public HarnessConfig memory(String name, BiFunction<AgentId, Turn, String> source) {
    memory.add(new Strata.Source(name, source));
    return this;
  }

  /**
   * Adds to the ambient the model is shown: what merely happens to be so, such as the time. The
   * source is asked before each model call. What it said earlier in the turn stays where it was
   * said, so that the request only grows at its end, and a text is not sent again while it is the
   * same. The model may still see what it was told before, so say that something is no longer so
   * instead of only returning nothing. Otherwise as {@link #state}.
   *
   * @throws IllegalArgumentException if the name cannot be a section's kind
   */
  public HarnessConfig ambient(String name, BiFunction<AgentId, Turn, String> source) {
    ambient.add(new Strata.Source(name, source));
    return this;
  }

  /**
   * Adds to the instructions of the agents, after their own and a blank line, such as how to use
   * the tools a feature gives. Features' instructions are in the order the features are applied.
   * They are fixed when the harness is built.
   *
   * @throws IllegalArgumentException if the text is blank
   */
  public HarnessConfig instructions(String text) {
    Objects.requireNonNull(text, "text");
    if (text.isBlank()) {
      throw new IllegalArgumentException("instructions that are added must not be blank");
    }
    instructions.add(text);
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

  TurnPolicy chosenTurnPolicy() {
    return turnPolicy == null ? TurnPolicy.calls(20, 25) : turnPolicy;
  }

  /**
   * How long a turn may go on. Unless told otherwise, the model must answer after 20 calls and the
   * turn fails after 25. Given twice, the last one holds.
   */
  public HarnessConfig turnPolicy(TurnPolicy policy) {
    this.turnPolicy = Objects.requireNonNull(policy, "turnPolicy");
    return this;
  }

  /**
   * Something that hears what agents do, as it happens. Every one given hears, and an agent's own
   * listeners are added to those given here. Listeners watch, and nothing depends on them: an event
   * may be lost, or told twice. The reply goes to the recipient, and asking for an approval is the
   * approver's work.
   *
   * <p>The code that does a thing tells it: the task that calls the model, asks the approver or
   * runs the tool. No task is saved to tell a listener, so a page may hear of a call just before it
   * is saved. {@link TurnEvent.TurnStarted} and {@link TurnEvent.TurnEnded} are told once the
   * turn's start and end are saved, so whoever hears that a turn ended can read it. One turn's end
   * may be heard after the next one's start, and {@link TurnEvent#turnId()} tells them apart. Words
   * are told as the model writes them and are not saved, and a call made again starts with a new
   * {@link TurnEvent.ModelCalled}. Events are told by the server where they happen, whichever that
   * is, so give every server the same listeners. Where a reader has to see what every server does,
   * use a listener that writes to a store all the servers share, such as an Odyssey stream.
   *
   * <p>What a subagent does is also heard by the listeners of the agent that called it, wrapped in
   * a {@link TurnEvent.SubagentEvent}. The listeners that are on that agent alone hear it that way:
   * those given on its builder and those of a feature given there. Those of a feature of the
   * factory do not, because each agent has them and hears itself. A listener given to both the
   * agent and its subagent on their own hears the subagent from both: under its own id, and wrapped
   * under the agent's.
   *
   * <p>A harness tells its listeners on a thread of its own, one event after another, so a slow
   * listener delays those behind it and never an agent. {@link TurnListener#async()} gives a
   * listener a thread for each event instead, in no order. Whatever a listener throws is logged. A
   * harness keeps {@value Audience#CAPACITY} events waiting to be told, and each async listener may
   * have that many calls at work. What does not fit is dropped, and the harness warns of that once.
   * Closing the factory interrupts the listeners that are at work, and what is still waiting may be
   * dropped.
   */
  public HarnessConfig listener(TurnListener listener) {
    listeners.add(Objects.requireNonNull(listener, "listener"));
    return this;
  }

  /**
   * Encrypts everything saved about the agents, each value for the one place it belongs, so that it
   * cannot be read if somebody moves it to another. {@code EnvelopeCodec} from {@code codec-crypto}
   * does so like this:
   *
   * <pre>{@code
   * config.encryption(EnvelopeCodec.builder(keys).buildBoundFactory(Saved::toBytes))
   * }</pre>
   *
   * <p>Ids, agent types, tool names, call ids, the labels of inputs, counts and times stay
   * readable. So does a hash of the plain content of each piece of content, which encryption does
   * not hide: whoever guesses the content can see that the guess is right. The two tables of the
   * paths that turns took, {@code nessy_agent_turn} and {@code nessy_known_trajectory}, are never
   * encrypted. Nor is what a listener passes on covered, such as what it puts on a stream, or a
   * store that the application builds itself, such as a notebook.
   *
   * <p>A key service that is down fails an attempt as a database that is down does, and the attempt
   * is made again by the policy of its task, so retries and the caching of keys belong in your key
   * provider. Changing the encryption makes what was saved before unreadable, unless it can read
   * both. It is used while an agent is locked, so a key service that is asked every time slows
   * everything down. An input whose turn begins while the key service is down ends its turn as
   * failed.
   *
   * @param encryption gives what to encrypt with for one thing that is saved. It must be safe to
   *     share between threads, and the messages of its exceptions may be logged, so should hold no
   *     data.
   * @throws IllegalArgumentException if it is set already
   */
  public HarnessConfig encryption(BoundCodecFactory<? super Saved, byte[]> encryption) {
    Objects.requireNonNull(encryption, "encryption");
    if (this.encryption != null) {
      throw new IllegalArgumentException("the encryption is set twice");
    }
    this.encryption = encryption;
    return this;
  }
}
