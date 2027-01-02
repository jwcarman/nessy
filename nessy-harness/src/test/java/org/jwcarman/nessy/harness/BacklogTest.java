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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.springframework.jdbc.core.JdbcTemplate;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class BacklogTest {

  private final Backlog backlog =
      new Backlog(new JdbcTemplate(Harnesses.dataSource()), Codecs.plain(Harnesses.freshType()));
  private final AgentId agent = AgentId.random();

  private static String text(byte[] input) {
    return new String(input, UTF_8);
  }

  @Test
  void inputs_told_within_one_millisecond_are_taken_in_order() {
    var told = IntStream.range(0, 1000).mapToObj(Integer::toString).toList();
    var now = Instant.now();
    Harnesses.transactions()
        .executeWithoutResult(
            status -> told.forEach(one -> backlog.add(agent, one.getBytes(UTF_8), now, null)));

    assertThat(backlog.all(agent).stream().map(BacklogTest::text).toList()).isEqualTo(told);

    var taken = new ArrayList<String>();
    Harnesses.transactions()
        .executeWithoutResult(status -> {
          for (var front = backlog.front(agent); front.isPresent(); front = backlog.front(agent)) {
            taken.add(text(front.get().input()));
            backlog.remove(front.get());
          }
        });
    assertThat(taken).isEqualTo(told);
  }
}
