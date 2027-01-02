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
package org.jwcarman.nessy.approval.risk;

import java.util.Arrays;
import java.util.Optional;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.tool.ApprovalEnricher;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * The approver that {@link Risk} makes. It is also an {@link ApprovalEnricher}, and has to be given
 * as both, because a harness saves and closes a request's evidence before it asks the approver:
 *
 * <pre>{@code
 * .tool(payments, risk, tools -> tools.enricher(risk))
 * }</pre>
 *
 * <p>As an enricher it assesses the call and adds the level under {@link Risk#EVIDENCE}. As an
 * approver it reads that level, and approves, denies, or asks the next approver. It never assesses
 * a call itself, so a request without a level is denied and an ERROR is logged.
 */
public final class RiskApprover implements Approver, ApprovalEnricher {

  private static final Logger LOG = LoggerFactory.getLogger(RiskApprover.class);

  private final RiskAssessor assessor;
  private final RiskLevel approveBelow;
  private final RiskLevel denyAtOrAbove;
  private final Approver next;

  RiskApprover(
      RiskAssessor assessor, RiskLevel approveBelow, RiskLevel denyAtOrAbove, Approver next) {
    this.assessor = assessor;
    this.approveBelow = approveBelow;
    this.denyAtOrAbove = denyAtOrAbove;
    this.next = next;
  }

  /**
   * Assesses the call and records the level.
   *
   * @throws IllegalStateException if a level is already on the request, as this approver could
   *     otherwise act on another's
   */
  @Override
  public void enrich(ApprovalRequest request) {
    if (request.evidence(Risk.EVIDENCE).isPresent()) {
      throw new IllegalStateException(
          "a risk level is already on the request: one risk approver decides a call");
    }
    request.evidence(Risk.EVIDENCE, assessor.assess(request).risk().name());
  }

  @Override
  public Awaited<ApprovalResult> approve(ApprovalRequest request) {
    Optional<RiskLevel> assessed = request.evidence(Risk.EVIDENCE).flatMap(RiskApprover::levelOf);
    if (assessed.isEmpty()) {
      LOG.error(
          "[risk] {}/{}, tool {}: there is no risk level to read on the approval request. The"
              + " approver must also be given as an enricher, as in tools.enricher(risk). Denying.",
          request.agentType().value(),
          request.agentId().value(),
          request.toolName().value());
      return Awaited.ready(ApprovalResult.denied("the risk of this call was not assessed"));
    }
    RiskLevel level = assessed.get();
    if (level.compareTo(approveBelow) < 0) {
      return Awaited.ready(ApprovalResult.approved());
    }
    if (level.compareTo(denyAtOrAbove) >= 0) {
      return Awaited.ready(
          ApprovalResult.denied(
              "risk assessed %s, at or above the %s this tool refuses"
                  .formatted(level, denyAtOrAbove)));
    }
    return next.approve(request);
  }

  private static Optional<RiskLevel> levelOf(JsonNode recorded) {
    return Arrays.stream(RiskLevel.values())
        .filter(level -> level.name().equals(recorded.asString("")))
        .findFirst();
  }
}
