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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.CallFailure;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.backend.event.ActionRequest;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;
import org.springframework.jdbc.core.JdbcTemplate;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class TranscriptTest {

  private final AgentId agent = AgentId.random();
  private final Contents contents =
      new Contents(
          new JdbcTemplate(Harnesses.dataSource()),
          Codecs.plain(Harnesses.freshType()),
          Harnesses.transactions());
  private final Transcript transcript = new Transcript(contents);

  private PayloadRef stored(Block... blocks) {
    return contents.put(agent, List.of(blocks));
  }

  private AgentEvent started(long seq, String input) {
    return new AgentEvent.TurnStarted(
        Seq.of(seq),
        TurnId.of(seq),
        stored(new Block.Text(input)),
        "String",
        Instant.EPOCH,
        Instant.EPOCH);
  }

  @Nested
  class Content {

    @Test
    void is_stored_once_and_read_back_as_it_was() {
      List<Block> blocks =
          List.of(
              new Block.Text("text"),
              new Block.Commentary("Let me look."),
              new Block.ToolCall("a", "read", "{}"),
              new Block.VendorData("some-vendor", "kept"),
              Block.Media.of("image/png", new byte[] {1, 2}).named("chart.png"));

      var ref = contents.put(agent, blocks);

      assertThat(contents.put(agent, blocks)).isEqualTo(ref);
      var other = contents.put(agent, List.of(new Block.Text("other")));
      assertThat(contents.get(agent, List.of(ref, other, ref)))
          .containsEntry(ref, blocks)
          .containsEntry(other, List.of(new Block.Text("other")))
          .hasSize(2);
    }

    @Test
    void that_is_missing_is_an_error() {
      var theirs = List.of(contents.put(AgentId.random(), List.of(new Block.Text("theirs"))));

      assertThatThrownBy(() -> contents.get(agent, theirs))
          .isInstanceOf(IllegalStateException.class);
    }
  }

  @Nested
  class The_story {

    @Test
    void holds_a_result_for_every_call_in_the_order_the_model_asked() {
      var first = new Block.ToolCall("a", "read", "{}");
      var second = new Block.ToolCall("b", "pay", "{}");
      var third = new Block.ToolCall("c", "look", "{}");
      var fourth = new Block.ToolCall("d", "wait", "{}");
      var events =
          List.of(
              started(1, "one"),
              new AgentEvent.ActionsRequested(
                  Seq.of(2),
                  TurnId.of(1),
                  stored(first, second, third, fourth),
                  List.<ActionRequest>of(),
                  null,
                  Optional.empty()),
              new AgentEvent.ToolFailed(
                  Seq.of(3),
                  TurnId.of(1),
                  CallId.of("c"),
                  CallFailure.FAILED,
                  "broke",
                  Stories.evidence(),
                  Stories.PAY_KEY),
              new AgentEvent.ToolDenied(
                  Seq.of(4),
                  TurnId.of(1),
                  CallId.of("b"),
                  "too much",
                  Optional.empty(),
                  Stories.evidence(),
                  Stories.PAY_KEY),
              new AgentEvent.ToolSucceeded(
                  Seq.of(5),
                  TurnId.of(1),
                  CallId.of("a"),
                  stored(new Block.Text("found")),
                  "found",
                  Stories.READ_KEY),
              new AgentEvent.TurnStopped(Seq.of(6), TurnId.of(1), "enough"),
              started(7, "two"));

      var read = transcript.read(agent, TurnEvents.split(events));

      var exchange =
          new Exchange(
              List.of(first, second, third, fourth),
              List.of(
                  ToolResult.of(first, "found"),
                  ToolResult.failed(second, "Not done: too much"),
                  ToolResult.failed(third, "broke"),
                  ToolResult.failed(fourth, "The turn was stopped before this call had a result.")),
              List.of());
      var stopped = Turn.of("one").with(exchange).ended(new Turn.Result.Failed());
      assertThat(read)
          .containsExactly(entry(TurnId.of(1), stopped), entry(TurnId.of(7), Turn.of("two")));
      assertThat(transcript.turn(agent, TurnId.of(1), events)).isEqualTo(read.get(TurnId.of(1)));
    }

    @Test
    void reads_the_turns_asked_for_and_leaves_one_under_way_without_a_result() {
      var events =
          List.of(
              started(1, "one"),
              new AgentEvent.InferenceAnswered(
                  Seq.of(2),
                  TurnId.of(1),
                  stored(new Block.Text("done")),
                  false,
                  null,
                  Optional.empty()),
              started(3, "two"),
              new AgentEvent.InferenceRefused(
                  Seq.of(4), TurnId.of(3), "unsafe", null, Optional.empty()),
              started(5, "three"));

      var turns = TurnEvents.split(events);

      assertThat(transcript.read(agent, List.of(turns.getFirst(), turns.getLast())))
          .containsOnly(
              entry(
                  TurnId.of(1),
                  Turn.of("one").ended(new Turn.Result.Answered(List.of(new Block.Text("done"))))),
              entry(TurnId.of(5), Turn.of("three")));
    }
  }
}
