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
import static org.jwcarman.nessy.harness.Stories.ANSWER;
import static org.jwcarman.nessy.harness.Stories.NOW;
import static org.jwcarman.nessy.harness.Stories.USAGE;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.mimeo.Mimeo;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.TurnPolicy;
import org.jwcarman.nessy.backend.effect.AgentEffect;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.core.AgentCommand;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.pawl.AbandonedTask;
import org.jwcarman.pawl.Pawl;
import org.jwcarman.pawl.Recorded;
import org.jwcarman.pawl.TaskContext;
import org.jwcarman.pawl.TaskHandler;
import org.jwcarman.pawl.TaskOutcome;
import org.jwcarman.pawl.TaskPolicy;
import org.jwcarman.pawl.postgres.PostgresBackend;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class PawlCoreOnPostgresTest {

  private static final Duration LIMIT = Duration.ofSeconds(20);
  private static final PayloadRef LATE = PayloadRef.of("late");

  /**
   * The first model call is slow. Its second attempt asks for two calls, both are denied, and the
   * model call after that is left waiting for a reply.
   */
  private static final class SlowFirstAttempt implements TaskHandler<AgentTask, AgentCommand> {
    final CountDownLatch answer = new CountDownLatch(1);
    final CompletableFuture<Thread> slow = new CompletableFuture<>();
    final CompletableFuture<String> secondCall = new CompletableFuture<>();
    private final AtomicInteger modelCalls = new AtomicInteger();

    @Override
    public TaskPolicy policyFor(AgentTask task) {
      return TaskPolicy.retrying(2).attemptTimeout(Duration.ofMillis(500));
    }

    @Override
    public TaskOutcome<AgentCommand> perform(AgentTask task, TaskContext context)
        throws InterruptedException {
      if (!(task instanceof AgentTask.Perform(var effect))) {
        return TaskOutcome.done();
      }
      return switch (effect) {
        case AgentEffect.Infer _ -> infer(context);
        case AgentEffect.Approve approve -> TaskOutcome.tell(Stories.deny(approve.callId()));
        case AgentEffect.CallTool _ -> TaskOutcome.done();
      };
    }

    private TaskOutcome<AgentCommand> infer(TaskContext context) throws InterruptedException {
      return switch (modelCalls.incrementAndGet()) {
        case 1 -> {
          slow.complete(Thread.currentThread());
          answer.await();
          yield TaskOutcome.tell(lateAnswer());
        }
        case 2 -> TaskOutcome.tell(Stories.askingForCalls());
        default -> {
          secondCall.complete(context.taskId());
          yield TaskOutcome.awaitReply();
        }
      };
    }

    @Override
    public Optional<AgentCommand> onAbandoned(
        AbandonedTask<AgentTask> abandoned, TaskContext context) {
      return Optional.empty();
    }
  }

  private static AgentCommand lateAnswer() {
    return Stories.heard(
        new AgentCommand.InferenceOutcome.Answered(LATE, false, USAGE, Optional.empty()));
  }

  private static HikariDataSource connect() {
    var database = Mimeo.newDatabase();
    var source = new HikariDataSource();
    source.setJdbcUrl(database.url());
    source.setUsername(database.username());
    source.setPassword(database.password());
    return source;
  }

  @Test
  void a_late_answer_to_a_turns_first_model_call_is_ignored_once_its_second_is_due()
      throws Exception {
    var handler = new SlowFirstAttempt();
    var id = "agent-" + UUID.randomUUID();
    try (var dataSource = connect();
        var pawl =
            Pawl.on(
                    new PostgresBackend(dataSource, new DataSourceTransactionManager(dataSource)),
                    StoredJson.CODECS)
                .pollEvery(Duration.ofMillis(50))) {
      var machine =
          pawl.stateMachine("agents")
              .states(AgentState.class, PawlCore::initial)
              .events(AgentEvent.class, PawlCore::apply)
              .tasks(AgentTask.class, handler)
              .decider(
                  new PawlCore(
                      TurnPolicy.unbounded(), List.of(Duration.ofMillis(10)), Reports.NONE))
              .build();
      pawl.start();
      machine.tell(id, Stories.start());
      var secondCall = handler.secondCall.get(LIMIT.toSeconds(), TimeUnit.SECONDS);
      var before = machine.state(id);
      // Nothing in the core tells this answer from one to the second call.
      assertThat(before.execute(lateAnswer(), TurnPolicy.unbounded(), NOW).events()).isNotEmpty();

      handler.answer.countDown();
      var slow = handler.slow.get();
      assertThat(slow.join(LIMIT)).isTrue();

      assertThat(machine.state(id)).isEqualTo(before).isInstanceOf(AgentState.Inferring.class);
      assertThat(machine.history(id))
          .extracting(Recorded::event)
          .<Class<?>>extracting(Object::getClass)
          .containsExactly(
              AgentEvent.TurnStarted.class,
              AgentEvent.ActionsRequested.class,
              AgentEvent.ToolDenied.class,
              AgentEvent.ToolDenied.class);

      machine.reply(id, secondCall, Stories.answering());
      await().atMost(LIMIT).until(() -> machine.state(id) instanceof AgentState.Idle);
      assertThat(machine.history(id))
          .extracting(Recorded::event)
          .last()
          .isInstanceOfSatisfying(
              AgentEvent.InferenceAnswered.class,
              answered -> assertThat(answered.answer()).isEqualTo(ANSWER));
    }
  }
}
