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
package org.jwcarman.nessy.examples.chatweb;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolResult;

class ChatToolsTest {

  private static final Block.ToolCall CALL = new Block.ToolCall("c1", "days_until", "{}");

  private final ChatTools.Calendar calendar = new ChatTools.Calendar();

  @Test
  void a_date_to_come_is_counted_forward() {
    ToolResult answer = calendar.daysUntil(CALL, LocalDate.now().plusDays(3).toString());

    assertThat(answer).isEqualTo(ToolResult.of(CALL, "3 days"));
  }

  @Test
  void a_date_already_past_is_counted_backwards() {
    ToolResult answer = calendar.daysUntil(CALL, LocalDate.now().minusDays(2).toString());

    assertThat(answer).isEqualTo(ToolResult.of(CALL, "-2 days"));
  }

  @Test
  void what_is_not_a_date_is_told_to_the_model() {
    ToolResult answer = calendar.daysUntil(CALL, "next Tuesday");

    assertThat(answer.failed()).isTrue();
    assertThat(answer.text()).contains("next Tuesday").contains("ISO-8601");
  }
}
