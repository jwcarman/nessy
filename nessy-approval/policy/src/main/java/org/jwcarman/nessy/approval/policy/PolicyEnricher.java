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

import java.util.Objects;
import org.jwcarman.nessy.api.tool.ApprovalEnricher;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import tools.jackson.databind.JsonNode;

/**
 * Asks a {@link PolicyEngine} about a call, and adds its {@link Verdict} to the request's evidence,
 * along with whatever evidence a {@link Verdict.Delegate} carries. A {@link PolicyApprover} carries
 * the verdict out.
 *
 * <pre>{@code
 * harness
 *     .enricher(new PolicyEnricher(opa))
 *     .tool(payments, PolicyApprover.of(policy -> policy.delegate("humans", desk)));
 * }</pre>
 *
 * <p>A policy's own evidence takes the place of nothing: it may not have a name that is already on
 * the request, or the verdict's.
 *
 * <p>An engine that throws, or gives no verdict, throws out of {@link #enrich}, as does evidence
 * with a name that is taken: a harness tries the request three times and then does not approve the
 * call.
 */
public final class PolicyEnricher implements ApprovalEnricher {

  private final PolicyEngine engine;

  public PolicyEnricher(PolicyEngine engine) {
    this.engine = Objects.requireNonNull(engine, "engine must not be null");
  }

  /**
   * Asks the engine, and records its verdict.
   *
   * @throws IllegalStateException if the engine gives no verdict, if a verdict is already on the
   *     request, as one policy decides a call, or if the policy's own evidence has a name that is
   *     taken
   */
  @Override
  public void enrich(ApprovalRequest request) {
    if (request.evidence(RecordedVerdict.NAME).isPresent()) {
      throw new IllegalStateException(
          "a policy's verdict is already on the request: one policy decides a call");
    }
    Verdict verdict = engine.decide(request);
    if (verdict == null) {
      throw new IllegalStateException("the policy engine returned no verdict");
    }
    if (verdict instanceof Verdict.Delegate delegate) {
      // Whatever the policy attached -- a term, a ticket -- so the delegate reads what it knows.
      delegate.evidence().properties().forEach(f -> add(request, f.getKey(), f.getValue()));
    }
    RecordedVerdict.record(request, verdict);
  }

  /** Adds a policy's own evidence, which takes the place of nothing. */
  private static void add(ApprovalRequest request, String name, JsonNode value) {
    if (RecordedVerdict.NAME.equals(name) || request.evidence(name).isPresent()) {
      throw new IllegalStateException(
          "a policy's evidence may not be named \"%s\": that name is taken".formatted(name));
    }
    request.evidence(name, value);
  }
}
