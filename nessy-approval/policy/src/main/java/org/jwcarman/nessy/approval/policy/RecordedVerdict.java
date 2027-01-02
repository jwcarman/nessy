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

import java.util.Optional;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The verdict as it is on a request, from {@link PolicyEnricher} to {@link PolicyApprover}. A
 * delegate's own evidence is not part of it.
 */
final class RecordedVerdict {

  /** The verdict's name in the request's evidence. */
  static final String NAME = "policy.verdict";

  private static final String EFFECT = "effect";
  private static final String APPROVE = "approve";
  private static final String DENY = "deny";
  private static final String DELEGATE = "delegate";
  private static final String REASON = "reason";
  private static final String TO = "to";

  private RecordedVerdict() {}

  static void record(ApprovalRequest request, Verdict verdict) {
    ObjectNode recorded = JsonNodeFactory.instance.objectNode();
    switch (verdict) {
      case Verdict.Approve() -> recorded.put(EFFECT, APPROVE);
      case Verdict.Deny(var reason) -> recorded.put(EFFECT, DENY).put(REASON, reason);
      case Verdict.Delegate delegate -> recorded.put(EFFECT, DELEGATE).put(TO, delegate.to());
    }
    request.evidence(NAME, recorded);
  }

  /** The verdict on the request, if there is one that can be read. */
  static Optional<Verdict> on(ApprovalRequest request) {
    return request.evidence(NAME).flatMap(RecordedVerdict::read);
  }

  private static Optional<Verdict> read(JsonNode recorded) {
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
}
