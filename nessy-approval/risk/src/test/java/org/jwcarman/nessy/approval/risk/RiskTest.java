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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.api.tool.ToolName;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Gating a call on how bad it would be.
 *
 * <p>Three bands, and the interesting one is the middle: an assessment that is neither safe enough
 * to wave through nor bad enough to refuse is what a person is for.
 */
@DisplayName("Gating a call on its risk")
class RiskTest {

  /** Any key: the tests here are not about which one a call gets. */
  private static final IdempotencyKey KEY =
      IdempotencyKey.of(UUID.fromString("01999999-0000-7000-8000-000000000001"));

  private static ApprovalRequest asking() {
    return new ApprovalRequest(
        new AgentType("ops"),
        new AgentId(UUID.randomUUID()),
        new TurnId(1),
        new CallId("c1"),
        KEY,
        new ToolName("prune_images"),
        "{}",
        "docker image prune -af",
        Instant.EPOCH,
        Instant.EPOCH.plusSeconds(3600));
  }

  /** An approver that records whether it was consulted at all. */
  private static Approver counting(AtomicInteger asked, ApprovalResult answer) {
    return request -> {
      asked.incrementAndGet();
      return Awaited.ready(answer);
    };
  }

  private static RiskApprover gate(RiskLevel assessed, Approver desk) {
    return Risk.assessing(
            RiskAssessor.always(
                new RiskAssessment(
                    Likelihood.MODERATE, Impact.MODERATE, assessed, java.util.Set.of())))
        .approvingBelow(RiskLevel.MODERATE)
        .denyingAtOrAbove(RiskLevel.VERY_HIGH)
        .otherwiseAsking(desk);
  }

  /** Enriches, closes the evidence as a harness does, and asks. */
  private static Awaited<ApprovalResult> decide(RiskApprover gate, ApprovalRequest request) {
    gate.enrich(request);
    return gate.approve(closed(request));
  }

  private static ApprovalRequest closed(ApprovalRequest request) {
    Map<String, JsonNode> evidence = new LinkedHashMap<>();
    request.evidence().properties().forEach(one -> evidence.put(one.getKey(), one.getValue()));
    return new ApprovalRequest(
        request.agentType(),
        request.agentId(),
        request.turn(),
        request.callId(),
        request.idempotencyKey(),
        request.toolName(),
        request.arguments(),
        request.action(),
        request.askedAt(),
        request.deadline(),
        new ObjectNode(JsonNodeFactory.instance, Collections.unmodifiableMap(evidence)));
  }

  @Nested
  class BelowTheFloor {

    @Test
    void it_is_approved_without_troubling_anybody() {
      AtomicInteger asked = new AtomicInteger();

      Awaited<ApprovalResult> answer =
          decide(
              gate(RiskLevel.LOW, counting(asked, ApprovalResult.denied("should not be reached"))),
              asking());

      assertThat(answer).isEqualTo(Awaited.ready(ApprovalResult.approved()));
      assertThat(asked).hasValue(0);
    }
  }

  @Nested
  class AtOrAboveTheCeiling {

    @Test
    void it_is_denied_without_troubling_anybody() {
      AtomicInteger asked = new AtomicInteger();

      Awaited<ApprovalResult> answer =
          decide(gate(RiskLevel.VERY_HIGH, counting(asked, ApprovalResult.approved())), asking());

      assertThat(answer)
          .isInstanceOfSatisfying(
              Awaited.Ready.class,
              ready -> assertThat(ready.value()).isInstanceOf(ApprovalResult.Denied.class));
      assertThat(asked).as("nobody is asked about a call that is refused outright").hasValue(0);
    }

    @Test
    @DisplayName("the denial names the severity, so a reader knows which threshold bit")
    void the_reason_says_what_was_assessed() {
      Awaited<ApprovalResult> answer =
          decide(gate(RiskLevel.VERY_HIGH, Approver.allow()), asking());

      ApprovalResult result = ((Awaited.Ready<ApprovalResult>) answer).value();
      assertThat(((ApprovalResult.Denied) result).reason())
          .contains("VERY_HIGH")
          .contains("refuses");
    }
  }

  @Nested
  class InBetween {

    @Test
    @DisplayName("the middle band is what a person is for")
    void it_is_put_to_the_approver_that_was_named() {
      AtomicInteger asked = new AtomicInteger();

      Awaited<ApprovalResult> answer =
          decide(gate(RiskLevel.HIGH, counting(asked, ApprovalResult.approved())), asking());

      assertThat(asked).hasValue(1);
      assertThat(answer).isEqualTo(Awaited.ready(ApprovalResult.approved()));
    }

    @Test
    @DisplayName("whoever is asked can read WHY, which is the difference from an interruption")
    void the_assessment_is_recorded_on_the_request_before_anyone_is_asked() {
      ApprovalRequest request = asking();

      gate(RiskLevel.HIGH, Approver.allow()).enrich(request);

      assertThat(request.evidence(Risk.EVIDENCE)).map(JsonNode::asString).contains("HIGH");
    }
  }

  @Nested
  class ThresholdsThatContradict {

    @Test
    @DisplayName("a ceiling below the floor would deny calls it also approves")
    void they_are_refused_when_they_are_configured() {
      Risk.Denying half =
          Risk.assessing(RiskAssessor.always(RiskAssessment.of(Likelihood.LOW, Impact.LOW)))
              .approvingBelow(RiskLevel.HIGH);

      assertThatThrownBy(() -> half.denyingAtOrAbove(RiskLevel.LOW))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("below");
    }

    @Test
    @DisplayName("equal thresholds are allowed: everything is either approved or denied")
    void a_gate_with_no_middle_band_never_asks_anybody() {
      AtomicInteger asked = new AtomicInteger();
      RiskApprover gate =
          Risk.assessing(
                  RiskAssessor.always(
                      new RiskAssessment(
                          Likelihood.MODERATE,
                          Impact.MODERATE,
                          RiskLevel.MODERATE,
                          java.util.Set.of())))
              .approvingBelow(RiskLevel.MODERATE)
              .denyingAtOrAbove(RiskLevel.MODERATE)
              .otherwiseAsking(counting(asked, ApprovalResult.approved()));

      Awaited<ApprovalResult> answer = decide(gate, asking());

      assertThat(asked).hasValue(0);
      assertThat(((Awaited.Ready<ApprovalResult>) answer).value())
          .isInstanceOf(ApprovalResult.Denied.class);
    }
  }

  @Nested
  class TheAssessor {

    @Test
    @DisplayName("it sees the request, so a policy can turn on the tool and what it was asked")
    void it_is_given_the_whole_approval_request() {
      RiskApprover gate =
          Risk.assessing(
                  request -> {
                    assertThat(request.toolName()).isEqualTo(new ToolName("prune_images"));
                    assertThat(request.action()).isEqualTo("docker image prune -af");
                    return RiskAssessment.of(Likelihood.LOW, Impact.LOW);
                  })
              .approvingBelow(RiskLevel.MODERATE)
              .denyingAtOrAbove(RiskLevel.VERY_HIGH)
              .otherwiseAsking(Approver.allow());

      gate.enrich(asking());
    }
  }

  @Nested
  class ARequestWithoutALevel {

    private final Logger logger = (Logger) LoggerFactory.getLogger(RiskApprover.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final AtomicInteger assessed = new AtomicInteger();
    private final AtomicInteger asked = new AtomicInteger();

    private final RiskApprover gate =
        Risk.assessing(
                request -> {
                  assessed.incrementAndGet();
                  return RiskAssessment.of(Likelihood.LOW, Impact.LOW);
                })
            .approvingBelow(RiskLevel.MODERATE)
            .denyingAtOrAbove(RiskLevel.VERY_HIGH)
            .otherwiseAsking(counting(asked, ApprovalResult.approved()));

    @BeforeEach
    void listen() {
      logged.start();
      logger.addAppender(logged);
    }

    @AfterEach
    void forget() {
      logger.detachAppender(logged);
    }

    @Test
    void it_is_denied_and_the_assessor_is_not_called() {
      Awaited<ApprovalResult> answer = gate.approve(closed(asking()));

      assertThat(answer)
          .isEqualTo(
              Awaited.ready(ApprovalResult.denied("the risk of this call was not assessed")));
      assertThat(assessed).hasValue(0);
      assertThat(asked).hasValue(0);
    }

    @Test
    void the_error_says_to_give_the_approver_as_an_enricher_and_names_the_call() {
      ApprovalRequest request = asking();

      gate.approve(request);

      assertThat(logged.list)
          .singleElement()
          .satisfies(line -> {
            assertThat(line.getLevel()).isEqualTo(Level.ERROR);
            assertThat(line.getFormattedMessage())
                .contains("enricher", "ops", request.agentId().value().toString(), "prune_images");
          });
    }

    @Test
    void a_level_that_cannot_be_read_is_denied() {
      ApprovalRequest request = asking().evidence(Risk.EVIDENCE, "SEVERE");

      Awaited<ApprovalResult> answer = gate.approve(closed(request));

      assertThat(answer)
          .isEqualTo(
              Awaited.ready(ApprovalResult.denied("the risk of this call was not assessed")));
      assertThat(asked).hasValue(0);
    }

    @Test
    void a_level_already_on_the_request_is_not_taken_over() {
      ApprovalRequest request = asking().evidence(Risk.EVIDENCE, "LOW");

      assertThatThrownBy(() -> gate.enrich(request))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("already");
      assertThat(assessed).hasValue(0);
    }
  }
}
