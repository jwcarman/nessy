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

import org.jwcarman.nessy.api.TurnStats;

/**
 * What came of asking.
 *
 * <p>The stats of an outcome count this agent's own turn. What its subagents did and cost is not in
 * them; the listeners of each subagent are told that.
 *
 * @param <O> what the agent answers
 */
public sealed interface AskOutcome<O> {

  /**
   * The model answered.
   *
   * @param stats what the turn did and what it cost
   */
  record Answered<O>(O value, TurnStats stats) implements AskOutcome<O> {}

  /**
   * The model declined.
   *
   * @param stats what the turn did and what it cost
   */
  record Refused<O>(String category, TurnStats stats) implements AskOutcome<O> {}

  /**
   * The turn ended without a usable answer.
   *
   * @param stats what the turn did and what it cost
   */
  record Failed<O>(String reason, TurnStats stats) implements AskOutcome<O> {}

  /** The agent was terminated before it could answer. */
  record Terminated<O>() implements AskOutcome<O> {}

  /**
   * The answer is not there any more, or never came in the time answers are kept, or the id names
   * no answer.
   */
  record Expired<O>() implements AskOutcome<O> {}
}
