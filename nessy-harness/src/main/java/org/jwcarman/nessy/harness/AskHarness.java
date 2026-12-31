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
   * Saves the question, which gets a turn of its own, in the order asked. Inside the caller's own
   * transaction it joins that transaction, and the question is asked only if it commits.
   *
   * @return the answer to come, which {@link #answer} finds again
   */
  PendingAnswer<O> ask(AgentId agentId, I input);

  /**
   * The answer with this id, from any server of this kind of agent. An id that names no answer is
   * found to be {@link AskOutcome.Expired} when it is looked at.
   *
   * @param id as {@link PendingAnswer#id} gave it
   */
  PendingAnswer<O> answer(String id);
}
