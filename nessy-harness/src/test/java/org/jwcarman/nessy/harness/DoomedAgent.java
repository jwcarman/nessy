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
import static org.jwcarman.nessy.harness.Harnesses.tool;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.tool.Tool;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/**
 * A process that is told two things and dies in the middle of the first, during a model call or
 * during a tool call. Nothing is closed or rolled back: the process is halted.
 */
final class DoomedAgent {

  static final int HALTED = 42;
  static final String URL = "NESSY_CHILD_URL";
  static final String USERNAME = "NESSY_CHILD_USERNAME";
  static final String PASSWORD = "NESSY_CHILD_PASSWORD";

  /** Where to die. */
  enum During {
    A_MODEL_CALL,
    A_TOOL_CALL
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
  static Tool payments(DataSource dataSource, AgentId agent, Runnable then) {
    return tool(
        "pay",
        it -> {
          JdbcClient.create(dataSource)
              .sql("INSERT INTO crash_payment (agent_id) VALUES (?)")
              .param(agent.value())
              .update();
          then.run();
          return ToolResult.of(it, "paid");
        });
  }

  public static void main(String[] args) throws InterruptedException {
    var type = new AgentType(args[0]);
    var agent = new AgentId(UUID.fromString(args[1]));
    var during = During.valueOf(args[2]);
    var dataSource = new HikariDataSource();
    dataSource.setJdbcUrl(System.getenv(URL));
    dataSource.setUsername(System.getenv(USERNAME));
    dataSource.setPassword(System.getenv(PASSWORD));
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
    var factory =
        TellHarnessFactory.of(dataSource, new DataSourceTransactionManager(dataSource), SHORT);
    var harness =
        factory.create(
            type,
            String.class,
            config ->
                config
                    .instructions("You pay bills.")
                    .inference(model, OPTIONS)
                    .tools(payments(dataSource, agent, die), Approver.allow()));
    harness.tell(agent, "one");
    harness.tell(agent, "two");
    toldBoth.countDown();
    // Alive until a thread of the harness halts the process. Coming out of this is a failure.
    var never = new CountDownLatch(1);
    if (!never.await(1, TimeUnit.MINUTES)) {
      System.exit(1);
    }
  }
}
