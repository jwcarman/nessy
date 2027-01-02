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
package org.jwcarman.nessy.approval.policy;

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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.Customizer;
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
 * What a policy approver does with each verdict, and with each way the gate can break.
 *
 * <p>No mocking library, as everywhere here: a {@link PolicyEngine} is a lambda and an {@link
 * Approver} is a lambda, which is the whole benefit of both being one method.
 */
@DisplayName("An approver that asks a policy")
class PolicyApproverTest {

  /** Any key: the tests here are not about which one a call gets. */
  private static final IdempotencyKey KEY =
      IdempotencyKey.of(UUID.fromString("01999999-0000-7000-8000-000000000001"));

  private static final Instant NOW = Instant.parse("2026-09-02T12:00:00Z");

  private static ApprovalRequest asking() {
    return new ApprovalRequest(
        new AgentType("watchman"),
        new AgentId(UUID.randomUUID()),
        new TurnId(1),
        new CallId("call-1"),
        KEY,
        new ToolName("prune_images"),
        "{}",
        "docker image prune -af",
        NOW,
        NOW.plusSeconds(3600));
  }

  private static String denialOf(Awaited<ApprovalResult> answer) {
    ApprovalResult result = ((Awaited.Ready<ApprovalResult>) answer).value();
    if (result instanceof ApprovalResult.Denied denied) {
      return denied.reason();
    }
    throw new AssertionError("expected a denial, but it was allowed");
  }

  /** Enriches, closes the evidence as a harness does, and asks. */
  private static Awaited<ApprovalResult> decide(
      PolicyEngine engine, Approver gate, ApprovalRequest request) {
    new PolicyEnricher(engine).enrich(request);
    return gate.approve(closed(request));
  }

  private static PolicyApprover nobodyNamed() {
    return PolicyApprover.of(Customizer.<PolicyApproverConfig>withDefaults());
  }

  private static PolicyApprover humans(Approver desk) {
    return PolicyApprover.of(policy -> policy.delegate("humans", desk));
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
  @DisplayName("carrying out the verdict")
  class Verdicts {

    @Test
    void approve_allows() {
      assertThat(decide(request -> Verdict.approve(), nobodyNamed(), asking()))
          .isEqualTo(Awaited.ready(ApprovalResult.approved()));
    }

    @Test
    void deny_carries_the_reason_the_policy_gave() {
      assertThat(denialOf(decide(request -> Verdict.deny("never here"), nobodyNamed(), asking())))
          .isEqualTo("never here");
    }

    @Test
    @DisplayName("delegate hands the approval request to the named approver, whose answer stands")
    void delegate_defers_to_whoever_was_named() {
      var gate = humans(request -> Awaited.deferred());

      assertThat(decide(request -> Verdict.delegate("humans"), gate, asking()))
          .isEqualTo(Awaited.deferred());
    }

    @Test
    @DisplayName("what the policy attached reaches the delegate, so a term can come from Rego")
    void the_policys_extra_fields_are_deposited_before_the_delegate_is_asked() {
      ObjectNode extras = JsonNodeFactory.instance.objectNode();
      extras.put("policy.term", "PT72H");
      var gate =
          humans(request ->
              Awaited.ready(
                  ApprovalResult.denied(request.evidence("policy.term").orElseThrow().asString())));

      assertThat(
              denialOf(decide(request -> new Verdict.Delegate("humans", extras), gate, asking())))
          .isEqualTo("PT72H");
    }
  }

  @Nested
  @DisplayName("a broken gate is not an open one")
  class WhenTheGateBreaks {

    @Test
    void an_engine_that_throws_throws_out_of_enrich() {
      var enricher =
          new PolicyEnricher(request -> {
            throw new IllegalStateException("connection refused");
          });
      ApprovalRequest request = asking();

      assertThatThrownBy(() -> enricher.enrich(request))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("connection refused");
    }

    @Test
    void an_engine_that_answers_nothing_throws_out_of_enrich() {
      var enricher = new PolicyEnricher(request -> null);
      ApprovalRequest request = asking();

      assertThatThrownBy(() -> enricher.enrich(request))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("no verdict");
    }

    @Test
    void a_request_with_no_verdict_is_denied() {
      assertThat(denialOf(nobodyNamed().approve(closed(asking()))))
          .isEqualTo("no policy decided this call");
    }

    @Test
    void a_verdict_that_cannot_be_read_is_denied() {
      ApprovalRequest request = asking().evidence(RecordedVerdict.NAME, "approve");

      assertThat(denialOf(nobodyNamed().approve(closed(request))))
          .isEqualTo("no policy decided this call");
    }

    @Test
    void a_verdict_already_on_the_request_is_not_taken_over() {
      var first = new PolicyEnricher(request -> Verdict.approve());
      var second = new PolicyEnricher(request -> Verdict.deny("never"));
      ApprovalRequest request = asking();
      first.enrich(request);

      assertThatThrownBy(() -> second.enrich(request))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("already");
    }

    @Test
    void what_a_delegate_carries_may_not_take_the_name_of_the_verdict() {
      ObjectNode extras = JsonNodeFactory.instance.objectNode();
      extras.putObject(RecordedVerdict.NAME).put("effect", "approve");
      var enricher = new PolicyEnricher(request -> new Verdict.Delegate("humans", extras));
      ApprovalRequest request = asking();

      assertThatThrownBy(() -> enricher.enrich(request))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(RecordedVerdict.NAME);
      assertThat(denialOf(nobodyNamed().approve(closed(request))))
          .isEqualTo("no policy decided this call");
    }

    @Test
    void what_a_delegate_carries_may_not_replace_evidence_already_on_the_request() {
      ObjectNode extras = JsonNodeFactory.instance.objectNode().put("ticket", "theirs");
      var enricher = new PolicyEnricher(request -> new Verdict.Delegate("humans", extras));
      ApprovalRequest request = asking().evidence("ticket", "ours");

      assertThatThrownBy(() -> enricher.enrich(request))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("ticket");
      assertThat(request.evidence("ticket")).map(JsonNode::asString).contains("ours");
    }

    @Test
    @DisplayName("a name that is not on the allowlist denies rather than falling through")
    void delegating_to_somebody_unregistered_denies() {
      var gate = humans(r -> null);

      assertThat(denialOf(decide(request -> Verdict.delegate("whoever"), gate, asking())))
          .contains("whoever", "not registered");
    }

    @Test
    @DisplayName("a delegate that answers null denies rather than propagating the null")
    void a_delegate_that_answers_null_denies() {
      var gate = humans(r -> null);

      assertThat(denialOf(decide(request -> Verdict.delegate("humans"), gate, asking())))
          .contains("humans", "gave no answer");
    }

    @Test
    void a_delegate_that_throws_denies() {
      var gate =
          humans(request -> {
            throw new IllegalStateException("the desk is down");
          });

      assertThat(denialOf(decide(request -> Verdict.delegate("humans"), gate, asking())))
          .contains("the desk is down");
    }
  }

  @Nested
  @DisplayName("putting one together")
  class Building {

    @Test
    void an_enricher_without_an_engine_is_refused_at_construction() {
      assertThatThrownBy(() -> new PolicyEnricher(null))
          .isInstanceOf(NullPointerException.class)
          .hasMessageContaining("engine");
    }

    @Test
    @DisplayName("registering a name twice is refused, never silently overwritten")
    void two_approvers_cannot_share_a_name() {
      Approver strict = request -> Awaited.ready(ApprovalResult.denied("no"));
      Approver lenient = request -> Awaited.ready(ApprovalResult.approved());

      assertThatThrownBy(() ->
              PolicyApprover.of(
                  policy -> policy.delegate("review", strict).delegate("review", lenient)))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("already registered");
    }

    @Test
    @DisplayName("the allowlist is a copy, so it cannot be widened after the gate is built")
    void adding_to_the_map_afterwards_reaches_nothing() {
      Map<String, Approver> registry = new java.util.HashMap<>();
      registry.put("humans", r -> Awaited.ready(ApprovalResult.approved()));
      var gate = new PolicyApprover(registry);

      // Whoever holds the map must not be able to widen a gate that was already built.
      registry.put("sneaky", r -> Awaited.ready(ApprovalResult.approved()));

      assertThat(denialOf(decide(request -> Verdict.delegate("sneaky"), gate, asking())))
          .contains("sneaky", "not registered");
    }
  }

  @Nested
  @DisplayName("saying that the gate broke")
  class Lines {

    private final Logger logger = (Logger) LoggerFactory.getLogger(PolicyApprover.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    @BeforeEach
    void listen() {
      logged.start();
      logger.addAppender(logged);
    }

    @AfterEach
    void forget() {
      logger.detachAppender(logged);
    }

    private void names_the_call(PolicyEngine engine, Map<String, Approver> delegates) {
      ApprovalRequest request = asking();

      decide(engine, new PolicyApprover(delegates), request);

      names(request);
    }

    private void names(ApprovalRequest request) {
      assertThat(logged.list)
          .singleElement()
          .satisfies(line ->
              assertThat(line.getFormattedMessage())
                  .contains("watchman", request.agentId().value().toString(), "prune_images"));
    }

    @Test
    void a_request_with_no_verdict_names_the_enricher_to_give() {
      ApprovalRequest request = asking();

      nobodyNamed().approve(request);

      names(request);
      assertThat(logged.list.getFirst().getLevel()).isEqualTo(Level.ERROR);
      assertThat(logged.list.getFirst().getFormattedMessage()).contains("PolicyEnricher");
    }

    @Test
    void an_engine_that_throws_is_not_caught_to_be_logged() {
      var enricher =
          new PolicyEnricher(request -> {
            throw new IllegalStateException("down");
          });
      ApprovalRequest request = asking();

      assertThatThrownBy(() -> enricher.enrich(request)).isInstanceOf(IllegalStateException.class);
      assertThat(logged.list).isEmpty();
    }

    @Test
    void a_delegate_that_is_not_registered() {
      names_the_call(request -> new Verdict.Delegate("nobody", none()), Map.of());
    }

    @Test
    void a_delegate_with_no_answer() {
      names_the_call(
          request -> new Verdict.Delegate("humans", none()), Map.of("humans", request -> null));
    }

    @Test
    void a_delegate_that_throws() {
      names_the_call(
          request -> new Verdict.Delegate("humans", none()),
          Map.of(
              "humans",
              request -> {
                throw new IllegalStateException("down");
              }));
    }

    private ObjectNode none() {
      return JsonNodeFactory.instance.objectNode();
    }
  }
}
