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
package org.jwcarman.nessy.narration.odyssey;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Fingerprint;
import org.jwcarman.nessy.api.Trajectory;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.TurnOutcome;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.nessy.harness.TurnEvent;
import org.jwcarman.odyssey.core.TtlPolicy;
import tools.jackson.databind.json.JsonMapper;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class OdysseyTurnListenerTest {

  private static final TurnId TURN = TurnId.of(1);

  private static final AgentType CHAT = new AgentType("chat");
  private static final AgentId ONE = new AgentId(UUID.randomUUID());
  private static final TtlPolicy A_DAY =
      new TtlPolicy(Duration.ofDays(1), Duration.ofDays(1), Duration.ofHours(1));
  private static final CallId CALL = CallId.of("a");
  private static final ToolName PAY = ToolName.of("pay");

  private static final List<TurnEvent> EVERY_KIND =
      List.of(
          new TurnEvent.TurnStarted(TURN),
          new TurnEvent.ModelCalled(TURN),
          new TurnEvent.TextDelta(TURN, "x"),
          new TurnEvent.ThinkingDelta(TURN, "x"),
          new TurnEvent.ToolCallRequested(TURN, CALL, PAY),
          new TurnEvent.ApprovalRequested(TURN, CALL, PAY),
          new TurnEvent.ToolCallCompleted(TURN, CALL, PAY, false),
          new TurnEvent.SubagentEvent(TURN, CALL, new TurnEvent.TurnStarted(TURN)),
          new TurnEvent.TurnEnded(
              TURN,
              new Trajectory(
                  List.of(), TurnOutcome.ANSWERED, new Fingerprint((short) 1, "0".repeat(64)))));

  private final JsonMapper mapper = JsonMapper.builder().build();
  private final RecordingOdyssey odyssey = new RecordingOdyssey();
  private final OdysseyTurnListener listener =
      new OdysseyTurnListener(new AgentStreams(odyssey, A_DAY), CHAT);

  @Test
  void an_event_lands_on_the_stream_named_for_the_agent_under_its_kind() {
    var delta = new TurnEvent.TextDelta(TURN, "hel");

    listener.on(ONE, delta);

    assertThat(odyssey.published)
        .containsExactly(
            new RecordingOdyssey.Published(
                "nessy/chat/" + ONE.value(), TurnEvent.class, "text-delta", delta));
    assertThat(odyssey.lastTtl).isEqualTo(A_DAY);
  }

  @Test
  void the_name_in_the_stream_and_the_kind_in_the_json_are_one_name() {
    assertThat(EVERY_KIND).isNotEmpty();
    for (TurnEvent event : EVERY_KIND) {
      assertThat(OdysseyTurnListener.nameOf(event))
          .isEqualTo(mapper.valueToTree(event).path("type").asString());
    }
    assertThat(EVERY_KIND.stream().map(OdysseyTurnListener::nameOf)).doesNotHaveDuplicates();
  }

  @Test
  void every_kind_reads_back_as_it_was_published_which_resuming_a_stream_needs() {
    for (TurnEvent event : EVERY_KIND) {
      var json = mapper.writeValueAsString(event);
      assertThat(mapper.readValue(json, TurnEvent.class)).as(json).isEqualTo(event);
    }
  }
}
