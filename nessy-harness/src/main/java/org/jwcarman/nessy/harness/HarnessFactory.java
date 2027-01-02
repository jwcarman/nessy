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

import io.micrometer.observation.ObservationRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.jwcarman.codec.Codec;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.AgentWork;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.harness.observation.NessyMetrics;
import org.jwcarman.nessy.harness.observation.NessyTracing;
import org.jwcarman.pawl.Pawl;
import org.jwcarman.pawl.Saved.Event;
import org.jwcarman.pawl.Saved.Snapshot;
import org.jwcarman.pawl.Saved.Task;
import org.jwcarman.pawl.StateMachine;
import org.jwcarman.pawl.postgres.PostgresBackend;
import org.jwcarman.varve.Schema;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.Turn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Makes harnesses that keep their agents in Postgres. The tables are made by the changelogs that
 * this module and Pawl name in {@code META-INF/migratory.properties}.
 *
 * <p>No work is taken up until {@link #start()} is called: no model call, no tool, no approval, no
 * delivery of an outcome, and no listener is told of an agent's work. Telling and asking do not
 * wait for the start, and what they save waits. So a bean or a method that runs before the start
 * must not ask and then wait for the handler to be called. A server that never starts its factory
 * only saves, and leaves the work to those that do.
 *
 * <p>Closing it stops the work on every harness it made. What is saved stays, and is taken up again
 * by a started factory that makes a harness of the same type.
 */
public final class HarnessFactory implements AutoCloseable {

  private final Map<AgentType, RunningTellHarness<?>> harnesses = new ConcurrentHashMap<>();
  private final List<RunningSubagentHarness<?, ?>> subagents = new ArrayList<>();

  /** How each kind of agent saves, by the name of each of its state machines. */
  private final Map<String, Codecs> machines = new ConcurrentHashMap<>();

  private final Replies replies = new HarnessReplies(harnesses);
  private final AgentWork work = new StoredAgentWork(harnesses);
  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;
  private Pawl pawl;
  private ObservationRegistry observations = ObservationRegistry.NOOP;
  private final Timing timing;
  private final List<Customizer<HarnessConfig>> features = new ArrayList<>();
  private boolean begun;
  private boolean started;
  private boolean closed;

  private HarnessFactory(
      DataSource dataSource, PlatformTransactionManager transactionManager, Timing timing) {
    this.jdbc = new JdbcTemplate(Objects.requireNonNull(dataSource, "dataSource"));
    this.transactions =
        new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactions"));
    // Whatever the database does unless told otherwise. A caller's own transaction keeps its
    // level, and the backlog turns away one that will not do.
    this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.pawl =
        Pawl.on(new PostgresBackend(dataSource, transactionManager), StoredJson.CODECS)
            .pollEvery(timing.pollEvery())
            .encryption(theirs ->
                switch (theirs) {
                  case Event(var machine, var instance, var version) ->
                      sealing(
                          machine,
                          type ->
                              new Saved.Event(type, UUID.fromString(instance), machine, version));
                  case Snapshot(var machine, var instance, var version) ->
                      sealing(
                          machine,
                          type ->
                              new Saved.Snapshot(
                                  type, UUID.fromString(instance), machine, version));
                  case Task(var machine, var instance, var task) ->
                      sealing(
                          machine,
                          type ->
                              new Saved.Task(
                                  type, UUID.fromString(instance), machine, UUID.fromString(task)));
                });
    this.timing = timing;
  }

  /** What encrypts one of the things Pawl saves for one of the state machines here. */
  private Codec<byte[]> sealing(String machine, Function<String, Saved> saved) {
    var codecs = machines.get(machine);
    if (codecs == null) {
      throw new IllegalStateException("this factory has no state machine " + machine);
    }
    return codecs.encryption(saved.apply(codecs.type().value()));
  }

  /**
   * @param transactions the application's own manager for {@code dataSource}, so that telling an
   *     agent can join the caller's transaction. It must bind its connection to that {@code
   *     DataSource}, as {@code DataSourceTransactionManager} and {@code JpaTransactionManager} do.
   */
  public static HarnessFactory of(DataSource dataSource, PlatformTransactionManager transactions) {
    return of(dataSource, transactions, Timing.USUAL);
  }

  static HarnessFactory of(
      DataSource dataSource, PlatformTransactionManager transactions, Timing timing) {
    return new HarnessFactory(dataSource, transactions, timing);
  }

  /**
   * Gives every agent of this factory what a feature sets up, subagents too: everything one
   * optional module needs, in one object. {@link HarnessBuilder.Settings#feature} gives it to one
   * agent.
   *
   * <p>Features are applied when a harness is built, those of the factory first, in the order they
   * were given, then the agent's own, and then the agent's settings. Where there is one value, such
   * as the history, the agent's setting wins. Tools and listeners add up.
   *
   * @return this factory
   * @throws IllegalStateException if {@link #harness} has been called, so that no agent is without
   *     a feature by accident
   */
  public synchronized HarnessFactory feature(Customizer<HarnessConfig> feature) {
    Objects.requireNonNull(feature, "feature");
    if (begun) {
      throw new IllegalStateException("a feature is given before the first harness(..)");
    }
    features.add(feature);
    return this;
  }

  /**
   * Where to report what Pawl does for the agents, their commands and tasks, every call of a tool,
   * and every turn that is over, for metrics and traces. Nowhere, unless told otherwise. A call of
   * a subagent is reported by that agent's commands and tasks, not as a tool call.
   *
   * <p>Register {@link NessyMetrics} and {@link NessyTracing} with the registry for the turns.
   * Without them a turn's timer and span still have its tags, but they have the times of the report
   * and not of the turn, and not the names and types of OpenTelemetry's conventions.
   *
   * <p>Model calls are not among them: give the registry to the Varve provider you build too, with
   * {@code config.observations(registry)}.
   *
   * @return this factory
   * @throws IllegalStateException if {@link #harness} has been called, so that no agent goes
   *     unreported by accident
   */
  public synchronized HarnessFactory observations(ObservationRegistry registry) {
    Objects.requireNonNull(registry, "registry");
    if (begun) {
      throw new IllegalStateException("observations(..) is set before the first harness(..)");
    }
    observations = registry;
    pawl = pawl.observations(registry);
    return this;
  }

  /**
   * Begins the work of every harness this factory has made, and of any it makes later. Call it
   * once, when the agents are made. Calling it again does nothing.
   *
   * @throws IllegalStateException if the factory is closed
   */
  public synchronized void start() {
    if (closed) {
      throw new IllegalStateException("the factory is closed");
    }
    if (started) {
      return;
    }
    // Before Pawl, so that a listener is there for the first event.
    harnesses.values().forEach(RunningTellHarness::start);
    pawl.start();
    started = true;
  }

  /**
   * Begins to make the harness for one kind of agent, as {@link HarnessBuilder} describes. Nothing
   * is made until its {@code build()}.
   *
   * @param name the agent type, under which everything about these agents is saved
   * @throws IllegalArgumentException if the name is blank or longer than 64 characters
   */
  public synchronized HarnessBuilder.Input harness(String name) {
    var type = new AgentType(name);
    begun = true;
    return BuilderSteps.start(this, type);
  }

  /** The kind of a harness, which says what its agents owe and to whom. */
  private enum Kind {
    TOLD,
    ASKED,
    SUBAGENT
  }

  /**
   * What {@link HarnessBuilder.Finish#build} does for agents that are told.
   *
   * @param factType the family of their facts, or null if they have no knowledge
   */
  synchronized <I, F> TellHarness<I> tellHarness(
      AgentType type, Class<I> inputType, Class<F> factType, BuilderSteps.Chosen<I, F> chosen) {
    var family = factType == null ? null : RecordFamily.facts(factType);
    requireFree(type);
    var config = chosen.featured(type, features);
    check(type, family, config, Optional.empty());
    return start(
        type,
        inputType,
        family,
        config,
        Kind.TOLD,
        delivering -> delivering.apply(OutcomeDelivery.nowhere(type)));
  }

  /** What {@link HarnessBuilder.Finish#build} does for agents that an application asks. */
  synchronized <I, O, F, R> AskHarness<I, O, R> askHarness(
      AgentType type,
      Class<I> inputType,
      Class<F> factType,
      BuilderSteps.Chosen<I, F> chosen,
      Class<O> outputType,
      RecordFamily<R> recipients,
      OutcomeHandler<R, O> handler) {
    var family = factType == null ? null : RecordFamily.facts(factType);
    requireFree(type);
    var config = chosen.featured(type, features);
    var reading = AnswerReading.of(outputType);
    check(type, family, config, reading.schema());
    var agents =
        start(
            type,
            inputType,
            family,
            config,
            Kind.ASKED,
            delivering -> {
              var deliveries =
                  deliveries(
                      type,
                      delivering.apply(
                          OutcomeDelivery.toApplication(
                              type, recipients, reading, handler, transactions)));
              return delivering.apply(
                  OutcomeDelivery.toDeliveries(
                      type,
                      owed ->
                          deliveries.tell(
                              owed.agentId().value().toString(),
                              new Deliveries.Command.HandedOver(owed.turn()))));
            });
    return new RunningAskHarness<>(agents, recipients);
  }

  /** What {@link HarnessBuilder.Finish#build} does for subagents. */
  synchronized <I, O, F> Subagent subagent(
      AgentType type,
      Class<I> inputType,
      Class<F> factType,
      BuilderSteps.Chosen<I, F> chosen,
      Class<O> outputType,
      String name,
      String description) {
    var family = factType == null ? null : RecordFamily.facts(factType);
    requireFree(type);
    var config = chosen.featured(type, features);
    var reading = AnswerReading.of(outputType);
    var inputShape = JsonShape.of(inputType);
    var asTool = new ToolDescriptor(name, description, inputShape.schema());
    // A parent's model is told the shape of the answer too. Text has none.
    var descriptor = reading.schema().map(asTool::withOutput).orElse(asTool);
    check(type, family, config, reading.schema());
    var agents =
        start(
            type,
            inputType,
            family,
            config,
            Kind.SUBAGENT,
            delivering -> delivering.apply(OutcomeDelivery.toCall(type, reading, harnesses::get)));
    var harness = new RunningSubagentHarness<I, O>(descriptor, inputShape, agents);
    subagents.add(harness);
    return new Subagent(harness);
  }

  /**
   * Refuses a harness under which what is already owed would never be delivered: only a harness
   * that asks delivers to an application, and only a subagent to a call.
   */
  private static void requireNothingStranded(AgentType type, Kind kind, Owed owed) {
    if (kind != Kind.ASKED) {
      var waiting = owed.owedToApplication();
      if (waiting > 0) {
        throw new IllegalStateException(
            type.value()
                + ": its agents were asked and "
                + stillOwed(waiting)
                + ": build it with deliver(..)");
      }
    }
    if (kind != Kind.SUBAGENT) {
      var waiting = owed.owedToCalls();
      if (waiting > 0) {
        throw new IllegalStateException(
            type.value()
                + ": its agents were asked by other agents and "
                + stillOwed(waiting)
                + ": make it a subagent");
      }
    }
  }

  private static String stillOwed(int outcomes) {
    return outcomes + (outcomes == 1 ? " outcome is" : " outcomes are") + " still to be delivered";
  }

  private void requireFree(AgentType type) {
    if (closed) {
      throw new IllegalStateException("the factory is closed");
    }
    AfterTurns.requireOwnName(type);
    Deliveries.requireOwnName(type);
    if (harnesses.containsKey(type)) {
      throw new IllegalArgumentException("there is already a harness for " + type.value());
    }
  }

  /**
   * @param family its facts, or null if it has no knowledge
   * @param answerSchema the shape its answers must have, if they are not plain text
   */
  private <I, F> void check(
      AgentType type,
      RecordFamily<F> family,
      BuilderSteps.Chosen<I, F> config,
      Optional<Schema> answerSchema) {
    if (config.instructions == null || config.instructions.isBlank()) {
      throw new IllegalArgumentException(type.value() + " needs instructions");
    }
    if (config.shared.provider == null) {
      throw new IllegalArgumentException(type.value() + " needs a model: call inference(..)");
    }
    Strata.requireNames(type, config.shared);
    if (family == null && (config.factsFromInput != null || config.knowledgeRenderer != null)) {
      throw new IllegalArgumentException(type.value() + " uses facts but names no type of facts");
    }
    var facts = family == null ? null : family.type();
    config.allMethods().forEach(methods -> methods.requireFacts(type, facts));
    for (var subagent : config.subagents) {
      // Only then are the question and the call it is for saved together.
      if (subagents.stream().noneMatch(made -> made == subagent.running())) {
        throw new IllegalArgumentException(
            type.value()
                + ": the subagent "
                + subagent.running().descriptor().name()
                + " was not made by this factory");
      }
    }
    answerSchema.ifPresent(
        shape -> config.shared.options = config.shared.options.withAnswerSchema(shape));
    config.shared.provider.validate(config.shared.options);
  }

  private <I, F> RunningTellHarness<I> start(
      AgentType type,
      Class<I> inputType,
      RecordFamily<F> family,
      BuilderSteps.Chosen<I, F> config,
      Kind kind,
      Function<Function<OutcomeDelivery.Destination, OutcomeDelivery>, OutcomeDelivery> outcomes) {
    var bindings = bindings(type, config.offers()).observedBy(observations);
    var codecs = new Codecs(type, config.shared.encryption);
    var owed = new Owed(jdbc, codecs);
    requireNothingStranded(type, kind, owed);
    var backlog = new Backlog(jdbc, codecs);
    Map<String, RunningSubagentHarness<?, ?>> agentsAsTools =
        config.subagents.stream()
            .map(Subagent::running)
            .collect(Collectors.toMap(one -> one.descriptor().name(), Function.identity()));
    var contents = new Contents(jdbc, codecs, transactions);
    // Before any of its state machines is made, as each saves through this.
    Stream.of(type.value(), Deliveries.nameFor(type), AfterTurns.nameFor(type))
        .forEach(machine -> machines.put(machine, codecs));
    var harness =
        new RunningTellHarness<>(
            type,
            inputType,
            config,
            bindings,
            timing,
            pawl,
            new Tables(
                backlog,
                contents,
                new ApprovalTasks(jdbc, codecs, transactions),
                owed,
                new TurnRows(jdbc, type, transactions)),
            AgentKnowledge.of(config, family, bindings, jdbc, codecs),
            transactions,
            states -> new SubagentCalls(jdbc, type, transactions, backlog, agentsAsTools, states),
            events -> outcomes.apply(to -> new OutcomeDelivery(type, owed, contents, events, to)),
            started,
            observations);
    harnesses.put(type, harness);
    // What a subagent does is heard by those who listen to the agents that call it.
    var parent = new Audience.Parent(harness.audience(), harness::callerOf);
    config.subagents.forEach(subagent -> subagent.running().agents().audience().under(parent));
    if (started) {
      harness.start();
    }
    return harness;
  }

  /**
   * @throws IllegalArgumentException if two tools have one name, naming the agent and the tool
   */
  private static <F> Bindings<F> bindings(AgentType type, List<Bindings.Offer<F>> offers) {
    try {
      return Bindings.of(offers);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(type.value() + ": " + e.getMessage(), e);
    }
  }

  /** The state machine that calls the application's handler, with room of its own. */
  private StateMachine<Deliveries.State, Deliveries.Command, Deliveries.Event> deliveries(
      AgentType type, OutcomeDelivery delivery) {
    return pawl.stateMachine(Deliveries.nameFor(type))
        .states(Deliveries.State.class, Deliveries::initial)
        .events(Deliveries.Event.class, Deliveries::apply)
        .tasks(Deliveries.Task.class, new DeliveryWork(type, delivery, timing))
        .decider(new Deliveries())
        .tasksAtOnce(Deliveries.AT_ONCE)
        .build();
  }

  /**
   * What one agent knows now.
   *
   * @throws IllegalArgumentException if this factory has no harness of the type, or its knowledge
   *     is not of these facts
   * @throws RuntimeException if a stored fact cannot be read
   */
  public <F> Knowledge<F> knowledge(AgentType type, AgentId agentId, Class<F> factType) {
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(agentId, "agentId");
    Objects.requireNonNull(factType, "factType");
    return require(harnesses, type).knowledge(agentId, factType);
  }

  /**
   * Every turn of an agent by its id, oldest first, in a map that cannot be changed. The id is the
   * one that events and approval requests name the turn by. The one under way is the last, and has
   * no result yet; a call of it that is not done says so, and is not marked as failed. An agent
   * that nobody told has none. Reading takes no lock, so it may be a step behind an agent that is
   * moving.
   *
   * @throws IllegalArgumentException if this factory has no harness of the type
   */
  public SequencedMap<TurnId, Turn> turns(AgentType type, AgentId agentId) {
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(agentId, "agentId");
    return require(harnesses, type).turns(agentId);
  }

  /**
   * What the agents of this factory are doing, and what waits for a person. It knows the types that
   * this factory has a harness for, and no others: asking about another type is refused with an
   * {@link IllegalArgumentException}. The status of an agent has the waiting approvals of its
   * subagents too, however deep, each to be answered with its own type, id and key.
   */
  public AgentWork work() {
    return work;
  }

  /**
   * @throws IllegalArgumentException if there is no harness of the type
   */
  static RunningTellHarness<?> require(
      Map<AgentType, RunningTellHarness<?>> harnesses, AgentType type) {
    var harness = harnesses.get(type);
    if (harness == null) {
      throw new IllegalArgumentException("there is no harness for " + type.value());
    }
    return harness;
  }

  /** Where the answers that come later are given. */
  public Replies replies() {
    return replies;
  }

  /**
   * Starts no more work on any harness, and waits for the attempts that are running to end or to be
   * out of time, which may take 10 minutes, or as long as a tool's own attempt timeout. A summary
   * that is due for a turn that ends during the wait is made after the next start.
   */
  @Override
  public synchronized void close() {
    closed = true;
    pawl.close();
    // After Pawl, so that nothing is handed to a closed audience. What still waits to be told may
    // be dropped.
    harnesses.values().forEach(harness -> harness.audience().close());
  }
}
