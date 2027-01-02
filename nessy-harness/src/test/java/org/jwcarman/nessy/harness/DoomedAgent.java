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

import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.QUICK;
import static org.jwcarman.nessy.harness.Harnesses.call;
import static org.jwcarman.nessy.harness.Harnesses.callingThenAnswering;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.harness.Harnesses.Ref;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.tool.ToolSource;
import org.jwcarman.varve.tool.annotation.AnnotatedTools;
import org.jwcarman.varve.tool.annotation.ToolMethod;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.DefaultTransactionStatus;

/**
 * A process that is told two things and dies in the middle of the first: during a model call,
 * during a tool call, or just after a tool's result was saved. Or one that is asked something and
 * dies once its turn has ended, before the outcome is delivered, once it is handed over to be
 * delivered, or while the handler has it. Nothing is closed or rolled back: the process is halted.
 */
final class DoomedAgent {

  static final int HALTED = 42;
  static final String URL = "NESSY_CHILD_URL";
  static final String USERNAME = "NESSY_CHILD_USERNAME";
  static final String PASSWORD = "NESSY_CHILD_PASSWORD";

  /** Who the asked child names as the one to hear. */
  static final Ref ASKER = new Ref("the asker");

  /** What the child prints before the key of the delivery it had when it died. */
  static final String KEY = "KEY=";

  /** Where to die. */
  enum During {
    A_MODEL_CALL,
    A_TOOL_CALL,
    AFTER_A_RESULT,
    BEFORE_THE_DELIVERY,
    AFTER_THE_HAND_OVER,
    THE_DELIVERY
  }

  /** What paying establishes. */
  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface PaymentFact {
    @JsonTypeName("paid")
    record Paid(String bill) implements PaymentFact {}
  }

  /**
   * An attempt is noticed as lost only after this long, by the policy that was saved with its task.
   */
  static final Timing SHORT =
      new Timing(Duration.ofSeconds(2), Duration.ofDays(1), QUICK.retryPauses(), QUICK.pollEvery());

  static final Block.ToolCall PAY = call("a", "pay");

  private DoomedAgent() {}

  /**
   * A model that asks to pay when it is told "one", and answers once it has the result or when it
   * is told anything else.
   */
  static InferenceResult payingOnTheFirst(InferenceContext context) {
    return context.activeTurn().input().equals(List.of(new Block.Text("one")))
        ? callingThenAnswering(PAY).apply(context)
        : Samples.answer("done");
  }

  /** A tool that writes down that it paid, and then does whatever comes next. */
  public static final class Payments {
    private final DataSource dataSource;
    private final AgentId agent;
    private final Runnable then;

    Payments(DataSource dataSource, AgentId agent, Runnable then) {
      this.dataSource = dataSource;
      this.agent = agent;
      this.then = then;
    }

    @ToolMethod("Pays the bill")
    public String pay(ToolContext<PaymentFact> context) {
      JdbcClient.create(dataSource)
          .sql("INSERT INTO crash_payment (agent_id) VALUES (?)")
          .param(agent.value())
          .update();
      context.establish(new PaymentFact.Paid("one"));
      then.run();
      return "paid";
    }
  }

  static ToolSource payments(DataSource dataSource, AgentId agent, Runnable then) {
    return AnnotatedTools.of(
        new Payments(dataSource, agent, then), config -> config.resolver(ToolContexts.resolver()));
  }

  /** How many facts are saved for an agent. */
  static int facts(JdbcClient database, AgentId agent) {
    return database
        .sql("SELECT count(*) FROM nessy_fact WHERE agent_id = ?")
        .param(agent.value())
        .query(Integer.class)
        .single();
  }

  /** Asks one thing, and dies in the first commit after its turn's, with nothing delivered. */
  private static void askAndDie(AgentType type, AgentId agent, DataSource dataSource)
      throws InterruptedException {
    var elsewhere =
        JdbcClient.create(
            new DriverManagerDataSource(
                System.getenv(URL), System.getenv(USERNAME), System.getenv(PASSWORD)));
    var transactions =
        new DataSourceTransactionManager(dataSource) {
          private static final long serialVersionUID = 1L;

          @Override
          protected void doCommit(DefaultTransactionStatus status) {
            if (turnEnded(elsewhere, agent)) {
              Runtime.getRuntime().halt(HALTED);
            }
            super.doCommit(status);
          }
        };
    // The handler never returns, so what is owed is never removed here.
    askAndStayAlive(
        type,
        agent,
        HarnessFactory.of(dataSource, transactions, SHORT),
        (to, outcome, delivery) -> {
          try {
            stayAlive();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
  }

  /** How many deliveries of this agent's outcomes are waiting as tasks of their own. */
  static int handedOver(JdbcClient database, AgentType type, AgentId agent) {
    return database
        .sql("SELECT count(*) FROM pawl_task WHERE state_machine = ? AND instance_id = ?")
        .params(Deliveries.nameFor(type), agent.value().toString())
        .query(Integer.class)
        .single();
  }

  /**
   * Asks one thing, and dies in the first commit after the one that saved the task that delivers,
   * which comes before the handler: taking that task up is a commit of its own.
   */
  private static void askAndDieHandingOver(AgentType type, AgentId agent, DataSource dataSource)
      throws InterruptedException {
    var elsewhere =
        JdbcClient.create(
            new DriverManagerDataSource(
                System.getenv(URL), System.getenv(USERNAME), System.getenv(PASSWORD)));
    var transactions =
        new DataSourceTransactionManager(dataSource) {
          private static final long serialVersionUID = 1L;

          @Override
          protected void doCommit(DefaultTransactionStatus status) {
            if (handedOver(elsewhere, type, agent) > 0) {
              Runtime.getRuntime().halt(HALTED);
            }
            super.doCommit(status);
          }
        };
    // It would say so, if it were called.
    askAndStayAlive(
        type,
        agent,
        HarnessFactory.of(dataSource, transactions, SHORT),
        (to, outcome, delivery) -> {
          System.out.println(KEY + delivery.key());
          System.out.flush();
        });
  }

  /** Asks one thing, and dies in the handler, having said which delivery it was. */
  private static void askAndDieDelivering(AgentType type, AgentId agent, DataSource dataSource)
      throws InterruptedException {
    askAndStayAlive(
        type,
        agent,
        HarnessFactory.of(dataSource, new DataSourceTransactionManager(dataSource), SHORT),
        (to, outcome, delivery) -> {
          System.out.println(KEY + delivery.key());
          System.out.flush();
          Runtime.getRuntime().halt(HALTED);
        });
  }

  private static void askAndStayAlive(
      AgentType type, AgentId agent, HarnessFactory factory, OutcomeHandler<Ref, String> handler)
      throws InterruptedException {
    factory.start();
    factory
        .harness(type.value())
        .input(String.class)
        .instructions("You pay bills.")
        .inference(new ScriptedModel(_ -> Samples.answer("paid")), OPTIONS)
        .deliver(Ref.class, handler)
        .build()
        .ask(agent, "one", ASKER);
    stayAlive();
  }

  private static boolean turnEnded(JdbcClient database, AgentId agent) {
    return database
            .sql(
                "SELECT count(*) FROM pawl_event WHERE instance_id = ?"
                    + " AND position(convert_to('inference-answered', 'UTF8') IN body) > 0")
            .param(agent.value().toString())
            .query(Integer.class)
            .single()
        > 0;
  }

  /** Alive until a thread of the harness halts the process. Coming out of this is a failure. */
  private static void stayAlive() throws InterruptedException {
    var never = new CountDownLatch(1);
    if (!never.await(1, TimeUnit.MINUTES)) {
      System.exit(1);
    }
  }

  public static void main(String[] args) throws InterruptedException {
    var type = new AgentType(args[0]);
    var agent = new AgentId(UUID.fromString(args[1]));
    var during = During.valueOf(args[2]);
    var dataSource = new HikariDataSource();
    dataSource.setJdbcUrl(System.getenv(URL));
    dataSource.setUsername(System.getenv(USERNAME));
    dataSource.setPassword(System.getenv(PASSWORD));
    if (during == During.BEFORE_THE_DELIVERY) {
      askAndDie(type, agent, dataSource);
      return;
    }
    if (during == During.AFTER_THE_HAND_OVER) {
      askAndDieHandingOver(type, agent, dataSource);
      return;
    }
    if (during == During.THE_DELIVERY) {
      askAndDieDelivering(type, agent, dataSource);
      return;
    }
    // Not before both have been told, so that one is waiting when the process dies.
    var toldBoth = new CountDownLatch(1);
    Runnable die =
        () -> {
          try {
            toldBoth.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
          }
          Runtime.getRuntime().halt(HALTED);
        };
    var model =
        new ScriptedModel(context -> {
          if (during == During.A_MODEL_CALL) {
            die.run();
          }
          return payingOnTheFirst(context);
        });
    // A way in of its own, which sees only what has been committed.
    var elsewhere =
        JdbcClient.create(
            new DriverManagerDataSource(
                System.getenv(URL), System.getenv(USERNAME), System.getenv(PASSWORD)));
    var telling = Thread.currentThread();
    var transactions =
        new DataSourceTransactionManager(dataSource) {
          private static final long serialVersionUID = 1L;

          @Override
          protected void doCommit(DefaultTransactionStatus status) {
            super.doCommit(status);
            // The thread that tells is left to go on, or both would never have been told.
            if (during == During.AFTER_A_RESULT
                && Thread.currentThread() != telling
                && facts(elsewhere, agent) > 0) {
              die.run();
            }
          }
        };
    Runnable afterPaying = during == During.A_TOOL_CALL ? die : () -> {};
    var factory = HarnessFactory.of(dataSource, transactions, SHORT);
    factory.start();
    var harness =
        factory
            .harness(type.value())
            .input(String.class)
            .facts(PaymentFact.class, Customizer.withDefaults())
            .instructions("You pay bills.")
            .inference(model, OPTIONS)
            .tools(payments(dataSource, agent, afterPaying), Approver.allow())
            .build();
    harness.tell(agent, "one");
    harness.tell(agent, "two");
    toldBoth.countDown();
    stayAlive();
  }
}
