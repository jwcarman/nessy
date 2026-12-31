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

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.CallFailure;
import org.jwcarman.nessy.api.FailureKind;
import org.jwcarman.nessy.api.Narrated;
import org.jwcarman.nessy.api.Narration;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.Tokens;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.odyssey.core.TtlPolicy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@DisplayName("Narrating to an agent's stream")
class OdysseyNarratorTest {

  private static final AgentType CHAT = new AgentType("chat");
  private static final AgentId ONE = new AgentId(UUID.randomUUID());
  private static final IdempotencyKey KEY =
      IdempotencyKey.of(UUID.fromString("01999999-0000-7000-8000-000000000001"));
  private static final TtlPolicy A_DAY =
      new TtlPolicy(Duration.ofDays(1), Duration.ofDays(1), Duration.ofHours(1));

  private static final List<Narration> EVERY_KIND =
      List.of(
          new Narration.TurnStarted(new TurnId(1), "Question", Instant.EPOCH),
          new Narration.Thinking(),
          new Narration.Answered(new TurnId(1), false, Usage.unreported()),
          new Narration.TurnStopped(new TurnId(1), "too many calls"),
          new Narration.TurnFailed(
              new TurnId(1), FailureKind.PERMANENT, "the provider gave up", Usage.unreported()),
          new Narration.TurnRefused(new TurnId(1), "safety", Usage.unreported()),
          new Narration.InferenceRetried(
              new TurnId(1), FailureKind.TRANSIENT, "busy", Usage.unreported()),
          new Narration.Commentary("x"),
          new Narration.ActionsRequested(
              new TurnId(1),
              List.of(
                  new Narration.ActionsRequested.Call(
                      new CallId("c"), KEY, new ToolName("t"), "do t")),
              Usage.unreported()),
          new Narration.CallApproved(new CallId("c"), KEY, Optional.empty()),
          new Narration.CallDenied(new CallId("c"), KEY, "r", Optional.empty()),
          new Narration.CallFinished(new CallId("c"), KEY),
          new Narration.CallFailed(new CallId("c"), KEY, CallFailure.FAILED, "m"),
          new Narration.Terminated(),
          new Narration.ApprovalSought(new CallId("c"), "a"),
          new Narration.ApprovalDeferred(new CallId("c"), KEY, Instant.EPOCH),
          new Narration.CallDeferred(new CallId("c"), KEY, Instant.EPOCH),
          new Narration.ThinkingDelta("x"),
          new Narration.ContentDelta("x"));

  private final JsonMapper mapper = JsonMapper.builder().build();
  private final RecordingOdyssey odyssey = new RecordingOdyssey();
  private final OdysseyNarrator narrator = new OdysseyNarrator(new AgentStreams(odyssey, A_DAY));

  private RecordingOdyssey.Published only() {
    assertThat(odyssey.published).hasSize(1);
    return odyssey.published.getFirst();
  }

  @Test
  @DisplayName("the stream is the agent's: its type and its id, and it carries events")
  void an_event_lands_on_the_stream_named_for_the_agent() {
    narrator.on(Narrated.live(CHAT, ONE, new Narration.Thinking()));
    assertThat(only().stream()).isEqualTo("nessy/chat/" + ONE.value());
    assertThat(only().type()).isEqualTo(Narrated.class);
    assertThat(only().data()).isEqualTo(Narrated.live(CHAT, ONE, new Narration.Thinking()));
    assertThat(odyssey.lastTtl).isEqualTo(A_DAY);
  }

  @Test
  @DisplayName("a live signal is published under its kind, as it came, with no position")
  void a_delta_is_published_under_its_kind() {
    Narrated delta = Narrated.live(CHAT, ONE, new Narration.ContentDelta("hel"));
    narrator.on(delta);
    assertThat(only().eventName()).isEqualTo("content-delta");
    assertThat(only().data()).isSameAs(delta);
    assertThat(((Narrated) only().data()).position()).isEmpty();
  }

  @Test
  @DisplayName("a story event is published as it came, with its position")
  void a_story_event_is_published_with_its_position() {
    Narrated answered =
        Narrated.story(
            CHAT,
            ONE,
            new Narration.Answered(new TurnId(1), false, Usage.unreported()),
            Seq.of(7),
            Instant.EPOCH);
    narrator.on(answered);
    assertThat(only().eventName()).isEqualTo("answered");
    assertThat(only().data()).isSameAs(answered);
    assertThat(((Narrated) only().data()).position())
        .contains(new Narrated.Position(Seq.of(7), Instant.EPOCH));
  }

  @Test
  @DisplayName("on the wire the event is inside its envelope, and the position beside it")
  void the_json_of_a_story_event_holds_the_event_and_its_position() {
    JsonNode json = mapper.valueToTree(wrapped(new Narration.Terminated()));
    assertThat(json.path("agentType").path("value").asString()).isEqualTo("chat");
    assertThat(json.path("agentId").path("value").asString()).isEqualTo(ONE.value().toString());
    assertThat(json.path("event").path("type").asString()).isEqualTo("terminated");
    assertThat(json.path("position").path("seq").asLong()).isEqualTo(3);
    assertThat(json.path("position").path("at").asString()).isEqualTo("1970-01-01T00:00:00Z");
    assertThat(mapper.valueToTree(wrapped(new Narration.Thinking())).path("position").isNull())
        .isTrue();
  }

  @Test
  @DisplayName("every kind reads back as it was published, position or none")
  void every_kind_round_trips_as_narrated() {
    for (Narration event : EVERY_KIND) {
      Narrated narrated = wrapped(event);
      String json = mapper.writeValueAsString(narrated);
      assertThat(mapper.readValue(json, Narrated.class)).as(json).isEqualTo(narrated);
    }
  }

  @Test
  @DisplayName("what a model call cost and who decided read back too")
  void counted_usage_and_a_named_decider_round_trip() {
    Usage counted =
        new Usage("m", Tokens.of(1), Tokens.of(2), Tokens.none(), Tokens.none(), Tokens.of(5));
    for (Narration event :
        List.of(
            new Narration.Answered(new TurnId(1), true, counted),
            new Narration.CallApproved(new CallId("c"), KEY, Optional.of("ann")))) {
      Narrated narrated = wrapped(event);
      String json = mapper.writeValueAsString(narrated);
      assertThat(mapper.readValue(json, Narrated.class)).as(json).isEqualTo(narrated);
    }
  }

  @Test
  @DisplayName("a live signal reads back with no position when a mapper leaves empty values out")
  void a_missing_position_reads_back_as_none() {
    Narrated live = wrapped(new Narration.Thinking());
    JsonMapper sparse =
        JsonMapper.builder()
            .changeDefaultPropertyInclusion(
                include -> include.withValueInclusion(JsonInclude.Include.NON_ABSENT))
            .build();
    String json = sparse.writeValueAsString(live);
    assertThat(json).doesNotContain("position");
    assertThat(sparse.readValue(json, Narrated.class)).isEqualTo(live);
  }

  private static Narrated wrapped(Narration event) {
    return switch (event) {
      case Narration.Story story -> Narrated.story(CHAT, ONE, story, Seq.of(3), Instant.EPOCH);
      case Narration.Live live -> Narrated.live(CHAT, ONE, live);
    };
  }

  @Test
  @DisplayName("on the wire an event names its kind, and its ids are bare values")
  void the_json_of_an_event_carries_its_kind() {
    JsonNode json =
        mapper.valueToTree(new Narration.TurnStarted(new TurnId(7), "Question", Instant.EPOCH));
    assertThat(json.path("type").asString()).isEqualTo("turn-started");
    assertThat(json.path("turn").asLong()).isEqualTo(7);
    assertThat(json.path("label").asString()).isEqualTo("Question");
    assertThat(json.has("arrivedAt")).isTrue();
    assertThat(json.has("input"))
        .as("narration names what happened; it does not carry the words it happened to")
        .isFalse();
    JsonNode denied =
        mapper.valueToTree(new Narration.CallDenied(new CallId("c1"), KEY, "no", Optional.empty()));
    assertThat(denied.path("callId").asString()).isEqualTo("c1");
  }

  @Test
  @DisplayName("and every kind reads back as what it was, which is what resuming a stream needs")
  void every_kind_round_trips_through_json() {
    for (Narration event : EVERY_KIND) {
      String json = mapper.writeValueAsString(event);
      assertThat(mapper.readValue(json, Narration.class)).as(json).isEqualTo(event);
    }
  }

  @Test
  @DisplayName("the SSE event name and the kind in the JSON are one name")
  void the_wire_name_is_the_declared_kind() {
    for (Narration event : EVERY_KIND) {
      assertThat(OdysseyNarrator.nameOf(event))
          .isEqualTo(mapper.valueToTree(event).path("type").asString());
    }
    assertThat(EVERY_KIND.stream().map(OdysseyNarrator::nameOf)).doesNotHaveDuplicates();
  }
}
