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
 * Hears how an ask turned out.
 *
 * <p>It is called on a server that has the harness, once the turn is over and {@link
 * HarnessFactory#start} has been called, with no transaction of the harness's open. Once it
 * returns, the recipient is forgotten.
 *
 * <p>A server calls at most ten handlers of one type of agent at once. One that hangs keeps the
 * other outcomes waiting once ten do, and never holds up an agent.
 *
 * <ul>
 *   <li>It can be called more than once for one outcome, as when a server dies before it could note
 *       that the outcome was delivered. {@link Delivery#key} is the same each time.
 *   <li>Outcomes can arrive out of order: one that is being tried again does not hold up the next.
 *   <li>If it throws, it is called again. It has 10 minutes; one that takes longer may be running
 *       twice. It is given up on after 100,000 tries or a year, which is logged as an error, and
 *       the recipient is kept.
 * </ul>
 *
 * @param <R> what an ask names as who hears, which is saved as plain JSON unless encryption is set,
 *     and so holds no password or token
 * @param <O> what the agents answer
 */
@FunctionalInterface
public interface OutcomeHandler<R, O> {

  /**
   * @param recipient what came with the ask
   * @param outcome what the ask's turn came to
   * @param delivery which delivery this is
   */
  void deliver(R recipient, AskOutcome<O> outcome, Delivery delivery);
}
