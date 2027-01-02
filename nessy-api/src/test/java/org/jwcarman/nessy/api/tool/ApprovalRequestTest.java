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
package org.jwcarman.nessy.api.tool;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class ApprovalRequestTest {

  @Test
  void what_it_prints_has_nothing_of_the_call_but_its_names() {
    var request =
        new ApprovalRequest(
                new AgentType("payer"),
                AgentId.random(),
                TurnId.of(1),
                CallId.of("call-1"),
                IdempotencyKey.of(UUID.randomUUID()),
                ToolName.of("pay"),
                "{\"to\":\"SECRET-argument\"}",
                "Send money to SECRET-action",
                Instant.EPOCH,
                Instant.EPOCH)
            .evidence("payee", "SECRET-evidence");

    assertThat(request.toString()).contains("payer", "call-1", "pay").doesNotContain("SECRET");
  }
}
