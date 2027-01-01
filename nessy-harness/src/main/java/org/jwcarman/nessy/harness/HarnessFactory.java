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
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.pawl.Pawl;
import org.jwcarman.pawl.postgres.PostgresBackend;
import org.jwcarman.substrate.mailbox.MailboxFactory;
import org.jwcarman.varve.Schema;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Makes harnesses that keep their agents in Postgres. The tables are made by the changelogs that
 * this module and Pawl name in {@code META-INF/migratory.properties}, and for mailboxes in Postgres
 * also by Substrate's.
 *
 * <p>No work is taken up until {@link #start()} is called: no model call, no tool, no approval, no
 * answer from a subagent, and no listener is told of an agent's work. Only {@link
 * PendingAnswer#whenAnswered} listens before then, because its caller asked it to. Telling and
 * asking do not wait for the start, and what they save waits. So a bean or a method that runs
 * before the start must not ask and then wait for the answer. A server that never starts its
 * factory only saves, and leaves the work to those that do.
 *
 * <p>Closing it stops the work on every harness it made. What is saved stays, and is taken up again
 * by a started factory that makes a harness of the same type.
 */
public final class HarnessFactory implements AutoCloseable {

  private static final Duration ANSWERS_KEPT = Duration.ofDays(14);

  private final Map<AgentType, RunningTellHarness<?>> harnesses = new ConcurrentHashMap<>();
  private final List<RunningAskHarness<?, ?>> asked = new ArrayList<>();
  private final Replies replies = new HarnessReplies(harnesses);
  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;
  private final Pawl pawl;
  private final Timing timing;
  private final MailboxFactory mailboxes;
  private boolean started;
  private boolean closed;

  private HarnessFactory(
      DataSource dataSource,
      PlatformTransactionManager transactionManager,
      MailboxFactory mailboxes,
      Timing timing) {
    this.mailboxes = mailboxes;
    this.jdbc = new JdbcTemplate(Objects.requireNonNull(dataSource, "dataSource"));
    this.transactions =
        new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactions"));
    // Whatever the database does unless told otherwise. A caller's own transaction keeps its
    // level, and the backlog turns away one that will not do.
    this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.pawl =
        Pawl.on(new PostgresBackend(dataSource, transactionManager), StoredJson.CODECS)
            .pollEvery(timing.pollEvery());
    this.timing = timing;
  }

  /**
   * @param transactions the application's own manager for {@code dataSource}, so that telling an
   *     agent can join the caller's transaction. It must bind its connection to that {@code
   *     DataSource}, as {@code DataSourceTransactionManager} and {@code JpaTransactionManager} do.
   */
  public static HarnessFactory of(DataSource dataSource, PlatformTransactionManager transactions) {
    return of(dataSource, transactions, Timing.USUAL);
  }

  /**
   * A factory that can also make agents that are asked.
   *
   * @param transactions as for {@link #of(DataSource, PlatformTransactionManager)}
   * @param mailboxes where answers are kept. Over {@code dataSource}, a question and the slot for
   *     its answer are saved together or not at all.
   */
  public static HarnessFactory of(
      DataSource dataSource, PlatformTransactionManager transactions, MailboxFactory mailboxes) {
    return of(dataSource, transactions, mailboxes, Timing.USUAL);
  }

  static HarnessFactory of(
      DataSource dataSource, PlatformTransactionManager transactions, Timing timing) {
    return new HarnessFactory(dataSource, transactions, null, timing);
  }

  static HarnessFactory of(
      DataSource dataSource,
      PlatformTransactionManager transactions,
      MailboxFactory mailboxes,
      Timing timing) {
    return new HarnessFactory(
        dataSource, transactions, Objects.requireNonNull(mailboxes, "mailboxes"), timing);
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
   * Makes the harness for one kind of agent that has no knowledge.
   *
   * @throws IllegalArgumentException as {@link #create(AgentType, Class, Class, Customizer)} does,
   *     and if it is told how to find or show facts
   * @throws IllegalStateException as {@link #create(AgentType, Class, Class, Customizer)} does
   */
  public <I> TellHarness<I> create(
      AgentType type, Class<I> inputType, Customizer<HarnessConfig<I, Void>> customizer) {
    return tellHarness(type, inputType, null, customizer);
  }

  /**
   * Makes the harness for one kind of agent. Once the factory is started, it works on what is saved
   * for it, at once if the factory was started before this call.
   *
   * <p>Its agents have knowledge: facts of one sealed family of records, which tools establish and
   * refute. What somebody said and what was looked up should be different records, and evidence for
   * an approval should come from what was looked up. Nothing checks this.
   *
   * @param factType the family of facts
   * @throws IllegalArgumentException if it has no instructions or no model, if the model will not
   *     take the options, if two tools have one name, if this factory already has the type, if it
   *     is told how long to keep answers, which only agents that are asked have, if a subagent was
   *     not made by this factory or what it is asked cannot be described, if the facts are not such
   *     a family, or if the type ends in {@code " after turns"}
   * @throws IllegalStateException if the factory is closed, or if agents of this type were asked
   *     and questions are still to be answered. Nothing is started then. Make them with {@code
   *     createAsk} until those are answered.
   */
  public <I, F> TellHarness<I> create(
      AgentType type,
      Class<I> inputType,
      Class<F> factType,
      Customizer<HarnessConfig<I, F>> customizer) {
    Objects.requireNonNull(factType, "factType");
    return tellHarness(type, inputType, FactFamily.of(factType), customizer);
  }

  /**
   * Makes the harness for one kind of agent that is asked and has no knowledge.
   *
   * <p>An answer is checked for its shape only, not for whether it is true. A model may answer
   * without using a tool it was given, so an application that depends on one checks {@code
   * stats().toolCalls()} of the answer, which counts the calls the model asked for, whether or not
   * they were made or succeeded. Try the model first: some local servers stop calling tools once
   * they are given an answer shape.
   *
   * @param outputType what it answers. For {@code String} the model writes plain text. For any
   *     other type the model is given its schema, in place of any in the options, and an answer
   *     that does not fit is {@link AskOutcome.Failed}.
   * @throws IllegalArgumentException as {@link #create(AgentType, Class, Class, Customizer)} does,
   *     if the output type cannot be described, or if the mailboxes will not keep an answer as long
   *     as asked
   * @throws IllegalStateException if this factory was given no mailboxes, or is closed
   */
  public <I, O> AskHarness<I, O> createAsk(
      AgentType type,
      Class<I> inputType,
      Class<O> outputType,
      Customizer<HarnessConfig<I, Void>> customizer) {
    return askHarness(type, inputType, outputType, null, customizer);
  }

  /**
   * Makes the harness for one kind of agent that is asked and has knowledge, as {@link
   * #create(AgentType, Class, Class, Customizer)} describes it.
   *
   * <p>An answer is checked for its shape only, not for whether it is true. A model may answer
   * without using a tool it was given, so an application that depends on one checks {@code
   * stats().toolCalls()} of the answer, which counts the calls the model asked for, whether or not
   * they were made or succeeded. Try the model first: some local servers stop calling tools once
   * they are given an answer shape.
   *
   * @param outputType what it answers, as for {@link #createAsk(AgentType, Class, Class,
   *     Customizer)}
   * @throws IllegalArgumentException as {@link #createAsk(AgentType, Class, Class, Customizer)}
   *     does, and if the facts are not such a family
   * @throws IllegalStateException if this factory was given no mailboxes, or is closed
   */
  public <I, O, F> AskHarness<I, O> createAsk(
      AgentType type,
      Class<I> inputType,
      Class<O> outputType,
      Class<F> factType,
      Customizer<HarnessConfig<I, F>> customizer) {
    Objects.requireNonNull(factType, "factType");
    return askHarness(type, inputType, outputType, FactFamily.of(factType), customizer);
  }

  private synchronized <I, F> TellHarness<I> tellHarness(
      AgentType type,
      Class<I> inputType,
      FactFamily<F> family,
      Customizer<HarnessConfig<I, F>> customizer) {
    var config = configure(type, inputType, family, customizer, Optional.empty());
    if (config.answersKept != null) {
      throw new IllegalArgumentException(
          type.value() + " is told, so it has no answers to keep: use createAsk(..)");
    }
    return start(type, inputType, family, config, answers(type, ANSWERS_KEPT), Reports.NONE);
  }

  private synchronized <I, O, F> AskHarness<I, O> askHarness(
      AgentType type,
      Class<I> inputType,
      Class<O> outputType,
      FactFamily<F> family,
      Customizer<HarnessConfig<I, F>> customizer) {
    Objects.requireNonNull(outputType, "outputType");
    if (mailboxes == null) {
      throw new IllegalStateException(
          "an agent that is asked needs a MailboxFactory: give one to HarnessFactory.of(..)");
    }
    Optional<Schema> schema = Optional.empty();
    Function<String, O> reading = outputType::cast;
    if (outputType != String.class) {
      var shape = JsonShape.of(outputType);
      schema = Optional.of(shape.schema());
      reading = shape::read;
    }
    var config = configure(type, inputType, family, customizer, schema);
    var answers = answers(type, config.answersKept == null ? ANSWERS_KEPT : config.answersKept);
    answers.probe();
    var agents = start(type, inputType, family, config, answers, new Reports(true, false, false));
    var harness =
        new RunningAskHarness<>(type, inputType, agents, reading, answers, timing.pollEvery());
    asked.add(harness);
    return harness;
  }

  /** A told harness fills no slot, so those who asked would never hear. */
  private static void requireNothingWaiting(AgentType type, Answers answers) {
    var waiting = answers.unanswered();
    if (waiting > 0) {
      throw new IllegalStateException(
          type.value()
              + ": its agents were asked and "
              + waiting
              + " questions are still to be answered: use createAsk(..)");
    }
  }

  private Answers answers(AgentType type, Duration kept) {
    return new Answers(jdbc, type, transactions, mailboxes, kept);
  }

  /**
   * @param family its facts, or null if it has no knowledge
   * @param answerSchema the shape its answers must have, if they are not plain text
   */
  private <I, F> HarnessConfig<I, F> configure(
      AgentType type,
      Class<I> inputType,
      FactFamily<F> family,
      Customizer<HarnessConfig<I, F>> customizer,
      Optional<Schema> answerSchema) {
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(inputType, "inputType");
    if (closed) {
      throw new IllegalStateException("the factory is closed");
    }
    AfterTurns.requireOwnName(type);
    if (harnesses.containsKey(type)) {
      throw new IllegalArgumentException("there is already a harness for " + type.value());
    }
    var config = new HarnessConfig<I, F>();
    customizer.customize(config);
    if (config.instructions == null || config.instructions.isBlank()) {
      throw new IllegalArgumentException(type.value() + " needs instructions");
    }
    if (config.provider == null) {
      throw new IllegalArgumentException(type.value() + " needs a model: call inference(..)");
    }
    if (family == null && (config.factsFromInput != null || config.knowledgeRenderer != null)) {
      throw new IllegalArgumentException(type.value() + " uses facts but names no type of facts");
    }
    for (var subagent : config.subagents) {
      // Only then are the question and the call it is for saved together.
      if (asked.stream().noneMatch(made -> made == subagent.agent())) {
        throw new IllegalArgumentException(
            type.value()
                + ": the subagent "
                + subagent.name()
                + " was not made by this factory, with createAsk(..)");
      }
    }
    answerSchema.ifPresent(shape -> config.options = config.options.withAnswerSchema(shape));
    config.provider.validate(config.options);
    return config;
  }

  private <I, F> RunningTellHarness<I> start(
      AgentType type,
      Class<I> inputType,
      FactFamily<F> family,
      HarnessConfig<I, F> config,
      Answers answers,
      Reports reports) {
    var bindings = Bindings.of(config.tools);
    if (!reports.answer()) {
      requireNothingWaiting(type, answers);
    }
    var backlog = new Backlog(jdbc, type);
    Map<String, SubagentCalls.Subagent> subagents =
        config.subagents.stream()
            .collect(Collectors.toMap(SubagentCalls.Subagent::name, Function.identity()));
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
                new Contents(jdbc, type, transactions),
                new ApprovalTasks(jdbc, type, transactions),
                answers),
            AgentKnowledge.of(config, family, bindings, jdbc, type),
            transactions,
            reports,
            states -> new SubagentCalls(jdbc, type, transactions, backlog, subagents, states),
            started);
    harnesses.put(type, harness);
    if (started) {
      harness.start();
    }
    return harness;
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
    var harness = harnesses.get(type);
    if (harness == null) {
      throw new IllegalArgumentException("there is no harness for " + type.value());
    }
    return harness.knowledge(agentId, factType);
  }

  /** Where the answers that come later are given. */
  public Replies replies() {
    return replies;
  }

  /**
   * Starts no more work on any harness, and waits for the attempts that are running to end or to be
   * out of time, which may take 10 minutes, or as long as a tool's own attempt timeout. Then nobody
   * listens for answers any more. A summary that is due for a turn that ends during the wait is
   * made after the next start.
   */
  @Override
  public synchronized void close() {
    closed = true;
    // Before Pawl, which an answer is given to.
    harnesses.values().forEach(harness -> harness.subagentCalls().close());
    pawl.close();
    // After Pawl, so that nothing is handed to a closed audience. What still waits to be told may
    // be dropped.
    harnesses.values().forEach(harness -> harness.audience().close());
    asked.forEach(RunningAskHarness::close);
  }
}
