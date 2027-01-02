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
package org.jwcarman.nessy.approval.policy.opa;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.api.tool.ToolName;
import tools.jackson.databind.json.JsonMapper;

/** Where a request's evidence is in the document a rule reads: a rule finds it by that name. */
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class InputDocumentRendererTest {

  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private static ApprovalRequest asking() {
    return asking("{}");
  }

  private static ApprovalRequest asking(String arguments) {
    Instant asked = Instant.parse("2026-09-02T12:00:00Z");
    return new ApprovalRequest(
            new AgentType("ops"),
            new AgentId(UUID.randomUUID()),
            new TurnId(1),
            new CallId("call-1"),
            IdempotencyKey.of(UUID.fromString("01999999-0000-7000-8000-000000000001")),
            new ToolName("prune_images"),
            arguments,
            "docker image prune -af",
            asked,
            asked.plusSeconds(3600))
        .evidence("risk", "HIGH");
  }

  @Test
  void the_standard_document_has_the_evidence_at_the_top() {
    var input = InputDocumentRenderer.standard(MAPPER).render(asking());

    assertThat(input.at("/evidence/risk").asString()).isEqualTo("HIGH");
  }

  @Test
  void the_authzen_document_has_the_evidence_in_its_context() {
    var input = InputDocumentRenderer.authzen(MAPPER).render(asking());

    assertThat(input.at("/context/evidence/risk").asString()).isEqualTo("HIGH");
  }

  @Test
  void arguments_that_are_not_json_are_refused_without_being_quoted() {
    var renderer = InputDocumentRenderer.authzen(MAPPER);
    var request = asking("{\"to\":SECRET}");

    assertThatThrownBy(() -> renderer.render(request))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("not JSON")
        .hasMessageNotContaining("SECRET")
        .hasNoCause();
  }
}
