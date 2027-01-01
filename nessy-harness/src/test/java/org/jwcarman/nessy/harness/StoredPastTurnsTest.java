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

import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Turn;
import org.springframework.jdbc.core.JdbcTemplate;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class StoredPastTurnsTest {

  /** Counts the statements run through it. */
  private static final class CountingJdbcTemplate extends JdbcTemplate {

    private final AtomicInteger statements = new AtomicInteger();

    CountingJdbcTemplate() {
      super(Harnesses.dataSource());
    }

    @Override
    protected void applyStatementSettings(Statement statement) throws SQLException {
      statements.incrementAndGet();
      super.applyStatementSettings(statement);
    }
  }

  private final AgentId agent = AgentId.random();
  private final AgentType type = Harnesses.freshType();
  private final CountingJdbcTemplate jdbc = new CountingJdbcTemplate();
  private final Contents contents = new Contents(jdbc, type, Harnesses.transactions());
  private final Transcript transcript = new Transcript(contents);

  private PayloadRef stored(String text) {
    return contents.put(agent, List.of(new Block.Text(text)));
  }

  private AgentEvent started(long turn, PayloadRef input) {
    return new AgentEvent.TurnStarted(
        Seq.of(turn), TurnId.of(turn), input, "String", Instant.EPOCH, Instant.EPOCH);
  }

  private AgentEvent answered(long turn, PayloadRef answer) {
    return new AgentEvent.InferenceAnswered(
        Seq.of(turn + 1), TurnId.of(turn), answer, false, Usage.unreported(), noManifest());
  }

  private static Optional<InferenceRequestManifest> noManifest() {
    return Optional.empty();
  }

  /** Turn 1 was answered, turn 3 refused, turn 5 answered and turn 7 is under way. */
  private StoredPastTurns pastOfFourTurns(PayloadRef firstInput) {
    var events =
        List.of(
            started(1, firstInput),
            answered(1, stored("one done")),
            started(3, stored("three")),
            new AgentEvent.InferenceRefused(
                Seq.of(4), TurnId.of(3), "unsafe", Usage.unreported(), noManifest()),
            started(5, stored("five")),
            answered(5, stored("five done")),
            started(7, stored("seven")));
    return new StoredPastTurns(type, agent, TurnEvents.split(events), transcript);
  }

  private StoredPastTurns pastOfFourTurns() {
    return pastOfFourTurns(stored("one"));
  }

  private static Turn answeredTurn(String input) {
    return Turn.of(input).ended(new Turn.Result.Answered(List.of(new Block.Text(input + " done"))));
  }

  private static List<TurnId> ids(List<PastTurn> turns) {
    return turns.stream().map(PastTurn::id).toList();
  }

  @Nested
  class The_past {

    @Test
    void says_whose_it_is() {
      var past = pastOfFourTurns();

      assertThat(past.agentType()).isEqualTo(type);
      assertThat(past.agentId()).isEqualTo(agent);
    }

    @Test
    void holds_no_refused_turn_and_not_the_one_under_way() {
      assertThat(ids(pastOfFourTurns().turns())).containsExactly(TurnId.of(1), TurnId.of(5));
    }

    @Test
    void gives_as_many_of_the_last_turns_as_there_are() {
      var past = pastOfFourTurns();

      assertThat(ids(past.last(3))).containsExactly(TurnId.of(1), TurnId.of(5));
      assertThat(ids(past.last(1))).containsExactly(TurnId.of(5));
      assertThat(past.last(0)).isEmpty();
    }
  }

  @Nested
  class A_past_turn {

    @Test
    void reads_only_its_own_content_and_only_when_asked() {
      // Nothing is behind the first turn's input, so reading that turn would fail.
      var past = pastOfFourTurns(PayloadRef.of("00"));
      jdbc.statements.set(0);

      var last = past.turns().getLast();
      last.tokens();

      assertThat(jdbc.statements).hasValue(0);
      assertThat(last.turn()).isEqualTo(answeredTurn("five"));
      assertThat(jdbc.statements).hasValue(1);
    }

    @Test
    void shown_differently_keeps_its_id_and_size_and_gives_the_other_turn() {
      var turn = pastOfFourTurns().turns().getFirst();
      var other = answeredTurn("in short");

      var shown = turn.showing(other);

      assertThat(shown.id()).isEqualTo(turn.id());
      assertThat(shown.tokens()).isEqualTo(turn.tokens());
      assertThat(shown.turn()).isEqualTo(other);
    }

    @Test
    void cannot_be_shown_as_a_turn_that_is_not_over() {
      var turn = pastOfFourTurns().turns().getFirst();
      var underWay = Turn.of("still going");

      assertThatThrownBy(() -> turn.showing(underWay)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void cannot_be_shown_as_a_refused_turn() {
      var turn = pastOfFourTurns().turns().getFirst();
      var refused = Turn.of("no").ended(new Turn.Result.Refused());

      assertThatThrownBy(() -> turn.showing(refused)).isInstanceOf(IllegalArgumentException.class);
    }
  }
}
