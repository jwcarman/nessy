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
import static org.jwcarman.nessy.harness.Stories.TURN;
import static org.jwcarman.nessy.harness.Stories.USAGE;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.core.TurnTally;
import org.jwcarman.nessy.inference.Failure;
import org.jwcarman.varve.Block;
import org.springframework.jdbc.core.JdbcTemplate;

/** What a turn that is over came to, as it is delivered. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class StoredAnswerTest {

  private final AgentId agent = AgentId.random();
  private final Contents contents =
      new Contents(
          new JdbcTemplate(Harnesses.dataSource()),
          Codecs.plain(Harnesses.freshType()),
          Harnesses.transactions());

  private StoredAnswer of(List<AgentEvent> events) {
    return StoredAnswer.of(agent, TURN, events, contents);
  }

  private PayloadRef stored(Block.AnswerContent... content) {
    return contents.put(agent, List.of(content));
  }

  private static List<AgentEvent> ending(AgentEvent ending) {
    return List.of(Stories.started(), ending);
  }

  private static AgentEvent answered(PayloadRef answer, boolean truncated) {
    return new AgentEvent.InferenceAnswered(
        Seq.of(2), TURN, answer, truncated, USAGE, Optional.empty());
  }

  private static void assertStored(
      StoredAnswer stored, List<AgentEvent> events, StoredAnswer.Kind kind, String body) {
    assertThat(stored.kind()).isEqualTo(kind);
    assertThat(stored.body()).isEqualTo(body);
    assertThat(stored.stats()).isEqualTo(TurnTally.of(events, TURN));
  }

  @Nested
  class A_turn_that_ends_with {

    @Test
    void an_answer_of_two_texts_joins_them_and_leaves_out_the_commentary() {
      var events =
          ending(
              answered(
                  stored(new Block.Text("one "), new Block.Commentary("hm"), new Block.Text("two")),
                  false));

      assertStored(of(events), events, StoredAnswer.Kind.ANSWERED, "one two");
    }

    @Test
    void a_truncated_answer_has_failed() {
      var events = ending(answered(stored(new Block.Text("one")), true));

      assertStored(of(events), events, StoredAnswer.Kind.FAILED, "the answer was cut off");
    }

    @Test
    void a_refusal_is_refused_with_its_category() {
      var events =
          ending(
              new AgentEvent.InferenceRefused(Seq.of(2), TURN, "unsafe", USAGE, Optional.empty()));

      assertStored(of(events), events, StoredAnswer.Kind.REFUSED, "unsafe");
    }

    @Test
    void a_failed_inference_has_failed_with_its_reason() {
      var events =
          ending(
              new AgentEvent.InferenceFailed(
                  Seq.of(2),
                  TURN,
                  new Failure.Permanent("no such model"),
                  USAGE,
                  Optional.empty()));

      assertStored(of(events), events, StoredAnswer.Kind.FAILED, "no such model");
    }

    @Test
    void being_stopped_has_failed_with_the_reason() {
      var events = ending(new AgentEvent.TurnStopped(Seq.of(2), TURN, "enough"));

      assertStored(of(events), events, StoredAnswer.Kind.FAILED, "enough");
    }
  }

  @Test
  void the_events_of_a_later_turn_do_not_change_an_earlier_turns_answer() {
    var first = ending(answered(stored(new Block.Text("first")), false));
    var events = new ArrayList<>(first);
    var later = TurnId.of(3);
    events.add(
        new AgentEvent.TurnStarted(
            Seq.of(3), later, Stories.INPUT, "note", Stories.NOW, Stories.NOW));
    events.add(
        new AgentEvent.InferenceAnswered(
            Seq.of(4), later, stored(new Block.Text("later")), false, USAGE, Optional.empty()));

    assertStored(of(events), first, StoredAnswer.Kind.ANSWERED, "first");
  }
}
