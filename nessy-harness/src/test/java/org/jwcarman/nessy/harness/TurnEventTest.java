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
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.Fingerprint;
import org.jwcarman.nessy.api.Trajectory;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.TurnOutcome;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.ToolName;
import tools.jackson.databind.json.JsonMapper;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class TurnEventTest {

  private static final TurnId TURN = TurnId.of(1);

  private static final CallId CALL = CallId.of("a");
  private static final ToolName PAY = ToolName.of("pay");

  private static final Trajectory TWO_ROUNDS =
      new Trajectory(
          List.of(
              new Trajectory.Round(
                  List.of(
                      new Trajectory.Call(PAY, Trajectory.CallOutcome.SUCCESS),
                      new Trajectory.Call(PAY, Trajectory.CallOutcome.DENIED))),
              new Trajectory.Round(
                  List.of(new Trajectory.Call(PAY, Trajectory.CallOutcome.FAILED)))),
          TurnOutcome.ANSWERED,
          new Fingerprint((short) 1, "ab".repeat(32)));

  /** A mapper that has been told nothing, as an application's may be. */
  private final JsonMapper mapper = JsonMapper.builder().build();

  private static final List<TurnEvent> EVERY_KIND =
      List.of(
          new TurnEvent.TurnStarted(TURN),
          new TurnEvent.ModelCalled(TURN),
          new TurnEvent.TextDelta(TURN, "text"),
          new TurnEvent.ThinkingDelta(TURN, "thought"),
          new TurnEvent.ToolCallRequested(TURN, CALL, PAY),
          new TurnEvent.ApprovalRequested(TURN, CALL, PAY),
          new TurnEvent.ToolCallCompleted(TURN, CALL, PAY, false),
          new TurnEvent.ToolCallCompleted(TURN, CALL, PAY, true),
          new TurnEvent.SubagentEvent(
              TURN,
              CALL,
              new TurnEvent.SubagentEvent(
                  TURN, CALL, new TurnEvent.ToolCallCompleted(TURN, CALL, PAY, false))),
          new TurnEvent.TurnEnded(TURN, TWO_ROUNDS),
          new TurnEvent.SubagentEvent(TURN, CALL, new TurnEvent.TurnEnded(TURN, TWO_ROUNDS)));

  @Test
  void no_event_but_a_delta_carries_content() {
    var others =
        Stream.of(TurnEvent.class.getPermittedSubclasses())
            .filter(kind -> !kind.getSimpleName().endsWith("Delta"))
            .flatMap(kind -> Stream.of(kind.getRecordComponents()))
            .<Class<?>>map(RecordComponent::getType)
            .toList();

    assertThat(others)
        .isNotEmpty()
        .isSubsetOf(
            TurnId.class,
            CallId.class,
            ToolName.class,
            boolean.class,
            TurnEvent.class,
            Trajectory.class);
  }

  @Test
  void every_kind_names_its_turn_first_and_writes_it() {
    assertThat(TurnEvent.class.getPermittedSubclasses())
        .isNotEmpty()
        .allMatch(kind -> kind.getRecordComponents()[0].getName().equals("turnId"));
    for (TurnEvent event : EVERY_KIND) {
      assertThat(mapper.valueToTree(event).path("turnId").asLong()).isEqualTo(1);
    }
  }

  @Test
  void every_kind_reads_back_equal() {
    assertThat(EVERY_KIND).isNotEmpty();
    for (TurnEvent event : EVERY_KIND) {
      var json = mapper.writeValueAsString(event);
      assertThat(mapper.readValue(json, TurnEvent.class)).as(json).isEqualTo(event);
    }
  }

  @Test
  void the_kind_is_written_as_a_fixed_name_and_never_as_a_class() {
    var names =
        Stream.concat(EVERY_KIND.stream(), Stream.empty())
            .map(event -> mapper.valueToTree(event).path("type").asString())
            .distinct()
            .toList();

    assertThat(names)
        .containsExactly(
            "turn-started",
            "model-called",
            "text-delta",
            "thinking-delta",
            "tool-call-requested",
            "approval-requested",
            "tool-call-completed",
            "subagent-event",
            "turn-ended");
    for (TurnEvent event : EVERY_KIND) {
      assertThat(mapper.writeValueAsString(event)).doesNotContain("org.jwcarman");
    }
  }
}
