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

/**
 * An agent that other agents use as a tool. Make one with {@code subagent(name, description)} at
 * the end of the {@link HarnessBuilder}'s steps, and give it to a parent with {@link
 * HarnessBuilder.Settings#tool(Subagent, org.jwcarman.nessy.api.tool.Approver) tool(subagent,
 * approver)}. What it is asked is the tool's input, and what it answers is the tool's result. To
 * the parent's model it is a tool like any other. Each call is put to a new agent, with an empty
 * history and no facts.
 *
 * <p>It is not a harness: nobody tells or asks it, so it has no method of its own. Only an agent it
 * was given to can start it, and that agent has to be made by the same factory.
 */
public final class Subagent {

  private final RunningSubagentHarness<?, ?> running;

  Subagent(RunningSubagentHarness<?, ?> running) {
    this.running = running;
  }

  /** What runs it. */
  RunningSubagentHarness<?, ?> running() {
    return running;
  }
}
