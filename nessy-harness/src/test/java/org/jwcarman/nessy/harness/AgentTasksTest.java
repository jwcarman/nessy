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

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.jwcarman.pawl.TaskContext;
import org.jwcarman.pawl.TaskOutcome;
import org.jwcarman.varve.Turn;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AgentTasksTest {

  private final AtomicInteger asked = new AtomicInteger();

  private AgentTasks tasksOf(AgentState state) {
    var config = new TellHarnessConfig<String>();
    config.tools(
        Harnesses.echo("pay"),
        request -> {
          asked.incrementAndGet();
          return Awaited.ready(ApprovalResult.approved());
        });
    return new AgentTasks(
        new AgentType("clerk"),
        config,
        Bindings.of(config.tools),
        Harnesses.QUICK,
        id -> state,
        id -> {});
  }

  private static TaskContext context() {
    return new TaskContext(new UUID(0, 9).toString(), "task", 1, Instant.MAX);
  }

  @Test
  void an_approver_is_not_asked_about_a_call_already_decided() {
    var tasks =
        tasksOf(
            new AgentState.Acting(
                List.of(),
                1,
                0,
                Turn.of(Samples.INPUT),
                List.of(Samples.PAY),
                List.of(new Action(Samples.SECOND, Samples.PAY, new Action.Progress.Running()))));

    var outcome = tasks.perform(new AgentTask.SeekApproval(Samples.SECOND, Samples.PAY), context());

    assertThat(outcome).isEqualTo(TaskOutcome.done());
    assertThat(asked).hasValue(0);
  }
}
