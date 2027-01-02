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

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.DoomedAgent.PAY;
import static org.jwcarman.nessy.harness.DoomedAgent.SHORT;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.running;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.CallFailure;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.nessy.harness.DoomedAgent.During;
import org.jwcarman.nessy.harness.DoomedAgent.PaymentFact;
import org.jwcarman.nessy.harness.Harnesses.Outcomes;
import org.jwcarman.nessy.harness.Harnesses.Ref;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

/** A process that is killed in the middle of a turn, and another that takes its work up. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class CrashTest {

  private static final String UNKNOWN =
      "Nobody knows whether this was done. It may have been. Check before trying it again.";

  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final Turns turns = new Turns();
  private final ScriptedModel model = new ScriptedModel(DoomedAgent::payingOnTheFirst);

  @TempDir Path directory;

  private HarnessFactory factory;
  private Harnesses.Server server;

  @BeforeEach
  void makeThePaymentsTable() {
    JdbcClient.create(Harnesses.dataSource())
        .sql("CREATE TABLE IF NOT EXISTS crash_payment (agent_id UUID NOT NULL)")
        .update();
  }

  @AfterEach
  void close() {
    if (factory != null) {
      factory.close();
    }
    if (server != null) {
      server.close();
    }
  }

  @Nested
  class A_process_killed {

    @Test
    void during_a_model_call_leaves_the_call_to_be_made_again() {
      kill(During.A_MODEL_CALL);
      assertThat(payments()).isZero();

      var harness = takeUp();
      turns.atLeast(2);

      var inputs = model.shown.stream().map(context -> context.activeTurn().input()).toList();
      assertThat(inputs).containsExactly(text("one"), text("one"), text("two"));
      assertThat(running(harness).events(agent))
          .filteredOn(AgentEvent.InferenceAnswered.class::isInstance)
          .hasSize(2);
      assertThat(payments()).isEqualTo(1);
      assertThat(running(harness).state(agent)).isInstanceOf(AgentState.Idle.class);
    }

    @Test
    void during_a_tool_call_does_not_run_it_again_and_tells_the_model_nobody_knows() {
      kill(During.A_TOOL_CALL);
      assertThat(payments()).isEqualTo(1);
      assertThat(facts()).isZero();

      var harness = takeUp();
      turns.atLeast(2);

      var lost = ToolResult.failed(PAY, UNKNOWN);
      assertThat(model.shown.getFirst().activeTurn().exchanges().getLast().results())
          .containsExactly(lost);
      var first = model.shown.getLast().history().getFirst();
      assertThat(first.exchanges().getLast().results()).containsExactly(lost);
      assertThat(first.result())
          .contains(new Turn.Result.Answered(Samples.answer("done").content()));
      assertThat(model.shown.getLast().activeTurn().input()).isEqualTo(text("two"));
      assertThat(running(harness).events(agent))
          .filteredOn(AgentEvent.ToolFailed.class::isInstance)
          .extracting(event -> ((AgentEvent.ToolFailed) event).kind())
          .containsExactly(CallFailure.PAST_DEADLINE);
      assertThat(running(harness).events(agent))
          .filteredOn(AgentEvent.InferenceAnswered.class::isInstance)
          .hasSize(2);
      assertThat(payments()).isEqualTo(1);
      assertThat(facts()).isZero();
    }

    @Test
    void after_a_result_was_saved_keeps_the_result_and_its_fact_and_casts_no_doubt_on_them() {
      kill(During.AFTER_A_RESULT);
      assertThat(payments()).isEqualTo(1);
      assertThat(facts()).isEqualTo(1);
      assertThat(Harnesses.openTasks(agent)).isPositive();

      var root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
      var logged = new ListAppender<ILoggingEvent>();
      logged.start();
      root.addAppender(logged);
      try {
        var harness = takeUp();
        turns.atLeast(2);
        // The task that paid is still there, until it is given up on.
        await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);

        var paid = ToolResult.of(PAY, "paid");
        assertThat(model.shown.getFirst().activeTurn().exchanges().getLast().results())
            .containsExactly(paid);
        assertThat(running(harness).events(agent))
            .filteredOn(AgentEvent.ToolFailed.class::isInstance)
            .isEmpty();
      } finally {
        root.detachAppender(logged);
      }
      var said = List.copyOf(logged.list).stream().map(ILoggingEvent::getFormattedMessage).toList();
      assertThat(said).isNotEmpty();
      assertThat(said).noneMatch(line -> line.contains("nobody knows"));
      assertThat(payments()).isEqualTo(1);
      assertThat(facts()).isEqualTo(1);
    }
  }

  @Nested
  class An_asked_agent_killed {

    @Test
    void after_a_turn_ended_but_before_its_outcome_was_delivered_it_is_still_delivered() {
      kill(During.BEFORE_THE_DELIVERY);

      var outcomes = deliveries();

      assertThat(outcomes.of(DoomedAgent.ASKER))
          .isInstanceOfSatisfying(
              AskOutcome.Answered.class, it -> assertThat(it.value()).isEqualTo("paid"));
      assertThat(model.shown).isEmpty();
    }

    @Test
    void after_a_turn_ended_but_before_its_row_was_saved_the_next_server_saves_it() {
      kill(During.BEFORE_THE_DELIVERY);
      assertThat(turnRows()).isZero();

      var outcomes = deliveries();

      outcomes.of(DoomedAgent.ASKER);
      await().atMost(LIMIT).until(() -> turnRows() == 1);
      assertThat(model.shown).isEmpty();
    }

    private int turnRows() {
      return JdbcClient.create(Harnesses.dataSource())
          .sql("SELECT count(*) FROM nessy_agent_turn WHERE agent_id = ?")
          .param(agent.value())
          .query(Integer.class)
          .single();
    }

    @Test
    void once_its_outcome_was_handed_over_and_before_the_handler_ran_it_is_delivered_once() {
      var output = kill(During.AFTER_THE_HAND_OVER);
      assertThat(output.lines()).noneMatch(line -> line.startsWith(DoomedAgent.KEY));
      assertThat(handedOver()).isEqualTo(1);

      var outcomes = deliveries();

      outcomes.of(DoomedAgent.ASKER);
      await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);
      assertThat(outcomes.to(DoomedAgent.ASKER)).hasSize(1);
      assertThat(model.shown).isEmpty();
    }

    private int handedOver() {
      return DoomedAgent.handedOver(JdbcClient.create(Harnesses.dataSource()), type, agent);
    }

    @Test
    void while_the_handler_ran_it_is_called_again_with_the_same_key() {
      var output = kill(During.THE_DELIVERY);

      var outcomes = deliveries();

      outcomes.of(DoomedAgent.ASKER);
      var key = outcomes.to(DoomedAgent.ASKER).getFirst().delivery().key();
      assertThat(output.lines()).contains(DoomedAgent.KEY + key);
      assertThat(model.shown).isEmpty();
    }

    private Outcomes<String> deliveries() {
      server = Harnesses.server(SHORT);
      var outcomes = new Outcomes<String>();
      server
          .factory
          .harness(type.value())
          .input(String.class)
          .instructions("You pay bills.")
          .inference(model, OPTIONS)
          .deliver(Ref.class, outcomes)
          .build();
      return outcomes;
    }
  }

  private int facts() {
    return DoomedAgent.facts(JdbcClient.create(Harnesses.dataSource()), agent);
  }

  private static List<Block.InputContent> text(String text) {
    return List.of(new Block.Text(text));
  }

  private int payments() {
    return JdbcClient.create(Harnesses.dataSource())
        .sql("SELECT count(*) FROM crash_payment WHERE agent_id = ?")
        .param(agent.value())
        .query(Integer.class)
        .single();
  }

  /** The same kind of agent, in this process. */
  private TellHarness<String> takeUp() {
    factory = Harnesses.factory(SHORT);
    var payments = DoomedAgent.payments(Harnesses.dataSource(), agent, () -> {});
    return factory
        .harness(type.value())
        .input(String.class)
        .facts(PaymentFact.class, Customizer.withDefaults())
        .instructions("You pay bills.")
        .inference(model, OPTIONS)
        .toolMethods(payments, Approver.allow())
        .listener(turns.of(factory, type))
        .build();
  }

  /**
   * Runs the doomed process until it has halted itself.
   *
   * @return what it printed
   */
  private String kill(During during) {
    var database = (HikariDataSource) Harnesses.dataSource();
    var output = directory.resolve("child.log");
    var command =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                DoomedAgent.class.getName(),
                type.value(),
                agent.value().toString(),
                during.name())
            .redirectErrorStream(true)
            .redirectOutput(output.toFile());
    command.environment().put(DoomedAgent.URL, database.getJdbcUrl());
    command.environment().put(DoomedAgent.USERNAME, database.getUsername());
    command.environment().put(DoomedAgent.PASSWORD, database.getPassword());
    Process child = null;
    try {
      child = command.start();
      assertThat(child.waitFor(90, TimeUnit.SECONDS))
          .as(() -> "the child did not end: " + read(output))
          .isTrue();
      assertThat(child.exitValue()).as(() -> read(output)).isEqualTo(DoomedAgent.HALTED);
      return read(output);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    } finally {
      if (child != null) {
        child.destroyForcibly();
      }
    }
  }

  private static String read(Path output) {
    try {
      return Files.readString(output);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
