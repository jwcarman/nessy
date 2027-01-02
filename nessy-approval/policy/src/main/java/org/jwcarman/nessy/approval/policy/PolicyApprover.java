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

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.tool.ApprovalEnricher;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * An {@link Approver} that carries out the {@link Verdict} of a {@link PolicyEngine}. It is also an
 * {@link ApprovalEnricher}, and has to be given as both, because a harness saves and closes a
 * request's evidence before it asks the approver:
 *
 * <pre>{@code
 * .tool(payments, policy, tools -> tools.enricher(policy))
 * }</pre>
 *
 * <p>As an enricher it asks the engine, and adds the verdict to the request, along with whatever
 * evidence a {@link Verdict.Delegate} carries. As an approver it reads the verdict and carries it
 * out. It never asks the engine then, so a request without a verdict is denied. One policy decides
 * a call.
 *
 * <p>Engine-agnostic on purpose: no HTTP, no wire format, no vendor. Everything specific to how a
 * decision is asked for and read lives behind {@link PolicyEngine}.
 *
 * <h2>A failure never allows</h2>
 *
 * A control that did not answer is not a control that said yes. An engine that throws, or gives no
 * verdict, throws out of {@link #enrich}: a harness tries the request three times and then does not
 * approve the call. A request without a verdict, a name that resolves to nothing, and a delegate
 * that fails are each a denial AND an error in the log. The log level carries the distinction that
 * matters at 3am: <b>{@code error} means the gate is broken; a denial alone means the gate
 * worked.</b>
 */
public final class PolicyApprover implements Approver, ApprovalEnricher {

  private static final Logger LOG = LoggerFactory.getLogger(PolicyApprover.class);

  /** Where the verdict lands on the request, from {@link #enrich} to {@link #approve}. */
  static final String VERDICT = "policy.verdict";

  private static final String EFFECT = "effect";
  private static final String APPROVE = "approve";
  private static final String DENY = "deny";
  private static final String DELEGATE = "delegate";
  private static final String REASON = "reason";
  private static final String TO = "to";

  private final PolicyEngine engine;
  private final Map<String, Approver> delegates;

  /**
   * Builds one, the way the rest of Nessy builds things.
   *
   * <pre>{@code
   * PolicyApprover gate = PolicyApprover.of(policy -> policy
   *     .engine(opa)
   *     .delegate("humans", desk));
   *
   * harness.tool(payments, gate, tools -> tools.enricher(gate));
   * }</pre>
   */
  public static PolicyApprover of(Customizer<PolicyApproverConfig> customizer) {
    Objects.requireNonNull(customizer, "customizer must not be null");
    Configured configured = new Configured();
    customizer.customize(configured);
    if (configured.engine == null) {
      throw new IllegalStateException("a policy approver needs an engine: call engine(...)");
    }
    return new PolicyApprover(configured.engine, configured.delegates);
  }

  /** Collects what {@link #create} was told, and refuses a name twice. */
  private static final class Configured implements PolicyApproverConfig {

    private PolicyEngine engine;
    private final Map<String, Approver> delegates = new LinkedHashMap<>();

    @Override
    public PolicyApproverConfig engine(PolicyEngine engine) {
      this.engine = Objects.requireNonNull(engine, "engine must not be null");
      return this;
    }

    @Override
    public PolicyApproverConfig delegate(String name, Approver approver) {
      Objects.requireNonNull(name, "name must not be null");
      Objects.requireNonNull(approver, "approver must not be null");
      // Refused rather than overwritten: replacing a strict reviewer with a lenient one by
      // accident is the kind of change that leaves no trace and weakens a gate silently.
      if (delegates.putIfAbsent(name, approver) != null) {
        throw new IllegalArgumentException("an approver is already registered as \"" + name + "\"");
      }
      return this;
    }
  }

  /**
   * @param delegates the ONLY approvers a policy may name. An allowlist rather than a lookup: given
   *     a registry of everything, a policy could name an approver that always says yes, and the
   *     gate would be one edit to a policy file away from being no gate at all.
   */
  public PolicyApprover(PolicyEngine engine, Map<String, Approver> delegates) {
    this.engine = Objects.requireNonNull(engine, "engine must not be null");
    this.delegates = Map.copyOf(new LinkedHashMap<>(requireNames(delegates)));
  }

  private static Map<String, Approver> requireNames(Map<String, Approver> delegates) {
    Objects.requireNonNull(delegates, "delegates must not be null");
    delegates.forEach((name, approver) -> {
      Objects.requireNonNull(name, "a delegate name must not be null");
      Objects.requireNonNull(approver, "the approver named " + name + " must not be null");
    });
    return delegates;
  }

  /**
   * Asks the engine, and records its verdict.
   *
   * @throws IllegalStateException if the engine gives no verdict, or if a verdict is already on the
   *     request, as this approver could otherwise act on another policy's
   */
  @Override
  public void enrich(ApprovalRequest request) {
    if (request.evidence(VERDICT).isPresent()) {
      throw new IllegalStateException(
          "a policy's verdict is already on the request: one policy decides a call");
    }
    Verdict verdict = engine.decide(request);
    if (verdict == null) {
      throw new IllegalStateException("the policy engine returned no verdict");
    }
    ObjectNode recorded = JsonNodeFactory.instance.objectNode();
    switch (verdict) {
      case Verdict.Approve() -> recorded.put(EFFECT, APPROVE);
      case Verdict.Deny(var reason) -> recorded.put(EFFECT, DENY).put(REASON, reason);
      case Verdict.Delegate(var to, var carried) -> {
        // Whatever the policy attached -- a term, a ticket -- so the delegate reads what it knows.
        carried.properties().forEach(f -> request.evidence(f.getKey(), f.getValue()));
        recorded.put(EFFECT, DELEGATE).put(TO, to);
      }
    }
    // Last, so that nothing the policy attached can take the verdict's place.
    request.evidence(VERDICT, recorded);
  }

  @Override
  public Awaited<ApprovalResult> approve(ApprovalRequest request) {
    Optional<Verdict> verdict = request.evidence(VERDICT).flatMap(PolicyApprover::verdictIn);
    if (verdict.isEmpty()) {
      LOG.error(
          "[policy] {}/{}, tool {}: there is no verdict to read on the approval request. The"
              + " approver must also be given as an enricher, as in tools.enricher(policy)."
              + " Denying.",
          request.agentType().value(),
          request.agentId().value(),
          request.toolName().value());
      return denied("no policy decided this call");
    }
    return switch (verdict.get()) {
      case Verdict.Approve() -> Awaited.ready(ApprovalResult.approved());
      case Verdict.Deny(var reason) -> Awaited.ready(ApprovalResult.denied(reason));
      case Verdict.Delegate delegate -> handOff(request, delegate.to());
    };
  }

  /** The verdict that {@link #enrich} recorded, without what a delegate carried. */
  private static Optional<Verdict> verdictIn(JsonNode recorded) {
    return Optional.ofNullable(
        switch (recorded.path(EFFECT).asString("")) {
          case APPROVE -> Verdict.approve();
          case DENY ->
              recorded.path(REASON).isString()
                  ? Verdict.deny(recorded.path(REASON).asString())
                  : null;
          case DELEGATE ->
              recorded.path(TO).asString("").isBlank()
                  ? null
                  : Verdict.delegate(recorded.path(TO).asString());
          default -> null;
        });
  }

  private Awaited<ApprovalResult> handOff(ApprovalRequest request, String to) {
    Approver approver = delegates.get(to);
    if (approver == null) {
      // Naming something that is not on the allowlist is a policy pointing at a gate that does not
      // exist. That is a broken deployment, not a decision anybody made.
      LOG.error(
          "[policy] {}/{}, tool {}: no approver is registered as \"{}\"; the allowlist is {}."
              + " Denying.",
          request.agentType().value(),
          request.agentId().value(),
          request.toolName().value(),
          to,
          delegates.keySet());
      return denied("the policy delegated to \"" + to + "\", which is not registered");
    }
    try {
      Awaited<ApprovalResult> answer = approver.approve(request);
      if (answer == null) {
        LOG.error(
            "[policy] {}/{}, tool {}: the approver named \"{}\" answered null; denying",
            request.agentType().value(),
            request.agentId().value(),
            request.toolName().value(),
            to);
        return denied("the approver \"" + to + "\" gave no answer");
      }
      return answer;
    } catch (RuntimeException broken) {
      LOG.error(
          "[policy] {}/{}, tool {}: the approver named \"{}\" failed; denying",
          request.agentType().value(),
          request.agentId().value(),
          request.toolName().value(),
          to,
          broken);
      return denied("the approver \"" + to + "\" failed: " + broken.getMessage());
    }
  }

  private static Awaited<ApprovalResult> denied(String reason) {
    return Awaited.ready(ApprovalResult.denied(reason));
  }
}
