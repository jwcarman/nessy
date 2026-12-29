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
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.CallFailure;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.backend.effect.AgentEffect;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.core.AgentCommand;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.nessy.inference.Failure;
import org.jwcarman.pawl.AbandonedTask;
import org.jwcarman.pawl.TaskContext;
import org.jwcarman.pawl.TaskOutcome;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.node.JsonNodeFactory;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AgentTasksTest {

  private static final AgentType TYPE = new AgentType("clerk");

  private final AtomicInteger asked = new AtomicInteger();
  private final ScriptedModel model = new ScriptedModel(context -> Samples.answer("done"));

  /** Nothing is listening here, so anything that reaches for the database fails. */
  private final JdbcTemplate nothing =
      new JdbcTemplate(new DriverManagerDataSource("jdbc:postgresql://localhost:1/none", "x", "x"));

  private AgentTasks tasksOf(AgentState state) {
    var config = new TellHarnessConfig<String>().instructions("Hi.").inference(model, OPTIONS);
    config.tools(
        Harnesses.echo("pay"),
        request -> {
          asked.incrementAndGet();
          return Awaited.ready(ApprovalResult.approved());
        });
    return new AgentTasks(
        TYPE,
        config,
        Bindings.of(config.tools),
        Harnesses.QUICK,
        id -> state,
        id -> List.of(),
        new Contents(nothing, TYPE),
        new ApprovalTasks(nothing, TYPE),
        id -> {});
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
                        Stories.facts(),
                        Stories.READ_KEY)));

    var outcome = tasks.perform(new AgentTask.Perform(Stories.APPROVE_READ), context());

    assertThat(outcome).isEqualTo(TaskOutcome.done());
    assertThat(asked).hasValue(0);
  }

  @Test
  void a_model_call_that_is_given_up_on_ends_the_turn() {
    var tasks = tasksOf(AgentState.idle(Seq.NONE));
    var infer = new AgentTask.Perform(new AgentEffect.Infer(Stories.TURN));

    var command = tasks.onAbandoned(new AbandonedTask.Lost<>(infer), context());

    assertThat(command).contains(gaveUp("The model gave no answer."));
  }

  @Test
  void a_task_that_cannot_be_read_ends_a_turn_waiting_on_the_model() {
    var tasks = tasksOf(inferring());

    var command = tasks.onAbandoned(unreadable(), context());

    assertThat(command).contains(gaveUp("A task could not be read."));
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
                    Stories.facts(),
                    Stories.READ_KEY));
    var tasks = tasksOf(state);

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
  void a_task_that_cannot_be_read_says_nothing_when_it_cannot_tell_which_call_it_was() {
    var tasks = tasksOf(awaiting());

    assertThat(tasks.onAbandoned(unreadable(), context())).isEmpty();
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
