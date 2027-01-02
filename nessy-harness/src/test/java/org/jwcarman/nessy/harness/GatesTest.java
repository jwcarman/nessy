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
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.call;
import static org.jwcarman.nessy.harness.Harnesses.callingThenAnswering;
import static org.jwcarman.nessy.harness.Harnesses.running;
import static org.jwcarman.nessy.harness.Harnesses.tool;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.approval.policy.PolicyApprover;
import org.jwcarman.nessy.approval.policy.PolicyEngine;
import org.jwcarman.nessy.approval.policy.Verdict;
import org.jwcarman.nessy.approval.risk.Impact;
import org.jwcarman.nessy.approval.risk.Likelihood;
import org.jwcarman.nessy.approval.risk.Risk;
import org.jwcarman.nessy.approval.risk.RiskApprover;
import org.jwcarman.nessy.approval.risk.RiskAssessment;
import org.jwcarman.nessy.approval.risk.RiskAssessor;
import org.jwcarman.nessy.approval.risk.RiskLevel;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** The approvers that are also enrichers of their tools, on a harness. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class GatesTest {

  private static final Block.ToolCall PAY = call("a", "pay");

  private final Harnesses.Turns turns = new Harnesses.Turns();
  private final AgentId agent = AgentId.random();
  private final AgentType type = Harnesses.freshType();
  private final AtomicInteger paid = new AtomicInteger();
  private final List<ApprovalRequest> desk = new CopyOnWriteArrayList<>();
  private final HarnessFactory factory = Harnesses.factory();

  @AfterEach
  void close() {
    factory.close();
  }

  private TellHarness<String> pay(Approver approver, Customizer<ToolsConfig<Void>> tools) {
    var pay =
        tool(
            "pay",
            it -> {
              paid.incrementAndGet();
              return ToolResult.of(it, "paid");
            });
    var harness =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You pay bills.")
            .inference(new ScriptedModel(callingThenAnswering(PAY)), OPTIONS)
            .tool(pay, approver, tools::customize)
            .listener(turns.of(factory, type))
            .build();
    harness.tell(agent, "pay it");
    return harness;
  }

  private List<ToolResult> results() {
    return turns.atLeast(1).getFirst().exchanges().getLast().results();
  }

  private static RiskApprover risk(Likelihood likelihood, Impact impact, Approver next) {
    return Risk.assessing(RiskAssessor.always(RiskAssessment.of(likelihood, impact)))
        .approvingBelow(RiskLevel.MODERATE)
        .denyingAtOrAbove(RiskLevel.VERY_HIGH)
        .otherwiseAsking(next);
  }

  private static RiskApprover moderateRisk(Approver next) {
    return risk(Likelihood.MODERATE, Impact.MODERATE, next);
  }

  private static PolicyApprover policy(PolicyEngine engine, Approver humans) {
    return PolicyApprover.of(config -> config.engine(engine).delegate("humans", humans));
  }

  private Approver deferring() {
    return request -> {
      desk.add(request);
      return Awaited.deferred();
    };
  }

  private Approver approving() {
    return request -> {
      desk.add(request);
      return Awaited.ready(ApprovalResult.approved());
    };
  }

  private JsonNode savedEvidence(TellHarness<String> harness) {
    turns.atLeast(1);
    var approved =
        running(harness).events(agent).stream()
            .filter(AgentEvent.ToolApproved.class::isInstance)
            .map(AgentEvent.ToolApproved.class::cast)
            .toList();
    assertThat(approved).hasSize(1);
    return approved.getFirst().evidence();
  }

  @Test
  void a_call_of_little_risk_runs_without_anybody_being_asked() {
    var gate = risk(Likelihood.VERY_LOW, Impact.VERY_LOW, approving());

    var harness = pay(gate, tools -> tools.enricher(gate));

    assertThat(results()).containsExactly(ToolResult.of(PAY, "paid"));
    assertThat(desk).isEmpty();
    assertThat(savedEvidence(harness).path(Risk.EVIDENCE).asString()).isEqualTo("VERY_LOW");
  }

  @Test
  void a_call_of_too_much_risk_is_denied() {
    var gate = risk(Likelihood.VERY_HIGH, Impact.VERY_HIGH, approving());

    pay(gate, tools -> tools.enricher(gate));

    assertThat(results())
        .containsExactly(
            ToolResult.failed(
                PAY,
                "Not done: risk assessed VERY_HIGH, at or above the VERY_HIGH this tool refuses"));
    assertThat(paid).hasValue(0);
    assertThat(desk).isEmpty();
  }

  @Test
  void a_call_in_between_waits_for_the_next_approver_who_reads_the_level() {
    var gate = moderateRisk(deferring());

    var harness = pay(gate, tools -> tools.enricher(gate));

    await().atMost(LIMIT).until(() -> !factory.work().waitingApprovals(type).isEmpty());
    var waiting = factory.work().waitingApprovals(type).getFirst();
    assertThat(waiting.evidence(Risk.EVIDENCE)).map(JsonNode::asString).contains("MODERATE");
    assertThat(desk.getFirst().evidence(Risk.EVIDENCE))
        .map(JsonNode::asString)
        .contains("MODERATE");
    factory
        .replies()
        .approve(type, agent, waiting.idempotencyKey(), ApprovalResult.approvedBy("dana"));
    assertThat(results()).containsExactly(ToolResult.of(PAY, "paid"));
    assertThat(savedEvidence(harness).path(Risk.EVIDENCE).asString()).isEqualTo("MODERATE");
  }

  @Test
  void a_policy_can_approve_a_call() {
    var gate = policy(request -> Verdict.approve(), approving());

    pay(gate, tools -> tools.enricher(gate));

    assertThat(results()).containsExactly(ToolResult.of(PAY, "paid"));
    assertThat(desk).isEmpty();
  }

  @Test
  void a_policy_can_deny_a_call() {
    var gate = policy(request -> Verdict.deny("never here"), approving());

    pay(gate, tools -> tools.enricher(gate));

    assertThat(results()).containsExactly(ToolResult.failed(PAY, "Not done: never here"));
    assertThat(paid).hasValue(0);
  }

  @Test
  void a_policy_can_delegate_a_call_with_evidence_of_its_own() {
    ObjectNode carried = JsonNodeFactory.instance.objectNode().put("policy.term", "PT72H");
    var gate = policy(request -> new Verdict.Delegate("humans", carried), approving());

    var harness = pay(gate, tools -> tools.enricher(gate));

    assertThat(results()).containsExactly(ToolResult.of(PAY, "paid"));
    assertThat(desk)
        .singleElement()
        .satisfies(request ->
            assertThat(request.evidence("policy.term")).map(JsonNode::asString).contains("PT72H"));
    assertThat(savedEvidence(harness).path("policy.term").asString()).isEqualTo("PT72H");
  }

  @Test
  void a_policy_can_hand_over_to_a_risk_approver_when_both_are_enrichers() {
    var risk = moderateRisk(approving());
    var gate = policy(request -> Verdict.delegate("humans"), risk);

    pay(gate, tools -> tools.enricher(gate).enricher(risk));

    assertThat(results()).containsExactly(ToolResult.of(PAY, "paid"));
    assertThat(desk).hasSize(1);
  }

  @Test
  void a_risk_approver_can_ask_a_policy_when_both_are_enrichers() {
    var policy = policy(request -> Verdict.deny("not today"), approving());
    var gate = moderateRisk(policy);

    pay(gate, tools -> tools.enricher(gate).enricher(policy));

    assertThat(results()).containsExactly(ToolResult.failed(PAY, "Not done: not today"));
  }

  @Test
  void a_risk_approver_that_is_not_an_enricher_denies_the_call() {
    var gate = risk(Likelihood.VERY_LOW, Impact.VERY_LOW, approving());

    pay(gate, Customizer.<ToolsConfig<Void>>withDefaults());

    assertThat(results())
        .containsExactly(
            ToolResult.failed(PAY, "Not done: the risk of this call was not assessed"));
    assertThat(paid).hasValue(0);
  }

  @Test
  void a_policy_approver_that_is_not_an_enricher_denies_the_call() {
    var gate = policy(request -> Verdict.approve(), approving());

    pay(gate, Customizer.<ToolsConfig<Void>>withDefaults());

    assertThat(results())
        .containsExactly(ToolResult.failed(PAY, "Not done: no policy decided this call"));
    assertThat(paid).hasValue(0);
  }

  @Test
  void an_engine_that_fails_once_is_asked_again_and_its_answer_stands() {
    var asked = new AtomicInteger();
    var gate =
        policy(
            request -> {
              if (asked.incrementAndGet() == 1) {
                throw new IllegalStateException("the policy server is down");
              }
              return Verdict.approve();
            },
            approving());

    pay(gate, tools -> tools.enricher(gate));

    assertThat(results()).containsExactly(ToolResult.of(PAY, "paid"));
    assertThat(asked).hasValue(2);
  }

  @Test
  void an_engine_that_keeps_failing_leaves_the_call_unapproved() {
    var asked = new AtomicInteger();
    var gate =
        policy(
            request -> {
              asked.incrementAndGet();
              throw new IllegalStateException("the policy server is down");
            },
            approving());

    pay(gate, tools -> tools.enricher(gate));

    turns.atLeast(1);
    assertThat(asked).hasValue(3);
    assertThat(paid).hasValue(0);
    assertThat(desk).isEmpty();
  }
}
