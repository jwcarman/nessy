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
import java.util.Objects;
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
 * Gating a call on how risky it is.
 *
 * <pre>{@code
 * harness
 *     .enricher(Risk.assessing(assessor))
 *     .tool(
 *         payments,
 *         Risk.approvingBelow(RiskLevel.MODERATE)
 *             .denyingAtOrAbove(RiskLevel.VERY_HIGH)
 *             .otherwiseAsking(desk));
 * }</pre>
 *
 * <p>Two objects do the two jobs. {@link #assessing} is an {@link ApprovalEnricher}: it assesses a
 * call and adds the level to its evidence, which is saved with the decision. The approver that
 * {@link #approvingBelow} starts reads that level and acts on it. It holds no assessor, so a
 * request without a level is denied and an ERROR is logged. One assessor can serve every tool of a
 * harness, and each tool can have thresholds of its own.
 *
 * <p>Three bands: below the approving threshold answers yes on the spot, at or above the denying
 * threshold answers no and names the severity, and everything between goes to the approver you
 * named — normally a person.
 *
 * <p><b>Why this is an {@code Approver} and not a rule engine.</b> An earlier design had a separate
 * {@code Rule} vocabulary with its own three outcomes, because grants carried a list of enrichers
 * that something had to sequence. {@code Approver} already has those three outcomes — approved,
 * denied, and {@link Awaited#deferred} for "ask somebody" — so a rule that cannot decide is just an
 * approver that delegates to the next one. Composition needs no new noun.
 *
 * <p><b>The assessment is recorded on the request.</b> Whoever is asked can read it under {@link
 * #EVIDENCE} and show a person WHY they are being asked, which is the difference between a prompt
 * and an interruption. The next approver is given the request as it is, so one that needs evidence
 * of its own, such as a policy approver, has its enricher given too.
 */
public final class Risk {

  /** Where the assessment lands on the request, for whoever is asked next. */
  public static final String EVIDENCE = "risk";

  private static final Logger LOG = LoggerFactory.getLogger(Risk.class);

  private Risk() {}

  /**
   * The enricher that assesses a call and adds its level under {@link #EVIDENCE}.
   *
   * <p>It throws {@link IllegalStateException} if a level is already on the request, as one call
   * has one rating.
   */
  public static ApprovalEnricher assessing(RiskAssessor assessor) {
    Objects.requireNonNull(assessor, "assessor must not be null");
    return request -> {
      if (request.evidence(EVIDENCE).isPresent()) {
        throw new IllegalStateException(
            "a risk level is already on the request: a call has one rating");
      }
      request.evidence(EVIDENCE, assessor.assess(request).risk().name());
    };
  }

  /** Starts the approver: anything strictly below this is approved without asking. */
  public static Denying approvingBelow(RiskLevel approveBelow) {
    return new Denying(Objects.requireNonNull(approveBelow, "approveBelow must not be null"));
  }

  /** A floor, waiting to be told what counts as unacceptable. */
  public record Denying(RiskLevel approveBelow) {

    /** Anything at or above this is denied outright, without troubling anybody. */
    public Asking denyingAtOrAbove(RiskLevel denyAtOrAbove) {
      RiskLevel deny = Objects.requireNonNull(denyAtOrAbove, "denyAtOrAbove must not be null");
      if (deny.compareTo(approveBelow) < 0) {
        throw new IllegalArgumentException(
            "denyingAtOrAbove(%s) is below approvingBelow(%s), which would deny calls it also"
                    .formatted(deny, approveBelow)
                + " approves");
      }
      return new Asking(approveBelow, deny);
    }
  }

  /** Both thresholds set. What remains is who answers the middle band. */
  public record Asking(RiskLevel approveBelow, RiskLevel denyAtOrAbove) {

    /**
     * The approver that reads a call's level and asks {@code next} about everything in between —
     * normally a desk that defers to a person.
     */
    public Approver otherwiseAsking(Approver next) {
      Objects.requireNonNull(next, "next must not be null");
      return request -> decide(request, this, next);
    }
  }

  private static Awaited<ApprovalResult> decide(
      ApprovalRequest request, Asking thresholds, Approver next) {
    Optional<RiskLevel> assessed = request.evidence(EVIDENCE).flatMap(Risk::levelOf);
    if (assessed.isEmpty()) {
      LOG.error(
          "[risk] {}/{}, tool {}: there is no risk level to read on the approval request. Give the"
              + " harness or the tool an enricher, as in enricher(Risk.assessing(assessor))."
              + " Denying.",
          request.agentType().value(),
          request.agentId().value(),
          request.toolName().value());
      return Awaited.ready(ApprovalResult.denied("the risk of this call was not assessed"));
    }
    RiskLevel level = assessed.get();
    if (level.compareTo(thresholds.approveBelow()) < 0) {
      return Awaited.ready(ApprovalResult.approved());
    }
    if (level.compareTo(thresholds.denyAtOrAbove()) >= 0) {
      return Awaited.ready(
          ApprovalResult.denied(
              "risk assessed %s, at or above the %s this tool refuses"
                  .formatted(level, thresholds.denyAtOrAbove())));
    }
    return next.approve(request);
  }

  private static Optional<RiskLevel> levelOf(JsonNode recorded) {
    return Arrays.stream(RiskLevel.values())
        .filter(level -> level.name().equals(recorded.asString("")))
        .findFirst();
  }
}
