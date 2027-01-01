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
import java.util.Objects;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.harness.PastTurn;

/** A summarizer that also says what it used. */
interface Writing {

  Text summarize(List<PastTurn> turns);

  Text fold(List<String> older);

  /** A summary and what it took to write it. */
  record Text(String text, Usage usage) {}

  /** An application's summarizer, which returns text alone, so its usage is not reported. */
  static Writing of(Summarizer summarizer) {
    Objects.requireNonNull(summarizer, "summarizer must not be null");
    return new Writing() {
      @Override
      public Text summarize(List<PastTurn> turns) {
        return new Text(summarizer.summarize(turns), Usage.unreported());
      }

      @Override
      public Text fold(List<String> older) {
        return new Text(summarizer.fold(older), Usage.unreported());
      }
    };
  }
}
