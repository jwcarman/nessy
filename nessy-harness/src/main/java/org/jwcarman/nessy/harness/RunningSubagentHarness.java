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

import java.util.function.BiConsumer;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.varve.ToolDescriptor;

/** One kind of agent that other agents call as a tool. */
final class RunningSubagentHarness<I, O> implements SubagentHarness<I, O> {

  private final ToolDescriptor descriptor;
  private final JsonShape<I> inputShape;
  private final RunningTellHarness<I> agents;

  /**
   * @param descriptor what a parent's model is told of this agent
   * @param inputShape what that model writes to ask it
   */
  RunningSubagentHarness(
      ToolDescriptor descriptor, JsonShape<I> inputShape, RunningTellHarness<I> agents) {
    this.descriptor = descriptor;
    this.inputShape = inputShape;
    this.agents = agents;
  }

  ToolDescriptor descriptor() {
    return descriptor;
  }

  /**
   * Reads what a model wrote to ask this agent, and gives what asks it. That saves the question in
   * the caller's transaction, for an agent that is new, together with who hears how it turned out.
   *
   * @throws IllegalArgumentException if what was written does not fit, saying what is wrong
   */
  BiConsumer<AgentId, StoredRecipient> question(String written) {
    I input = inputShape.read(written);
    return (agentId, recipient) -> agents.saveOwed(agentId, input, recipient);
  }

  RunningTellHarness<I> agents() {
    return agents;
  }
}
