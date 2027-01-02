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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.harness.RecordFamily.UnreadableRecord;
import org.jwcarman.nessy.harness.ReturnFact.CustomerVerified;
import org.jwcarman.nessy.harness.ReturnFact.OrderConfirmed;
import org.jwcarman.nessy.harness.ReturnFact.ReasonGiven;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class FactsTest {

  private static final ReturnFact DAMAGED = new ReasonGiven("damaged");
  private static final ReturnFact UNWANTED = new ReasonGiven("unwanted");
  private static final ReturnFact ORDER = new OrderConfirmed("A-1");
  private static final ReturnFact VERIFIED = new CustomerVerified();

  private static final TurnId TURN = TurnId.of(1);

  /** The events of that turn. */
  private static final FactLog.Span TURN_EVENTS = new FactLog.Span(Seq.of(1), Seq.of(2));

  private final JdbcTemplate operations = new JdbcTemplate(Harnesses.dataSource());
  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final Facts<ReturnFact> facts = factsOf(type);

  private Facts<ReturnFact> factsOf(AgentType of) {
    return new Facts<>(operations, Codecs.plain(of), RecordFamily.facts(ReturnFact.class));
  }

  private static Changes<ReturnFact> changes(Consumer<Changes<ReturnFact>> made) {
    var changes = new Changes<ReturnFact>(RecordFamily.facts(ReturnFact.class));
    made.accept(changes);
    return changes;
  }

  private void save(long at, Consumer<Changes<ReturnFact>> made) {
    Harnesses.transactions()
        .executeWithoutResult(status ->
            facts.save(agent, Seq.of(at), TURN, Optional.of(CallId.of("a")), changes(made)));
  }

  private int rows() {
    return JdbcClient.create(Harnesses.dataSource())
        .sql("SELECT count(*) FROM nessy_fact WHERE agent_id = ?")
        .param(agent.value())
        .query(Integer.class)
        .single();
  }

  @Nested
  class What_is_saved {

    @Test
    void is_read_back_in_order() {
      save(
          3,
          changes -> {
            changes.establish(ORDER);
            changes.establish(DAMAGED);
          });

      assertThat(facts.read(agent).knownNow()).containsExactly(ORDER, DAMAGED);
    }

    @Test
    void facts_of_one_event_are_read_in_the_order_they_were_established() {
      List<ReturnFact> established =
          IntStream.range(0, 200)
              .<ReturnFact>mapToObj(one -> new OrderConfirmed("A-" + one))
              .toList();

      save(3, changes -> established.forEach(changes::establish));

      assertThat(facts.read(agent).knownNow()).containsExactlyElementsOf(established);
    }

    @Test
    void facts_are_read_by_the_event_they_were_established_at_and_not_by_when_they_were_saved() {
      save(5, changes -> changes.establish(VERIFIED));
      save(3, changes -> changes.establish(ORDER));

      assertThat(facts.read(agent).knownNow()).containsExactly(ORDER, VERIFIED);
    }

    @Test
    void is_known_as_of_the_event_it_came_with() {
      save(3, changes -> changes.establish(ORDER));
      save(5, changes -> changes.establish(VERIFIED));

      var log = facts.read(agent);

      assertThat(log.known(Seq.of(2))).isEmpty();
      assertThat(log.known(Seq.of(3))).containsExactly(ORDER);
      assertThat(log.known(Seq.of(5))).containsExactly(ORDER, VERIFIED);
    }

    @Test
    void holds_the_record_name_the_turn_and_the_call() {
      var turn = TurnId.of(4);
      Harnesses.transactions()
          .executeWithoutResult(status -> {
            facts.save(
                agent,
                Seq.of(6),
                turn,
                Optional.of(CallId.of("call-9")),
                changes(changes -> changes.establish(ORDER)));
            facts.save(
                agent,
                Seq.of(7),
                turn,
                Optional.empty(),
                changes(changes -> changes.establish(DAMAGED)));
          });

      var saved =
          JdbcClient.create(Harnesses.dataSource())
              .sql(
                  "SELECT agent_type, body, turn, call_id, established_at"
                      + " FROM nessy_fact WHERE agent_id = ? ORDER BY id")
              .param(agent.value())
              .query((row, n) ->
                  List.of(
                      row.getString("agent_type"),
                      new String(row.getBytes("body"), UTF_8),
                      row.getLong("turn"),
                      String.valueOf(row.getString("call_id")),
                      row.getLong("established_at")))
              .list();

      assertThat(saved)
          .containsExactly(
              List.of(
                  type.value(),
                  "{\"type\":\"order-confirmed\",\"order\":\"A-1\"}",
                  4L,
                  "call-9",
                  6L),
              List.of(
                  type.value(),
                  "{\"type\":\"reason-given\",\"reason\":\"damaged\"}",
                  4L,
                  "null",
                  7L));
    }

    @Test
    void is_not_seen_by_another_agent_or_another_type() {
      save(3, changes -> changes.establish(ORDER));

      assertThat(facts.read(AgentId.random()).rows()).isEmpty();
      assertThat(factsOf(Harnesses.freshType()).read(agent).rows()).isEmpty();
    }

    @Test
    void is_gone_with_a_transaction_that_rolls_back() {
      save(3, changes -> changes.establish(ORDER));

      Harnesses.transactions()
          .executeWithoutResult(status -> {
            facts.save(
                agent,
                Seq.of(5),
                TURN,
                Optional.empty(),
                changes(changes -> {
                  changes.refute(ORDER);
                  changes.establish(DAMAGED);
                }));
            status.setRollbackOnly();
          });

      assertThat(facts.read(agent).knownNow()).containsExactly(ORDER);
      assertThat(rows()).isEqualTo(1);
    }
  }

  @Nested
  class Refuting {

    @Test
    void ends_the_fact_at_the_event_it_came_with() {
      save(
          3,
          changes -> {
            changes.establish(ORDER);
            changes.establish(DAMAGED);
          });
      save(5, changes -> changes.refute(ORDER));

      var log = facts.read(agent);

      assertThat(log.knownNow()).containsExactly(DAMAGED);
      assertThat(log.known(Seq.of(4))).containsExactly(ORDER, DAMAGED);
      assertThat(log.refuted(Seq.of(5), Seq.of(4), List.of(TURN_EVENTS))).containsExactly(ORDER);
    }

    @Test
    void what_is_not_known_saves_nothing() {
      save(3, changes -> changes.refute(ORDER));

      assertThat(rows()).isZero();
    }

    @Test
    void what_is_already_known_and_newest_saves_nothing() {
      save(3, changes -> changes.establish(ORDER));
      save(5, changes -> changes.establish(ORDER));

      assertThat(rows()).isEqualTo(1);
    }
  }

  @Nested
  class Refuting_a_fact_established_twice {

    @Test
    void ends_only_the_row_that_is_open() {
      save(3, changes -> changes.establish(ORDER));
      save(5, changes -> changes.refute(ORDER));
      save(7, changes -> changes.establish(ORDER));
      save(9, changes -> changes.refute(ORDER));

      assertThat(facts.read(agent).rows())
          .extracting(row -> row.refutedAt().orElseThrow())
          .containsExactly(Seq.of(5), Seq.of(9));
    }
  }

  @Nested
  class Changing_back {

    @Test
    void ends_the_old_row_and_adds_a_new_one() {
      save(3, changes -> changes.establish(DAMAGED));
      save(5, changes -> changes.establish(UNWANTED));
      save(7, changes -> changes.establish(DAMAGED));

      var log = facts.read(agent);

      assertThat(log.rows()).hasSize(3);
      assertThat(log.rows().getFirst().refutedAt()).contains(Seq.of(7));
      assertThat(log.knownNow()).containsExactly(UNWANTED, DAMAGED);
      assertThat(log.refuted(Seq.of(7), Seq.of(6), List.of(TURN_EVENTS))).isEmpty();
    }

    @Test
    void can_be_done_twice_over() {
      save(3, changes -> changes.establish(DAMAGED));
      save(5, changes -> changes.establish(UNWANTED));
      save(7, changes -> changes.establish(DAMAGED));
      save(9, changes -> changes.establish(UNWANTED));

      var log = facts.read(agent);

      assertThat(log.knownNow()).containsExactly(DAMAGED, UNWANTED);
      assertThat(log.rows()).hasSize(4);
    }
  }

  @Nested
  class Clearing {

    @Test
    void ends_every_fact_and_marks_the_refuted_ones_too() {
      save(3, changes -> changes.establish(ORDER));
      save(5, changes -> changes.refute(ORDER));
      save(6, changes -> changes.establish(DAMAGED));
      save(9, Changes::clear);

      var log = facts.read(agent);

      assertThat(log.knownNow()).isEmpty();
      assertThat(log.rows())
          .hasSize(2)
          .allSatisfy(row -> assertThat(row.clearedAt()).contains(Seq.of(9)));
    }

    @Test
    void forgets_what_was_refuted_when_nothing_is_known() {
      save(3, changes -> changes.establish(ORDER));
      save(5, changes -> changes.refute(ORDER));
      save(9, Changes::clear);

      var log = facts.read(agent);

      assertThat(log.refuted(Seq.of(8), Seq.of(4), List.of(TURN_EVENTS))).containsExactly(ORDER);
      assertThat(log.refuted(Seq.of(9), Seq.of(4), List.of(TURN_EVENTS))).isEmpty();
    }

    @Test
    void leaves_an_earlier_clear_as_it_was() {
      save(3, changes -> changes.establish(ORDER));
      save(5, Changes::clear);
      save(9, Changes::clear);

      assertThat(facts.read(agent).rows().getFirst().clearedAt()).contains(Seq.of(5));
    }

    @Test
    void keeps_what_is_established_after_it() {
      save(3, changes -> changes.establish(ORDER));
      save(
          9,
          changes -> {
            changes.clear();
            changes.establish(ORDER);
          });

      var log = facts.read(agent);

      assertThat(log.rows()).hasSize(2);
      assertThat(log.knownNow()).containsExactly(ORDER);
    }

    @Test
    void leaves_the_same_agent_id_of_another_type_alone() {
      var other = factsOf(Harnesses.freshType());
      Harnesses.transactions()
          .executeWithoutResult(status ->
              other.save(
                  agent,
                  Seq.of(3),
                  TURN,
                  Optional.empty(),
                  changes(changes -> changes.establish(ORDER))));
      save(5, changes -> changes.refute(ORDER));
      save(9, Changes::clear);

      var log = other.read(agent);

      assertThat(log.knownNow()).containsExactly(ORDER);
      assertThat(rows()).isEqualTo(1);
    }

    @Test
    void leaves_other_agents_alone() {
      var other = AgentId.random();
      Harnesses.transactions()
          .executeWithoutResult(status ->
              facts.save(
                  other,
                  Seq.of(3),
                  TURN,
                  Optional.empty(),
                  changes(changes -> changes.establish(ORDER))));
      save(9, Changes::clear);

      assertThat(facts.read(other).knownNow()).containsExactly(ORDER);
    }
  }

  @Nested
  class A_row_that_cannot_be_read {

    private void spoil() {
      JdbcClient.create(Harnesses.dataSource())
          .sql(
              "UPDATE nessy_fact SET body = convert_to('{\"type\":\"no-such-fact\"}', 'UTF8') WHERE agent_id = ?")
          .param(agent.value())
          .update();
    }

    @Test
    void is_an_error_to_change_facts_beside_while_it_is_open() {
      save(3, changes -> changes.establish(ORDER));
      spoil();
      var changes = changes(made -> made.establish(DAMAGED));

      assertThatThrownBy(() -> facts.save(agent, Seq.of(5), TURN, Optional.empty(), changes))
          .isInstanceOf(UnreadableRecord.class);
    }

    @Test
    void is_no_hindrance_to_saving_no_changes() {
      save(3, changes -> changes.establish(ORDER));
      spoil();

      save(5, changes -> {});

      assertThat(rows()).isEqualTo(1);
    }

    @Test
    void is_no_hindrance_once_it_is_cleared() {
      save(3, changes -> changes.establish(ORDER));
      spoil();
      save(
          5,
          changes -> {
            changes.clear();
            changes.establish(DAMAGED);
          });

      assertThat(facts.read(agent).knownNow()).containsExactly(DAMAGED);
    }
  }
}
