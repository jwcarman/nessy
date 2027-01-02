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

import org.jwcarman.nessy.api.tool.IdempotencyKey;

/**
 * What a tool is given about the call it is making, and how it changes what is known. A
 * {@code @ToolMethod} method of an object given to {@code toolMethods(..)} gets it by taking it as
 * a parameter. The model knows nothing of that parameter.
 *
 * <p>A method that takes a {@code ToolContext<ClaimFact>} can only be used by an agent whose facts
 * are {@code ClaimFact}, and {@code build()} refuses any other. One that takes a {@code
 * ToolContext<?>}, or a raw one, can be used by any agent.
 *
 * <p>What the tool changes is saved only if it returns a result that is not a failure.
 *
 * @param <F> the sealed family of the agent's facts
 */
public interface ToolContext<F> extends AgentContext<F> {

  /** The same for every attempt at this call. */
  IdempotencyKey idempotencyKey();

  /**
   * Says that the fact is so, as the fact is now.
   *
   * @throws IllegalArgumentException if the fact does not read back equal to what is written
   * @throws IllegalStateException if the call is over
   */
  void establish(F fact);

  /**
   * Says that the fact is not so, as the fact is now.
   *
   * @throws IllegalArgumentException if the fact does not read back equal to what is written
   * @throws IllegalStateException if the call is over
   */
  void refute(F fact);
}
