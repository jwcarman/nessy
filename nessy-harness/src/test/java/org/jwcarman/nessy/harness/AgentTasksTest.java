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
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.CallFailure;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.nessy.backend.effect.AgentEffect;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.core.AgentCommand;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.nessy.inference.Failure;
import org.jwcarman.pawl.AbandonedTask;
import org.jwcarman.pawl.Recorded;
import org.jwcarman.pawl.TaskContext;
import org.jwcarman.pawl.TaskOutcome;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.JsonNodeFactory;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AgentTasksTest {

  private static final AgentType TYPE = new AgentType("clerk");

  private final AtomicInteger asked = new AtomicInteger();
  private final List<AgentId> ended = new ArrayList<>();
  private final ScriptedModel model = new ScriptedModel(context -> Samples.answer("done"));

  /** Nothing is listening here, so anything that reaches for the database fails. */
  private final JdbcTemplate nothing =
      new JdbcTemplate(new DriverManagerDataSource("jdbc:postgresql://localhost:1/none", "x", "x"));

  private AgentTasks tasksOf(AgentState state) {
    return tasksOf(state, nothing);
  }

  private AgentTasks tasksOf(AgentState state, JdbcTemplate approvals) {
    return tasksOf(state, approvals, new Owed(nothing, Codecs.plain(TYPE)));
  }

  private AgentTasks tasksOf(AgentState state, JdbcTemplate approvals, Owed owed) {
    return tasksOf(state, approvals, owed, new Audience(TYPE, List.of()));
  }

  private AgentTasks tasksOf(
      AgentState state, JdbcTemplate approvals, Owed owed, Audience audience) {
    return tasksOf(state, approvals, owed, audience, id -> List.of(), (id, turn) -> {});
  }

  private AgentTasks tasksOf(
      AgentState state,
      JdbcTemplate approvals,
      Owed owed,
      Audience audience,
      Function<AgentId, List<Recorded<AgentEvent>>> history,
      BiConsumer<AgentId, TurnId> delivery) {
    var config =
        new BuilderSteps.Chosen<String, Void>().instructions("Hi.").inference(model, OPTIONS);
    config.tool(
        Harnesses.echo("pay"),
        request -> {
          asked.incrementAndGet();
          return Awaited.ready(ApprovalResult.approved());
        });
    var bindings = Bindings.of(config.offers());
    return new AgentTasks(
        TYPE,
        config,
        bindings,
        Harnesses.QUICK,
        new Tables(
            new Backlog(nothing, Codecs.plain(TYPE)),
            new Contents(nothing, Codecs.plain(TYPE), transactions(nothing)),
            new ApprovalTasks(approvals, Codecs.plain(TYPE), transactions(approvals)),
            owed,
            new TurnRows(nothing, TYPE, transactions(nothing))),
        AgentKnowledge.of(config, null, bindings, nothing, Codecs.plain(TYPE)),
        new SubagentCalls(
            approvals,
            TYPE,
            transactions(approvals),
            new Backlog(nothing, Codecs.plain(TYPE)),
            Map.of(),
            id -> state),
        new Agents(
            id -> state, history, id -> {}, (id, command, ifRecorded) -> {}, ended::add, delivery),
        audience,
        transactions(nothing),
        ObservationRegistry.NOOP);
  }

  private static TransactionTemplate transactions(JdbcTemplate jdbc) {
    return new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
  }

  private static TaskContext context() {
    return new TaskContext(new UUID(0, 9).toString(), new UUID(0, 8).toString(), 1, Instant.MAX);
  }

  private static AgentState awaiting() {
    return AgentState.idle(Seq.NONE).applyAll(List.of(Stories.started(), Stories.requested()));
  }

  private static AgentState inferring() {
    return AgentState.idle(Seq.NONE).apply(Stories.started());
  }

  @Test
  void the_model_is_not_asked_for_a_turn_that_is_not_open() {
    var tasks = tasksOf(AgentState.idle(Seq.NONE));

    var outcome =
        tasks.perform(new AgentTask.Perform(new AgentEffect.Infer(Stories.TURN)), context());

    assertThat(outcome).isEqualTo(TaskOutcome.done());
    assertThat(model.shown).isEmpty();
  }

  @Test
  void an_approver_is_not_asked_about_a_call_already_decided() {
    var tasks =
        tasksOf(
            awaiting()
                .apply(
                    new AgentEvent.ToolApproved(
                        Seq.of(3),
                        Stories.TURN,
                        Stories.READ,
                        Optional.empty(),
                        Stories.evidence(),
                        Stories.READ_KEY)));

    var outcome = tasks.perform(new AgentTask.Perform(Stories.APPROVE_READ), context());

    assertThat(outcome).isEqualTo(TaskOutcome.done());
    assertThat(asked).hasValue(0);
  }

  @Test
  void a_tool_is_not_called_while_its_approval_is_still_open() {
    var tasks = tasksOf(awaiting());
    var early =
        new AgentTask.Perform(
            new AgentEffect.CallTool(
                Stories.TURN, Stories.REQUEST, Stories.PAY, ToolName.of("pay"), Stories.PAY_KEY));

    assertThat(tasks.perform(early, context())).isEqualTo(TaskOutcome.done());
  }

  @Test
  void the_news_that_a_turn_ended_is_told_however_often_it_takes() {
    var tasks = tasksOf(awaiting());

    var policy = tasks.policyFor(new AgentTask.AfterTurn());

    assertThat(policy).isEqualTo(tasks.policyFor(new AgentTask.TakeNext()));
  }

  @Test
  void the_work_after_a_turn_is_only_told_that_it_ended() {
    var tasks = tasksOf(awaiting());

    var outcome = tasks.perform(new AgentTask.AfterTurn(), context());

    assertThat(outcome).isEqualTo(TaskOutcome.done());
    assertThat(ended).containsExactly(new AgentId(new UUID(0, 9)));
  }

  @Test
  void each_kind_of_work_is_given_the_time_and_the_tries_it_needs() {
    var tasks = tasksOf(awaiting());
    var timing = Harnesses.QUICK;

    var infer = tasks.policyFor(new AgentTask.Perform(new AgentEffect.Infer(Stories.TURN)));
    assertThat(infer.maxAttempts()).isEqualTo(3);
    assertThat(infer.attemptTimeout()).isEqualTo(timing.attempt());

    var approve = tasks.policyFor(new AgentTask.Perform(Stories.APPROVE_READ));
    assertThat(approve.maxAttempts()).isEqualTo(3);
    assertThat(approve.attemptTimeout()).isEqualTo(timing.attempt());
    assertThat(approve.totalTimeout()).isEqualTo(timing.approvalPatience());

    for (var work :
        List.of(
            new AgentTask.DeliverOutcome(Stories.TURN),
            new AgentTask.RecordTurn(Stories.TURN),
            new AgentTask.TakeNext())) {
      assertThat(tasks.policyFor(work).totalTimeout()).isEqualTo(Duration.ofDays(365));
      assertThat(tasks.policyFor(work).maxAttempts()).isGreaterThan(10_000);
    }
  }

  @Test
  void a_row_that_is_given_up_on_is_logged_as_an_error_that_names_the_turn() {
    var tasks = tasksOf(AgentState.idle(Seq.NONE));
    var task = new AgentTask.RecordTurn(Stories.TURN);
    var logger = (Logger) LoggerFactory.getLogger(AgentTasks.class);
    var logged = new ListAppender<ILoggingEvent>();
    logged.start();
    logger.addAppender(logged);

    Optional<AgentCommand> command;
    try {
      command = tasks.onAbandoned(new AbandonedTask.Lost<>(task), context());
    } finally {
      logger.detachAppender(logged);
    }

    assertThat(command).isEmpty();
    assertThat(logged.list)
        .singleElement()
        .satisfies(event -> {
          assertThat(event.getLevel()).isEqualTo(Level.ERROR);
          assertThat(event.getFormattedMessage())
              .startsWith("clerk/00000000-0000-0000-0000-000000000009: ")
              .contains("gave up saving the row of turn 1");
        });
  }

  @Test
  void a_model_call_that_is_given_up_on_ends_the_turn() {
    var tasks = tasksOf(AgentState.idle(Seq.NONE));
    var infer = new AgentTask.Perform(new AgentEffect.Infer(Stories.TURN));

    var command = tasks.onAbandoned(new AbandonedTask.Lost<>(infer), context());

    assertThat(command).contains(gaveUp("The model gave no answer."));
  }

  private static AbandonedTask<AgentTask> lostCall() {
    return new AbandonedTask.Lost<>(
        new AgentTask.Perform(
            new AgentEffect.CallTool(
                Stories.TURN, Stories.REQUEST, Stories.PAY, ToolName.of("pay"), Stories.PAY_KEY)));
  }

  @Test
  void a_tool_call_that_is_given_up_on_after_its_result_was_saved_says_nothing() {
    var tasks = tasksOf(inferring());

    assertThat(tasks.onAbandoned(lostCall(), context())).isEmpty();
  }

  @Test
  void a_tool_call_that_is_given_up_on_while_it_is_due_is_failed() {
    var tasks =
        tasksOf(
            awaiting()
                .apply(
                    new AgentEvent.ToolApproved(
                        Seq.of(3),
                        Stories.TURN,
                        Stories.PAY,
                        Optional.empty(),
                        Stories.evidence(),
                        Stories.PAY_KEY)));

    assertThat(tasks.onAbandoned(lostCall(), context()))
        .contains(
            new AgentCommand.CompleteToolCall(
                Stories.TURN,
                Stories.REQUEST,
                Stories.PAY,
                new AgentCommand.ToolOutcome.Failed(
                    CallFailure.PAST_DEADLINE,
                    "Nobody knows whether this was done. It may have been. Check before trying it"
                        + " again.",
                    JsonNodeFactory.instance.objectNode())));
  }

  @Test
  void a_task_that_cannot_be_read_ends_a_turn_waiting_on_the_model() {
    var tasks = tasksOf(inferring());

    var command = tasks.onAbandoned(unreadable(), context());

    assertThat(command).contains(gaveUp("A task could not be read."));
  }

  @Nested
  @Tag("container")
  class With_an_outcome_owed {

    @Test
    void an_outcome_that_is_given_up_on_is_logged_as_an_error_and_stays_owed() {
      var agent = new AgentId(new UUID(0, 9));
      var owed =
          new Owed(new JdbcTemplate(Harnesses.dataSource()), Codecs.plain(Harnesses.freshType()));
      owed.add(
          agent, Stories.TURN, Ids.next(), new CallRecipient("desk", UUID.randomUUID()).stored());
      var tasks = tasksOf(AgentState.idle(Seq.NONE), nothing, owed);
      var task = new AgentTask.DeliverOutcome(Stories.TURN);
      var logger = (Logger) LoggerFactory.getLogger(AgentTasks.class);
      var logged = new ListAppender<ILoggingEvent>();
      logged.start();
      logger.addAppender(logged);

      Optional<AgentCommand> command;
      try {
        command = tasks.onAbandoned(new AbandonedTask.Lost<>(task), context());
      } finally {
        logger.detachAppender(logged);
      }

      assertThat(command).isEmpty();
      assertThat(logged.list)
          .singleElement()
          .satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getFormattedMessage())
                .contains("gave up delivering the outcome of a turn; its row is kept");
          });
      assertThat(owed.find(agent, Stories.TURN)).isPresent();
    }
  }

  /** An unreadable task may have been asking for an approval, so these look in the table. */
  @Nested
  @Tag("container")
  class With_calls_outstanding {

    private JdbcTemplate database() {
      return new JdbcTemplate(Harnesses.dataSource());
    }

    @Test
    void a_task_that_cannot_be_read_settles_the_only_call_outstanding() {
      var state =
          awaiting()
              .apply(
                  new AgentEvent.ToolDenied(
                      Seq.of(3),
                      Stories.TURN,
                      Stories.READ,
                      "no",
                      Optional.empty(),
                      Stories.evidence(),
                      Stories.READ_KEY));
      var tasks = tasksOf(state, database());

      var command = tasks.onAbandoned(unreadable(), context());

      assertThat(command)
          .contains(
              new AgentCommand.CompleteToolCall(
                  Stories.TURN,
                  Stories.REQUEST,
                  Stories.PAY,
                  new AgentCommand.ToolOutcome.Failed(
                      CallFailure.FAILED,
                      "Nobody knows whether this was done. It may have been. Check before trying"
                          + " it again.",
                      JsonNodeFactory.instance.objectNode())));
    }

    @Test
    void a_call_ended_because_its_task_cannot_be_read_is_told_to_be_over() {
      var state =
          awaiting()
              .apply(
                  new AgentEvent.ToolDenied(
                      Seq.of(3),
                      Stories.TURN,
                      Stories.READ,
                      "no",
                      Optional.empty(),
                      Stories.evidence(),
                      Stories.READ_KEY));
      List<TurnEvent> heard = new CopyOnWriteArrayList<>();
      try (var audience = new Audience(TYPE, List.of((_, event) -> heard.add(event)))) {
        audience.start();
        var tasks = tasksOf(state, database(), new Owed(nothing, Codecs.plain(TYPE)), audience);

        tasks.onAbandoned(unreadable(), context());

        await().atMost(Harnesses.LIMIT).until(() -> !heard.isEmpty());
      }
      assertThat(heard)
          .containsExactly(
              new TurnEvent.ToolCallCompleted(Stories.TURN, Stories.PAY, ToolName.of("pay"), true));
    }

    @Test
    void a_task_that_cannot_be_read_says_nothing_when_it_cannot_tell_which_call_it_was() {
      var tasks = tasksOf(awaiting(), database());

      assertThat(tasks.onAbandoned(unreadable(), context())).isEmpty();
    }
  }

  @Test
  void the_history_is_not_read_for_the_end_of_a_turn_nobody_hears() {
    var read = new AtomicInteger();
    List<TurnId> delivered = new ArrayList<>();
    var tasks =
        tasksOf(
            AgentState.idle(Seq.NONE),
            nothing,
            new Owed(nothing, Codecs.plain(TYPE)),
            new Audience(TYPE, List.of()),
            id -> {
              read.incrementAndGet();
              return List.of();
            },
            (id, turn) -> delivered.add(turn));

    tasks.perform(new AgentTask.DeliverOutcome(Stories.TURN), context());

    assertThat(read).hasValue(0);
    assertThat(delivered).containsExactly(Stories.TURN);
  }

  @Test
  void a_history_that_cannot_be_read_does_not_hold_up_the_delivery() {
    List<TurnId> delivered = new ArrayList<>();
    try (var audience = new Audience(TYPE, List.of((_, _) -> {}))) {
      var tasks =
          tasksOf(
              AgentState.idle(Seq.NONE),
              nothing,
              new Owed(nothing, Codecs.plain(TYPE)),
              audience,
              id -> {
                throw new IllegalStateException("cannot read");
              },
              (id, turn) -> delivered.add(turn));

      var outcome = tasks.perform(new AgentTask.DeliverOutcome(Stories.TURN), context());

      assertThat(outcome).isEqualTo(TaskOutcome.done());
    }
    assertThat(delivered).containsExactly(Stories.TURN);
  }

  private static AgentCommand gaveUp(String reason) {
    return new AgentCommand.CompleteInference(
        Stories.TURN,
        new AgentCommand.InferenceOutcome.Failed(
            new Failure.Unknown(reason), Usage.unreported(), Optional.empty()));
  }

  private static AbandonedTask<AgentTask> unreadable() {
    return new AbandonedTask.Unreadable<>(new byte[0], new IllegalStateException());
  }
}
