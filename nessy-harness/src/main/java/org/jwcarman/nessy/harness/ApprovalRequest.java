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

import java.time.Instant;
import java.util.Objects;
import org.jwcarman.varve.Block;

/**
 * An agent wants to make this call.
 *
 * @param idempotencyKey names the call, and is what an answer is given against
 * @param deadline after this, nobody having answered counts as a denial
 */
public record ApprovalRequest(
    AgentType agentType,
    AgentId agentId,
    IdempotencyKey idempotencyKey,
    Block.ToolCall call,
    Instant deadline) {

  public ApprovalRequest {
    Objects.requireNonNull(agentType, "agentType");
    Objects.requireNonNull(agentId, "agentId");
    Objects.requireNonNull(idempotencyKey, "idempotencyKey");
    Objects.requireNonNull(call, "call");
    Objects.requireNonNull(deadline, "deadline");
  }
}
