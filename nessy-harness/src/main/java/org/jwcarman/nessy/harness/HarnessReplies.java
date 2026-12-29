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

import java.util.Map;
import java.util.Objects;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.api.tool.ReplyOutcome;

/** Gives an answer to whichever kind of agent asked. */
record HarnessReplies(Map<AgentType, RunningTellHarness<?>> harnesses) implements Replies {

  @Override
  public ReplyOutcome approve(
      AgentType type, AgentId id, IdempotencyKey key, ApprovalResult result) {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(result, "result");
    var harness = harnesses.get(Objects.requireNonNull(type, "type"));
    if (harness == null) {
      throw new IllegalArgumentException("there is no agent type " + type.value());
    }
    return harness.approve(id, key, result)
        ? new ReplyOutcome.Applied()
        : new ReplyOutcome.Ignored();
  }
}
