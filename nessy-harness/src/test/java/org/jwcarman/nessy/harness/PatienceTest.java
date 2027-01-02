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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.TransientCodecException;
import org.jwcarman.codec.crypto.KeyAccessException;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class PatienceTest {

  private final AtomicInteger tries = new AtomicInteger();

  private static Patience patience(Duration time) {
    return new Patience(List.of(Duration.ofMillis(5)), Instant.now().plus(time));
  }

  private Supplier<String> failing(int times, RuntimeException failure) {
    return () -> {
      if (tries.incrementAndGet() <= times) {
        throw failure;
      }
      return "done";
    };
  }

  @Test
  void what_a_key_service_kept_from_being_done_is_tried_again_even_when_wrapped() {
    var work = failing(3, new IllegalStateException(new KeyAccessException("down")));

    assertThat(patience(Duration.ofMinutes(1)).get(work)).isEqualTo("done");
    assertThat(tries).hasValue(4);
  }

  @Test
  void any_other_failure_is_thrown_at_once() {
    var patience = patience(Duration.ofMinutes(1));
    var failure = new IllegalStateException("broken");
    var work = failing(1, failure);

    assertThatThrownBy(() -> patience.get(work)).isSameAs(failure);
    assertThat(tries).hasValue(1);
  }

  @Test
  void it_gives_up_when_the_time_of_the_attempt_is_up() {
    var patience = patience(Duration.ofMillis(100));
    var work = failing(Integer.MAX_VALUE, new KeyAccessException("down"));

    assertThatThrownBy(() -> patience.get(work)).isInstanceOf(TransientCodecException.class);
    assertThat(tries).hasValueGreaterThan(1);
  }

  @Test
  void an_interrupt_ends_it_and_leaves_the_thread_interrupted() {
    var patience = patience(Duration.ofMinutes(1));
    var work = failing(Integer.MAX_VALUE, new KeyAccessException("down"));
    Thread.currentThread().interrupt();

    assertThatThrownBy(() -> patience.get(work)).isInstanceOf(TransientCodecException.class);
    assertThat(Thread.interrupted()).isTrue();
    assertThat(tries).hasValue(1);
  }
}
