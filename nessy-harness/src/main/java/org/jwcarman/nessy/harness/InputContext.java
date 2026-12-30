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
 * What is given to the code that finds facts in new input.
 *
 * @param <F> the sealed family of the agent's facts
 */
public interface InputContext<F> extends AgentContext<F> {

  /**
   * Says that the fact is so, as the fact is now.
   *
   * @throws IllegalArgumentException if the fact does not read back equal to what is written
   * @throws IllegalStateException if {@code factsFromInput} is over
   */
  void establish(F fact);

  /**
   * Says that the fact is not so, as the fact is now.
   *
   * @throws IllegalArgumentException if the fact does not read back equal to what is written
   * @throws IllegalStateException if {@code factsFromInput} is over
   */
  void refute(F fact);

  /**
   * Forgets every fact, without saying that any of them is not so.
   *
   * @throws IllegalStateException if {@code factsFromInput} is over
   */
  void clearKnowledge();
}
