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

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.pawl.Pawl;
import org.jwcarman.pawl.postgres.PostgresStorage;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Makes harnesses that keep their agents in Postgres. The tables are made by the changelogs that
 * this module and Pawl name in {@code META-INF/migratory.properties}.
 *
 * <p>Closing it stops the work on every harness it made. What is saved stays, and is taken up again
 * by whoever makes a harness of the same type.
 */
public final class TellHarnessFactory implements AutoCloseable {

  private final Map<AgentType, RunningTellHarness<?>> harnesses = new ConcurrentHashMap<>();
  private final Replies replies = new HarnessReplies(harnesses);
  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;
  private final Pawl pawl;
  private final Timing timing;
  private boolean closed;

  private TellHarnessFactory(
      DataSource dataSource, PlatformTransactionManager transactionManager, Timing timing) {
    this.jdbc = new JdbcTemplate(Objects.requireNonNull(dataSource, "dataSource"));
    this.transactions =
        new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactions"));
    // Whatever the database does unless told otherwise. A caller's own transaction keeps its
    // level, and the backlog turns away one that will not do.
    this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.pawl =
        Pawl.on(new PostgresStorage(dataSource, transactionManager), StoredJson.CODECS)
            .pollEvery(timing.pollEvery());
    this.timing = timing;
  }

  /**
   * @param transactions the application's own manager for {@code dataSource}, so that telling an
   *     agent can join the caller's transaction. It must bind its connection to that {@code
   *     DataSource}, as {@code DataSourceTransactionManager} and {@code JpaTransactionManager} do.
   */
  public static TellHarnessFactory of(
      DataSource dataSource, PlatformTransactionManager transactions) {
    return of(dataSource, transactions, Timing.USUAL);
  }

  static TellHarnessFactory of(
      DataSource dataSource, PlatformTransactionManager transactions, Timing timing) {
    return new TellHarnessFactory(dataSource, transactions, timing);
  }

  /**
   * Makes the harness for one kind of agent, which starts at once on any work saved for it.
   *
   * @throws IllegalArgumentException if it has no instructions or no model, if the model will not
   *     take the options, if two tools have one name, or if this factory already has the type
   */
  public synchronized <I> TellHarness<I> create(
      AgentType type, Class<I> inputType, Customizer<TellHarnessConfig<I>> customizer) {
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(inputType, "inputType");
    if (closed) {
      throw new IllegalStateException("the factory is closed");
    }
    if (harnesses.containsKey(type)) {
      throw new IllegalArgumentException("there is already a harness for " + type.value());
    }
    var config = new TellHarnessConfig<I>();
    customizer.customize(config);
    if (config.instructions == null || config.instructions.isBlank()) {
      throw new IllegalArgumentException(type.value() + " needs instructions");
    }
    if (config.provider == null) {
      throw new IllegalArgumentException(type.value() + " needs a model: call inference(..)");
    }
    config.provider.validate(config.options);
    var harness =
        new RunningTellHarness<>(
            type,
            inputType,
            config,
            timing,
            pawl,
            new Tables(
                new Backlog(jdbc, type),
                new Contents(jdbc, type, transactions),
                new ApprovalTasks(jdbc, type, transactions)),
            AgentKnowledge.of(config.knowledge, jdbc, type),
            transactions);
    harnesses.put(type, harness);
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
   * Waits for the attempts that are running to end or to be out of time, which may take 10 minutes,
   * or as long as a tool's own attempt timeout. The harnesses are closed one after another, and
   * those not yet reached go on taking work.
   */
  @Override
  public synchronized void close() {
    closed = true;
    harnesses.values().forEach(RunningTellHarness::close);
  }
}
