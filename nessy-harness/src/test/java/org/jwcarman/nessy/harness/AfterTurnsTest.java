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
import static org.jwcarman.nessy.harness.Stories.NOW;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.pawl.AbandonedTask;
import org.jwcarman.pawl.Decision;
import org.jwcarman.pawl.Recorded;
import org.jwcarman.pawl.TaskContext;
import org.jwcarman.pawl.TaskOutcome;
import org.jwcarman.pawl.TaskPolicy;
import org.jwcarman.varve.Section;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AfterTurnsTest {

  private static final AfterTurns RULES = new AfterTurns();

  private static final AfterTurns.State IDLE = new AfterTurns.State.Idle();
  private static final AfterTurns.State WORKING = new AfterTurns.State.Working(false);
  private static final AfterTurns.State WORKING_AND_MORE = new AfterTurns.State.Working(true);
  private static final AfterTurns.Command ENDED = new AfterTurns.Command.TurnEnded();
  private static final AfterTurns.Command FINISHED = new AfterTurns.Command.Finished();
  private static final AfterTurns.Task WORK = new AfterTurns.Task.Work();

  private static Decision<AfterTurns.Event, AfterTurns.Task> decided(
      AfterTurns.State state, AfterTurns.Command command) {
    return RULES.decide(state, command, NOW);
  }

  private static void moves(
      AfterTurns.State state,
      AfterTurns.Command command,
      AfterTurns.Event event,
      AfterTurns.State next,
      AfterTurns.Task... tasks) {
    var decision = decided(state, command);

    assertThat(decision.events()).containsExactly(event);
    assertThat(decision.tasks()).extracting(Decision.Planned::task).containsExactly(tasks);
    assertThat(AfterTurns.apply(state, event)).isEqualTo(next);
  }

  @Test
  void starts_idle() {
    assertThat(AfterTurns.initial("agent")).isEqualTo(IDLE);
  }

  @Test
  void a_turn_that_ends_while_idle_begins_the_work() {
    moves(IDLE, ENDED, new AfterTurns.Event.Began(), WORKING, WORK);
  }

  @Test
  void a_turn_that_ends_during_the_work_is_noted() {
    moves(WORKING, ENDED, new AfterTurns.Event.AnotherEnded(), WORKING_AND_MORE);
  }

  @Test
  void a_second_turn_that_ends_during_the_work_changes_nothing() {
    assertThat(decided(WORKING_AND_MORE, ENDED).ignored()).isTrue();
  }

  @Test
  void work_that_finishes_after_a_turn_ended_begins_again() {
    moves(WORKING_AND_MORE, FINISHED, new AfterTurns.Event.Began(), WORKING, WORK);
  }

  @Test
  void work_that_finishes_with_nothing_more_to_do_stops() {
    moves(WORKING, FINISHED, new AfterTurns.Event.Stopped(), IDLE);
  }

  @Test
  void news_of_finished_work_while_idle_changes_nothing() {
    assertThat(decided(IDLE, FINISHED).ignored()).isTrue();
  }

  @Nested
  class Its_work {

    private final List<TurnId> given = new ArrayList<>();

    /** Nothing is listening here, so anything that reaches for the database fails. */
    private final JdbcTemplate nothing =
        new JdbcTemplate(
            new DriverManagerDataSource("jdbc:postgresql://localhost:1/none", "x", "x"));

    private final AfterTurnWork work;

    Its_work() {
      var type = new AgentType("clerk");
      SummariesContributor summaries =
          new SummariesContributor() {
            @Override
            public List<Section> summaries(PastTurns past) {
              return List.of();
            }

            @Override
            public void afterTurn(PastTurns past) {
              past.turns().forEach(turn -> given.add(turn.id()));
            }
          };
      var events =
          List.of(
              new Recorded<AgentEvent>(1, Instant.EPOCH, Stories.started()),
              new Recorded<AgentEvent>(
                  2,
                  Instant.EPOCH,
                  new AgentEvent.InferenceAnswered(
                      Seq.of(2),
                      Stories.TURN,
                      Stories.ANSWER,
                      false,
                      Stories.USAGE,
                      Optional.empty())),
              new Recorded<AgentEvent>(3, Instant.EPOCH, new AgentEvent.Terminated(Seq.of(3))));
      var transactions =
          new TransactionTemplate(new DataSourceTransactionManager(nothing.getDataSource()));
      work =
          new AfterTurnWork(
              type,
              summaries,
              id -> events,
              new Transcript(new Contents(nothing, Codecs.plain(type), transactions)),
              Duration.ofSeconds(30));
    }

    private TaskContext context() {
      return new TaskContext(new UUID(0, 9).toString(), new UUID(0, 8).toString(), 1, Instant.MAX);
    }

    @Test
    void is_tried_once() {
      assertThat(work.policyFor(WORK)).isEqualTo(TaskPolicy.once(Duration.ofSeconds(30)));
    }

    @Test
    void is_still_done_after_the_last_turn_of_a_terminated_agent() {
      var outcome = work.perform(WORK, context());

      assertThat(outcome).isEqualTo(TaskOutcome.tell(FINISHED));
      assertThat(given).containsExactly(Stories.TURN);
    }

    @Test
    void that_is_given_up_on_is_over_all_the_same() {
      var command = work.onAbandoned(new AbandonedTask.Lost<>(WORK), context());

      assertThat(command).contains(FINISHED);
    }
  }
}
