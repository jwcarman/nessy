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

import static org.awaitility.Awaitility.await;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Function;
import javax.sql.DataSource;
import org.jwcarman.codec.CodecFactory;
import org.jwcarman.codec.jackson.JacksonCodecFactory;
import org.jwcarman.mimeo.Mimeo;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.substrate.core.lifecycle.ShutdownCoordinator;
import org.jwcarman.substrate.core.mailbox.DefaultMailboxFactory;
import org.jwcarman.substrate.core.notifier.DefaultNotifier;
import org.jwcarman.substrate.core.transform.PayloadTransformer;
import org.jwcarman.substrate.mailbox.MailboxFactory;
import org.jwcarman.substrate.postgresql.mailbox.PostgresMailboxSpi;
import org.jwcarman.substrate.postgresql.notifier.PostgresNotifierSpi;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.Schema;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.tool.Tool;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** What a test needs to run an agent on a real database. */
final class Harnesses {

  static final Duration LIMIT = Duration.ofSeconds(20);
  static final InferenceOptions OPTIONS = InferenceOptions.of("script");
  static final Timing QUICK =
      new Timing(
          Duration.ofSeconds(30),
          Duration.ofDays(1),
          List.of(Duration.ofMillis(20), Duration.ofMillis(40)),
          Duration.ofMillis(50));

  /** Something to be told, with more to it than its text. */
  record Note(String author, String body) {}

  static final InputRenderer<Note> RENDERER =
      note -> List.of(new Block.Text(note.author() + ": " + note.body()));

  private static final class Shared {
    static final HikariDataSource DATA_SOURCE = connect();
    static final DataSourceTransactionManager TRANSACTIONS =
        new DataSourceTransactionManager(DATA_SOURCE);

    private static HikariDataSource connect() {
      var database = Mimeo.newDatabase();
      var source = new HikariDataSource();
      source.setJdbcUrl(database.url());
      source.setUsername(database.username());
      source.setPassword(database.password());
      source.setMaximumPoolSize(20);
      return source;
    }
  }

  private Harnesses() {}

  /** Counts the statements run through it. */
  static final class CountingJdbcTemplate extends JdbcTemplate {

    final AtomicInteger statements = new AtomicInteger();

    CountingJdbcTemplate() {
      super(Harnesses.dataSource());
    }

    @Override
    protected void applyStatementSettings(Statement statement) throws SQLException {
      statements.incrementAndGet();
      super.applyStatementSettings(statement);
    }
  }

  static DataSource dataSource() {
    return Shared.DATA_SOURCE;
  }

  /** A pool of its own on the same database, to be set up and closed by one test. */
  static HikariDataSource pool() {
    var shared = Shared.DATA_SOURCE;
    var pool = new HikariDataSource();
    pool.setJdbcUrl(shared.getJdbcUrl());
    pool.setUsername(shared.getUsername());
    pool.setPassword(shared.getPassword());
    return pool;
  }

  /** The same database by another way in, so that its transactions are not the factory's. */
  static DataSource anotherDataSource() {
    var shared = Shared.DATA_SOURCE;
    return new DriverManagerDataSource(
        shared.getJdbcUrl(), shared.getUsername(), shared.getPassword());
  }

  /** A factory that has been started. */
  static HarnessFactory factory(Timing timing) {
    var factory = HarnessFactory.of(Shared.DATA_SOURCE, Shared.TRANSACTIONS, timing);
    factory.start();
    return factory;
  }

  static HarnessFactory factory() {
    return factory(QUICK);
  }

  /**
   * One run of an application that asks its agents: a factory, and Substrate on the same database
   * with a listener of its own and a codec such as an application would give it.
   */
  static final class Server implements AutoCloseable {

    final MailboxFactory mailboxes;
    final HarnessFactory factory;
    private final PostgresNotifierSpi notifier;

    /** One whose factory has been started. */
    Server(Duration longestMailbox, Timing timing) {
      this(longestMailbox, timing, true);
    }

    private Server(Duration longestMailbox, Timing timing, boolean start) {
      notifier = notifier(Shared.DATA_SOURCE);
      mailboxes = mailboxes(Shared.DATA_SOURCE, notifier, longestMailbox);
      notifier.start();
      await().atMost(LIMIT).until(notifier::isListening);
      factory = HarnessFactory.of(Shared.DATA_SOURCE, Shared.TRANSACTIONS, mailboxes, timing);
      if (start) {
        factory.start();
      }
    }

    @Override
    public void close() {
      factory.close();
      notifier.stop();
    }
  }

  static PostgresNotifierSpi notifier(DataSource dataSource) {
    return new PostgresNotifierSpi(new JdbcTemplate(dataSource), dataSource, "nessy_test");
  }

  /** Mailboxes on this database, with a codec such as an application would give them. */
  static MailboxFactory mailboxes(
      DataSource dataSource, PostgresNotifierSpi notifier, Duration longest) {
    CodecFactory codecs = new JacksonCodecFactory(JsonMapper.builder().build());
    return new DefaultMailboxFactory(
        new PostgresMailboxSpi(new JdbcTemplate(dataSource), "test:"),
        codecs,
        PayloadTransformer.IDENTITY,
        new DefaultNotifier(notifier, codecs),
        longest,
        new ShutdownCoordinator());
  }

  static Server server(Timing timing) {
    return new Server(Duration.ofDays(30), timing);
  }

  static Server server() {
    return server(QUICK);
  }

  /** A server whose factory the test is to start. */
  static Server unstartedServer() {
    return new Server(Duration.ofDays(30), QUICK, false);
  }

  static TransactionTemplate transactions() {
    return new TransactionTemplate(Shared.TRANSACTIONS);
  }

  /** How many inputs the table holds for this agent. */
  static int rowsWaiting(AgentId agentId) {
    return JdbcClient.create(Shared.DATA_SOURCE)
        .sql("SELECT count(*) FROM nessy_backlog WHERE agent_id = ?")
        .param(agentId.value())
        .query(Integer.class)
        .single();
  }

  /** How many tasks Pawl still holds for this agent. */
  static int openTasks(AgentId agentId) {
    return JdbcClient.create(anotherDataSource())
        .sql("SELECT count(*) FROM pawl_task WHERE instance_id = ?")
        .param(agentId.value().toString())
        .query(Integer.class)
        .single();
  }

  /** How many approvals the harness still remembers a task for. */
  static int approvalTasks(AgentId agentId) {
    return JdbcClient.create(anotherDataSource())
        .sql("SELECT count(*) FROM nessy_approval_task WHERE agent_id = ?")
        .param(agentId.value())
        .query(Integer.class)
        .single();
  }

  /** A type of its own, so that one test never does another's work. */
  static AgentType freshType() {
    return new AgentType("agent-" + UUID.randomUUID());
  }

  static <I> RunningTellHarness<I> running(TellHarness<I> harness) {
    return (RunningTellHarness<I>) harness;
  }

  static Tool tool(String name, Function<Block.ToolCall, ToolResult> work) {
    var descriptor = new ToolDescriptor(name, "Does " + name, new Schema("{\"type\":\"object\"}"));
    return new Tool() {
      @Override
      public ToolDescriptor descriptor() {
        return descriptor;
      }

      @Override
      public ToolResult call(Block.ToolCall call) {
        return work.apply(call);
      }
    };
  }

  static Tool echo(String name) {
    return tool(name, call -> ToolResult.of(call, name + " done"));
  }

  static Block.ToolCall call(String id, String tool) {
    return new Block.ToolCall(id, tool, "{}");
  }

  /** Calls the tools until the turn holds their results, then answers. */
  static Function<InferenceContext, InferenceResult> callingThenAnswering(Block.ToolCall... calls) {
    return context ->
        context.activeTurn().exchanges().isEmpty() ? Samples.calls(calls) : Samples.answer("done");
  }

  /** The turns that are over, as they are heard. */
  static final class Turns implements BiConsumer<AgentId, Turn> {
    final List<Turn> heard = new CopyOnWriteArrayList<>();
    final List<AgentId> agents = new CopyOnWriteArrayList<>();

    @Override
    public void accept(AgentId agentId, Turn turn) {
      agents.add(agentId);
      heard.add(turn);
    }

    List<Turn> atLeast(int count) {
      await().atMost(LIMIT).until(() -> heard.size() >= count);
      return List.copyOf(heard);
    }
  }
}
