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

import java.time.Duration;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * The answer to one question, which may not be there yet.
 *
 * @param <O> what the agent answers
 */
public interface PendingAnswer<O> {

  /** What finds this answer again. Whoever has it can read the answer. */
  String id();

  /**
   * Waits for the answer, at most this long, and always long enough to find one that is there. A
   * wait that runs out changes nothing: the agent goes on, and it can be waited for again.
   *
   * <p>What {@link AskHarness#ask} returned has no answer until the transaction that asked has
   * committed, and is {@link AskOutcome.Expired} if it rolled back. A question rolled back to a
   * savepoint, in a transaction that then commits, is {@link AskOutcome.Expired} too.
   *
   * @return what came of asking, or empty if there is no answer yet
   * @throws IllegalStateException if this is called inside a transaction, if the answer cannot be
   *     looked for, or if the application is closing
   * @throws InterruptedException if the thread is interrupted
   */
  Optional<AskOutcome<O>> await(Duration limit) throws InterruptedException;

  /**
   * Calls the listener once with what came of asking, on a thread of the harness's own. It listens
   * as long as the harness is open. After a restart, find the answer by its id.
   *
   * <p>On what {@link AskHarness#ask} returned, listening starts once the transaction that asked
   * has committed, and the listener is never called if it rolls back. On an answer found by its id,
   * inside a transaction, listening starts when that transaction commits, and never if it rolls
   * back. A listener is not called for an answer that cannot be read; that is logged.
   */
  void whenAnswered(Consumer<AskOutcome<O>> listener);
}
