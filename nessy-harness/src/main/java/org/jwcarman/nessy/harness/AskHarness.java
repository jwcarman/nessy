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

/**
 * Agents that are asked, and give each question an answer.
 *
 * @param <I> what they are asked
 * @param <O> what they answer
 */
public interface AskHarness<I, O> {

  /**
   * Saves the question, which gets a turn of its own, in the order asked. It joins the caller's
   * transaction if there is one, and that transaction must be at the read committed isolation
   * level. The question is asked only if it commits.
   *
   * <p>The input is rendered now, and if that fails, this throws and nothing is saved. Its facts
   * ({@link HarnessConfig#factsFromInput}) are made when its turn starts. If the agent is idle with
   * nothing waiting, that is now too: if they cannot be made, this throws that exception and
   * nothing is saved. Otherwise the question is accepted, and if it cannot be rendered or made into
   * facts when its turn comes, it stays at the front and those behind it wait.
   *
   * @return the answer to come, which {@link #answer} finds again
   * @throws IllegalArgumentException if the renderer makes nothing of the input
   * @throws IllegalStateException if the caller's transaction is at another isolation level
   */
  PendingAnswer<O> ask(AgentId agentId, I input);

  /**
   * The answer with this id, from any server of this kind of agent. An id that names no answer is
   * found to be {@link AskOutcome.Expired} when it is looked at. So is an id that is looked at
   * elsewhere before the transaction that asked has committed.
   *
   * @param id as {@link PendingAnswer#id} gave it
   */
  PendingAnswer<O> answer(String id);
}
