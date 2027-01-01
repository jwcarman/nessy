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
package org.jwcarman.nessy.summaries;

import java.util.List;
import java.util.Optional;
import org.jwcarman.nessy.api.TurnId;

/**
 * An agent's summaries as they are shown now.
 *
 * @param summaries oldest first
 * @param version goes up by one each time they are saved; 0 before the first save
 */
record Timeline(List<Written> summaries, long version) {

  Timeline {
    summaries = List.copyOf(summaries);
  }

  /** The last turn the summaries cover, if there are any. */
  Optional<TurnId> through() {
    return summaries.isEmpty() ? Optional.empty() : Optional.of(summaries.getLast().through());
  }
}
