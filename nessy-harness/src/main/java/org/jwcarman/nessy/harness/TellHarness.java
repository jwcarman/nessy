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

import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.TellOutcome;

/**
 * Agents that are told things and get on with it.
 *
 * @param <I> what they are told
 */
public interface TellHarness<I> {

  /**
   * Saves an input for an agent, which begins a turn on it once those before it have had theirs. It
   * joins the caller's transaction if there is one, and that transaction must be at the read
   * committed isolation level.
   *
   * <p>The input is rendered now, and if that fails, this throws and nothing is saved. Its facts
   * ({@link FactsConfig#fromInput}) are made when its turn starts. If the agent is idle with
   * nothing waiting, that is now too: if they cannot be made, this throws that exception and
   * nothing is saved. Otherwise the input is accepted, and if it cannot be rendered or made into
   * facts when its turn comes, it stays at the front and those behind it wait.
   *
   * <p>An application that tells several agents in one transaction does so in a fixed order, such
   * as that of their ids, or the database may end one of two such transactions.
   *
   * @throws IllegalArgumentException if the renderer makes nothing of the input
   * @throws IllegalStateException if the caller's transaction is at another isolation level
   */
  TellOutcome tell(AgentId agentId, I input);
}
