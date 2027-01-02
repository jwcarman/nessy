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
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * An {@link Approver} that carries out the {@link Verdict} of a {@link PolicyEngine}. A {@link
 * PolicyEnricher} asks the engine, and this acts on what it added to the request:
 *
 * <pre>{@code
 * harness
 *     .enricher(new PolicyEnricher(opa))
 *     .tool(payments, PolicyApprover.of(policy -> policy.delegate("humans", desk)));
 * }</pre>
 *
 * <p>It holds no engine, so a request without a verdict is denied. What it does hold is the
 * approvers a policy may name.
 *
 * <h2>A failure never allows</h2>
 *
 * A control that did not answer is not a control that said yes. A request without a verdict, a name
 * that resolves to nothing, and a delegate that fails are each a denial AND an error in the log.
 * The log level carries the distinction that matters at 3am: <b>{@code error} means the gate is
 * broken; a denial alone means the gate worked.</b>
 */
public final class PolicyApprover implements Approver {

  private static final Logger LOG = LoggerFactory.getLogger(PolicyApprover.class);

  private final Map<String, Approver> delegates;

  /**
   * Builds one, the way the rest of Nessy builds things.
   *
   * <pre>{@code
   * PolicyApprover gate = PolicyApprover.of(policy -> policy.delegate("humans", desk));
   * }</pre>
   */
  public static PolicyApprover of(Customizer<PolicyApproverConfig> customizer) {
    Objects.requireNonNull(customizer, "customizer must not be null");
    Configured configured = new Configured();
    customizer.customize(configured);
    return new PolicyApprover(configured.delegates);
  }

  /** Collects what {@link #of} was told, and refuses a name twice. */
  private static final class Configured implements PolicyApproverConfig {

    private final Map<String, Approver> delegates = new LinkedHashMap<>();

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
  public PolicyApprover(Map<String, Approver> delegates) {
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

  @Override
  public Awaited<ApprovalResult> approve(ApprovalRequest request) {
    Optional<Verdict> verdict = RecordedVerdict.on(request);
    if (verdict.isEmpty()) {
      LOG.error(
          "[policy] {}/{}, tool {}: there is no verdict to read on the approval request. Give the"
              + " harness or the tool an enricher, as in enricher(new PolicyEnricher(engine))."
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
