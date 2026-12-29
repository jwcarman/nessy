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

import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.InferenceResult.Failure.Kind;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class JsonTest {

  private static final List<Turn> TURNS =
      List.of(
          Samples.everything(
              new Turn.Result.Answered(
                  List.of(
                      new Block.VendorData("some-vendor", "secret"),
                      new Block.Commentary("So."),
                      new Block.Text("done")))),
          Samples.everything(new Turn.Result.Failed()),
          Samples.everything(new Turn.Result.Refused()));

  private static final List<InferenceResult> RESULTS =
      List.of(
          Samples.answer("done"),
          Samples.calls(Samples.READ, Samples.PAY),
          Samples.truncated(),
          Samples.refusal(),
          Samples.failure(Kind.TRANSIENT));

  private static final List<ApprovalResult> APPROVALS =
      List.of(ApprovalResult.approvedBy("dana"), ApprovalResult.denied("too much"));

  private static final List<AgentState> STATES =
      List.of(
          new AgentState.Idle(TURNS, 3, 1),
          new AgentState.Thinking(TURNS, 4, 0, Samples.everything(null), 2),
          new AgentState.Acting(
              TURNS,
              5,
              0,
              Samples.everything(null),
              List.of(new Block.Commentary("Paying."), Samples.READ, Samples.PAY),
              List.of(
                  new Action(Samples.FIRST, Samples.READ, new Action.Progress.Asked()),
                  new Action(Samples.SECOND, Samples.PAY, new Action.Progress.Running()),
                  new Action(Samples.key(3), Samples.PAY, new Action.Progress.Lost()),
                  new Action(
                      Samples.key(4),
                      Samples.PAY,
                      new Action.Progress.Over(ToolResult.of(Samples.PAY, "paid"))))));

  private static final List<AgentEvent> EVENTS = events();

  private static final List<AgentCommand> COMMANDS = commands();

  private static final List<AgentTask> TASKS = tasks();

  private static List<AgentEvent> events() {
    List<AgentEvent> events = new ArrayList<>();
    events.add(new AgentEvent.Began(Samples.INPUT));
    for (InferenceResult result : RESULTS) {
      events.add(new AgentEvent.ModelHeard(1, result, List.of(Samples.FIRST, Samples.SECOND)));
    }
    for (ApprovalResult approval : APPROVALS) {
      events.add(new AgentEvent.Decided(Samples.FIRST, approval));
    }
    events.add(new AgentEvent.Finished(Samples.FIRST, ToolResult.of(Samples.READ, "10")));
    events.add(new AgentEvent.CallLost(Samples.FIRST));
    events.add(new AgentEvent.TurnFailed("stopped"));
    return events;
  }

  private static List<AgentCommand> commands() {
    List<AgentCommand> commands = new ArrayList<>();
    commands.add(new AgentCommand.Begin(Samples.INPUT));
    for (InferenceResult result : RESULTS) {
      commands.add(new AgentCommand.HearModel(1, result, List.of(Samples.FIRST)));
    }
    commands.add(new AgentCommand.GiveUpOnModel(1, "no answer"));
    for (ApprovalResult approval : APPROVALS) {
      commands.add(new AgentCommand.Decide(Samples.FIRST, approval));
    }
    commands.add(new AgentCommand.Finish(Samples.FIRST, ToolResult.of(Samples.READ, "10")));
    commands.add(new AgentCommand.Lose(Samples.FIRST));
    commands.add(new AgentCommand.Abort("unreadable"));
    return commands;
  }

  private static List<AgentTask> tasks() {
    List<AgentTask> tasks = new ArrayList<>();
    tasks.add(new AgentTask.AskModel(1));
    tasks.add(new AgentTask.SeekApproval(Samples.FIRST, Samples.READ));
    tasks.add(new AgentTask.CallTool(Samples.FIRST, Samples.READ));
    for (Turn turn : TURNS) {
      tasks.add(new AgentTask.ReportTurn(turn));
    }
    tasks.add(new AgentTask.TakeNext());
    return tasks;
  }

  private static <T> void assertReadsBack(Class<T> type, List<T> samples) {
    var codec = Json.CODECS.create(type);
    assertThat(samples).isNotEmpty();
    for (T sample : samples) {
      assertThat(codec.decode(codec.encode(sample))).isEqualTo(sample);
    }
  }

  @Test
  void every_state_reads_back_as_it_was() {
    assertReadsBack(AgentState.class, STATES);
  }

  @Test
  void every_event_reads_back_as_it_was() {
    assertReadsBack(AgentEvent.class, EVENTS);
  }

  @Test
  void every_command_reads_back_as_it_was() {
    assertReadsBack(AgentCommand.class, COMMANDS);
  }

  @Test
  void every_task_reads_back_as_it_was() {
    assertReadsBack(AgentTask.class, TASKS);
  }

  @Test
  void the_samples_leave_no_kind_out() {
    Set<Class<?>> sampled = new HashSet<>();
    note(List.of(STATES, EVENTS, COMMANDS, TASKS), sampled);
    var roots =
        List.of(
            AgentState.class,
            AgentEvent.class,
            AgentCommand.class,
            AgentTask.class,
            Action.Progress.class,
            ApprovalResult.class,
            Block.class,
            InferenceResult.class,
            Turn.Result.class);
    Set<Class<?>> kinds = new HashSet<>();
    roots.forEach(root -> leaves(root, kinds));

    assertThat(kinds).isNotEmpty();
    assertThat(sampled).containsAll(kinds);
  }

  private static void leaves(Class<?> type, Set<Class<?>> found) {
    if (!type.isSealed()) {
      found.add(type);
      return;
    }
    for (Class<?> permitted : type.getPermittedSubclasses()) {
      leaves(permitted, found);
    }
  }

  private static void note(Object value, Set<Class<?>> seen) {
    switch (value) {
      case List<?> list -> list.forEach(it -> note(it, seen));
      case Optional<?> optional -> optional.ifPresent(it -> note(it, seen));
      case Record it -> {
        seen.add(it.getClass());
        for (RecordComponent component : it.getClass().getRecordComponents()) {
          note(read(component, it), seen);
        }
      }
      default -> {}
    }
  }

  private static Object read(RecordComponent component, Record record) {
    try {
      var accessor = component.getAccessor();
      accessor.setAccessible(true);
      Object value = accessor.invoke(record);
      return value == null ? "" : value;
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }
}
