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
import java.util.List;

/**
 * How long things are given.
 *
 * @param attempt how long one attempt at a task may stay silent
 * @param approvalPatience how long an approval may take
 * @param retryPauses how long to wait before each new try of a failed model call
 * @param pollEvery how often to look for work that has come due
 */
record Timing(
    Duration attempt, Duration approvalPatience, List<Duration> retryPauses, Duration pollEvery) {

  static final Timing USUAL =
      new Timing(
          Duration.ofMinutes(10),
          Duration.ofDays(10),
          List.of(Duration.ofSeconds(2), Duration.ofSeconds(10)),
          Duration.ofSeconds(1));

  Timing {
    retryPauses = List.copyOf(retryPauses);
  }
}
