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

import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.core.AgentCommand;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.pawl.Recorded;

/**
 * The agents whose work is being done: where each one is, what has happened to it, how to start it
 * on its next input, how the result of a call is saved, what hears that a turn is over for the work
 * after it, and what delivers the outcome of a turn.
 */
record Agents(
    Function<AgentId, AgentState> states,
    Function<AgentId, List<Recorded<AgentEvent>>> history,
    Consumer<AgentId> takeNext,
    Completion complete,
    Consumer<AgentId> turnEnded,
    BiConsumer<AgentId, TurnId> deliverOutcome) {

  /** Saves the result of a call. */
  interface Completion {

    /**
     * Tells the agent, in one transaction with whatever goes with the result.
     *
     * @param ifRecorded given the number of the event the result was recorded as, within that
     *     transaction, and not called if the result came too late to be recorded
     */
    void complete(AgentId agentId, AgentCommand.CompleteToolCall command, Consumer<Seq> ifRecorded);
  }
}
