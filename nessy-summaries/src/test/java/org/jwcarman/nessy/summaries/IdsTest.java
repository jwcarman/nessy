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

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class IdsTest {

  @Test
  void ids_of_one_thread_are_in_order_while_other_threads_make_ids() {
    var outOfOrder = new AtomicInteger();
    try (var threads = Executors.newFixedThreadPool(16)) {
      for (int thread = 0; thread < 16; thread++) {
        threads.execute(() -> {
          var last = Ids.next().toString();
          for (int one = 0; one < 100_000; one++) {
            var made = Ids.next().toString();
            if (made.compareTo(last) <= 0) {
              outOfOrder.incrementAndGet();
            }
            last = made;
          }
        });
      }
    }

    assertThat(outOfOrder).hasValue(0);
  }
}
