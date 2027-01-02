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
import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;
import org.jwcarman.codec.TransientCodecException;

/**
 * How long one attempt at a task goes on trying what a key service kept it from reading or saving.
 * A model call, an approval or a tool call that failed the attempt for that would be made again, or
 * not at all, so what only reads or saves is tried again where it is.
 *
 * <p>Only for what can be done again, outside any transaction: never the model, the approver or the
 * tool.
 */
final class Patience {

  private final Instant until;
  private final List<Duration> pauses;

  /**
   * @param pauses how long to wait before each new try, the last for all that follow
   * @param until when the time of the attempt is up
   */
  Patience(List<Duration> pauses, Instant until) {
    this.pauses = List.copyOf(pauses);
    this.until = until;
  }

  /** Does the work, again if need be, until it succeeds or there is no time for another try. */
  <T> T get(Supplier<T> work) {
    for (int tried = 0; ; tried++) {
      try {
        return work.get();
      } catch (RuntimeException e) {
        if (!Failures.isA(e, TransientCodecException.class)) {
          throw e;
        }
        var pause = pauses.get(Math.min(tried, pauses.size() - 1));
        if (!Instant.now().plus(pause).isBefore(until) || !slept(pause)) {
          throw e;
        }
      }
    }
  }

  void run(Runnable work) {
    get(() -> {
      work.run();
      return null;
    });
  }

  /** False if the thread was interrupted, which it then still is. */
  private static boolean slept(Duration pause) {
    try {
      Thread.sleep(pause);
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }
}
