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

import java.util.Optional;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.pawl.AbandonedTask;
import org.jwcarman.pawl.TaskContext;
import org.jwcarman.pawl.TaskHandler;
import org.jwcarman.pawl.TaskOutcome;
import org.jwcarman.pawl.TaskPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Calls the application's handler with the outcome of a turn, until it returns. */
final class DeliveryWork implements TaskHandler<Deliveries.Task, Deliveries.Command> {

  private static final Logger LOG = LoggerFactory.getLogger(DeliveryWork.class);

  private final AgentType type;
  private final OutcomeDelivery delivery;
  private final Timing timing;

  /**
   * @param delivery what hands an outcome to the application
   */
  DeliveryWork(AgentType type, OutcomeDelivery delivery, Timing timing) {
    this.type = type;
    this.delivery = delivery;
    this.timing = timing;
  }

  @Override
  public TaskPolicy policyFor(Deliveries.Task task) {
    return AgentTasks.untilDone(timing);
  }

  /** What is thrown here Pawl logs, and it may quote a recipient, so only its kind goes on. */
  @Override
  public TaskOutcome<Deliveries.Command> perform(Deliveries.Task task, TaskContext context) {
    var agentId = AgentTasks.agent(context);
    var turn = ((Deliveries.Task.Deliver) task).turn();
    try {
      delivery.accept(agentId, turn);
    } catch (AgentTasks.Unquoted e) {
      LOG.debug("{}/{}: an attempt failed", type.value(), agentId.value(), e);
      throw e;
    } catch (Exception e) {
      var unquoted = new AgentTasks.Unquoted(e);
      LOG.debug("{}/{}: an attempt failed", type.value(), agentId.value(), unquoted);
      throw unquoted;
    }
    return TaskOutcome.tell(new Deliveries.Command.Finished(turn));
  }

  @Override
  public Optional<Deliveries.Command> onAbandoned(
      AbandonedTask<Deliveries.Task> abandoned, TaskContext context) {
    LOG.error(
        "{}/{}: gave up delivering the outcome of a turn; its row is kept: {}",
        type.value(),
        AgentTasks.agent(context).value(),
        AgentTasks.why(abandoned));
    return switch (abandoned) {
      case AbandonedTask.Known<Deliveries.Task> known ->
          Optional.of(
              new Deliveries.Command.Finished(((Deliveries.Task.Deliver) known.task()).turn()));
      case AbandonedTask.Unreadable<Deliveries.Task> _ -> Optional.empty();
    };
  }
}
