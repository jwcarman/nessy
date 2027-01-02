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
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import javax.sql.DataSource;
import org.jwcarman.mimeo.Mimeo;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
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
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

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

  /** One run of an application: a factory of its own on the shared database. */
  static final class Server implements AutoCloseable {

    final HarnessFactory factory;

    private Server(Timing timing, boolean start) {
      this(Shared.DATA_SOURCE, Shared.TRANSACTIONS, timing, start);
    }

    private Server(
        DataSource source, PlatformTransactionManager transactions, Timing timing, boolean start) {
      factory = HarnessFactory.of(source, transactions, timing);
      if (start) {
        factory.start();
      }
    }

    @Override
    public void close() {
      factory.close();
    }
  }

  static Server server(Timing timing) {
    return new Server(timing, true);
  }

  static Server server() {
    return server(QUICK);
  }

  /** A server whose calls to subagents can be stopped just after they are saved. */
  static Server server(CommittedCalls calls) {
    return new Server(calls, new DataSourceTransactionManager(calls), QUICK, true);
  }

  /**
   * The shared database, with something to run each time a call to a subagent has just been
   * committed. What it throws comes out of the commit, as if the server had gone away between the
   * commit and what follows it.
   */
  static final class CommittedCalls extends DelegatingDataSource {

    private volatile Runnable then = () -> {};

    CommittedCalls() {
      super(Shared.DATA_SOURCE);
    }

    void then(Runnable after) {
      then = after;
    }

    @Override
    public Connection getConnection() throws SQLException {
      return watching(super.getConnection());
    }

    private Connection watching(Connection connection) {
      var asking = new AtomicBoolean();
      return (Connection)
          Proxy.newProxyInstance(
              Connection.class.getClassLoader(),
              new Class<?>[] {Connection.class},
              (self, method, args) -> {
                if (method.getName().equals("prepareStatement")
                    && ((String) args[0]).contains("INSERT INTO nessy_subagent_call")) {
                  asking.set(true);
                }
                Object result;
                try {
                  result = method.invoke(connection, args);
                } catch (InvocationTargetException e) {
                  throw e.getCause();
                }
                if (method.getName().equals("commit") && asking.getAndSet(false)) {
                  then.run();
                }
                return result;
              });
    }
  }

  /** A server whose factory the test is to start. */
  static Server unstartedServer() {
    return new Server(QUICK, false);
  }

  /** What an ask in a test names as who hears how it turned out. */
  record Ref(String name) {

    static Ref fresh() {
      return new Ref("ref-" + UUID.randomUUID());
    }
  }

  /** The outcomes an application was handed, by their recipients. */
  static final class Outcomes<O> implements OutcomeHandler<Ref, O> {

    /** One call of the handler. */
    record Delivered<O>(Ref recipient, AskOutcome<O> outcome, Delivery delivery) {}

    final List<Delivered<O>> all = new CopyOnWriteArrayList<>();

    @Override
    public void deliver(Ref recipient, AskOutcome<O> outcome, Delivery delivery) {
      all.add(new Delivered<>(recipient, outcome, delivery));
    }

    List<Delivered<O>> to(Ref recipient) {
      return all.stream().filter(one -> one.recipient().equals(recipient)).toList();
    }

    /** The outcome for a recipient, once it has been delivered. */
    AskOutcome<O> of(Ref recipient) {
      await().atMost(LIMIT).until(() -> !to(recipient).isEmpty());
      return to(recipient).getFirst().outcome();
    }
  }

  /** Asks, and gives the recipient whose outcome is to be waited for. */
  static <I, O> Ref ask(AskHarness<I, O, Ref> harness, AgentId agentId, I input) {
    var recipient = Ref.fresh();
    harness.ask(agentId, input, recipient);
    return recipient;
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

  /**
   * The turns that are over, as listeners hear of them. Each is read from what is saved, which
   * holds it by the time its end is heard.
   */
  static final class Turns {
    final List<Turn> heard = new CopyOnWriteArrayList<>();
    final List<AgentId> agents = new CopyOnWriteArrayList<>();

    /** A listener for the agents of this type, which this factory has a harness for. */
    TurnListener of(HarnessFactory factory, AgentType type) {
      return TurnListener.of(listener ->
          listener.onTurnEnded((agentId, event) -> {
            var turn = factory.turns(type, agentId).get(event.turnId());
            agents.add(agentId);
            heard.add(turn);
          }));
    }

    List<Turn> atLeast(int count) {
      await().atMost(LIMIT).until(() -> heard.size() >= count);
      return List.copyOf(heard);
    }
  }
}
