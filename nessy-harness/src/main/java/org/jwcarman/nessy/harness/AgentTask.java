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

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.backend.effect.AgentEffect;

/** Work to do in the outside world, saved until it is done. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes({
  @JsonSubTypes.Type(value = AgentTask.Perform.class, name = "perform"),
  @JsonSubTypes.Type(value = AgentTask.ReportTurn.class, name = "report-turn"),
  @JsonSubTypes.Type(value = AgentTask.TakeNext.class, name = "take-next"),
  @JsonSubTypes.Type(value = AgentTask.DeliverAnswer.class, name = "deliver-answer"),
  @JsonSubTypes.Type(value = AgentTask.DeliverOutcome.class, name = "deliver-outcome"),
  @JsonSubTypes.Type(value = AgentTask.Narrate.class, name = "narrate"),
  @JsonSubTypes.Type(value = AgentTask.AfterTurn.class, name = "after-turn")
})
sealed interface AgentTask {

  /** Do what the core asked: ask the model, ask an approver, or call a tool. */
  record Perform(AgentEffect effect) implements AgentTask {}

  /** Tell the application that a turn is over. */
  record ReportTurn(TurnId turn) implements AgentTask {}

  /** Start a turn on the input that has waited longest, if there is one. */
  record TakeNext() implements AgentTask {}

  /** Put what a turn came to in the slot of whoever asked for it. */
  record DeliverAnswer(TurnId turn) implements AgentTask {}

  /** Give what a turn came to, to whoever is owed it. */
  record DeliverOutcome(TurnId turn) implements AgentTask {}

  /** Tell the listeners of the saved events numbered from {@code first} to {@code last}. */
  record Narrate(Seq first, Seq last) implements AgentTask {}

  /** Give the summaries contributor its chance to work, now that a turn is over. */
  record AfterTurn() implements AgentTask {}
}
