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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.pawl.AbandonedTask;
import org.jwcarman.pawl.Decision;
import org.jwcarman.pawl.TaskContext;
import org.slf4j.LoggerFactory;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class DeliveriesTest {

  private static final TurnId ONE = TurnId.of(1);
  private static final TurnId TWO = TurnId.of(5);
  private static final Deliveries.Task DELIVER_ONE = new Deliveries.Task.Deliver(ONE);

  private static Deliveries.State waiting(TurnId... turns) {
    return new Deliveries.State(Set.of(turns));
  }

  private static Decision<Deliveries.Event, Deliveries.Task> decided(
      Deliveries.State state, Deliveries.Command command) {
    return new Deliveries().decide(state, command, NOW);
  }

  @Test
  void a_turn_that_is_handed_over_waits_and_is_delivered_beside_the_others() {
    var decision = decided(waiting(TWO), new Deliveries.Command.HandedOver(ONE));

    assertThat(decision.tasks()).extracting(Decision.Planned::task).containsExactly(DELIVER_ONE);
    assertThat(decision.events()).containsExactly(new Deliveries.Event.Waiting(ONE));
    assertThat(Deliveries.apply(waiting(TWO), new Deliveries.Event.Waiting(ONE)))
        .isEqualTo(waiting(ONE, TWO));
  }

  @Test
  void a_turn_that_is_handed_over_again_while_it_waits_changes_nothing() {
    assertThat(decided(waiting(ONE), new Deliveries.Command.HandedOver(ONE)).ignored()).isTrue();
  }

  @Test
  void a_turn_whose_delivery_is_over_waits_no_more_and_the_others_do() {
    var decision = decided(waiting(ONE, TWO), new Deliveries.Command.Finished(ONE));

    assertThat(decision.tasks()).isEmpty();
    assertThat(decision.events()).containsExactly(new Deliveries.Event.Over(ONE));
    assertThat(Deliveries.apply(waiting(ONE, TWO), new Deliveries.Event.Over(ONE)))
        .isEqualTo(waiting(TWO));
  }

  @Test
  void a_delivery_is_tried_for_a_year_and_then_logged_as_an_error_and_over() {
    var work = new DeliveryWork(new AgentType("clerk"), null, Timing.USUAL);
    var context = new TaskContext(new UUID(0, 9).toString(), "task", 1, NOW);
    var logger = (Logger) LoggerFactory.getLogger(DeliveryWork.class);
    var logged = new ListAppender<ILoggingEvent>();
    logged.start();
    logger.addAppender(logged);

    Optional<Deliveries.Command> command;
    try {
      command = work.onAbandoned(new AbandonedTask.Lost<>(DELIVER_ONE), context);
    } finally {
      logger.detachAppender(logged);
    }

    assertThat(work.policyFor(DELIVER_ONE).maxAttempts()).isEqualTo(100_000);
    assertThat(work.policyFor(DELIVER_ONE).totalTimeout()).isEqualTo(Duration.ofDays(365));
    assertThat(command).contains(new Deliveries.Command.Finished(ONE));
    assertThat(logged.list)
        .singleElement()
        .satisfies(event -> {
          assertThat(event.getLevel()).isEqualTo(Level.ERROR);
          assertThat(event.getFormattedMessage()).contains("its row is kept");
        });
  }
}
