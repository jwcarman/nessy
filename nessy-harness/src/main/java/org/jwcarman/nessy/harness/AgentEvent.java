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

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import java.util.List;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.ToolResult;

/** What has happened to an agent. */
@JsonTypeInfo(use = JsonTypeInfo.Id.SIMPLE_NAME)
sealed interface AgentEvent {

  record Began(List<Block.InputContent> input) implements AgentEvent {
    public Began {
      input = List.copyOf(input);
    }
  }

  /** Everything the model said, and what it cost. */
  record ModelHeard(int step, InferenceResult result, List<IdempotencyKey> keys)
      implements AgentEvent {
    public ModelHeard {
      keys = List.copyOf(keys);
    }
  }

  record Decided(IdempotencyKey key, ApprovalResult result) implements AgentEvent {}

  record Finished(IdempotencyKey key, ToolResult result) implements AgentEvent {}

  record CallLost(IdempotencyKey key) implements AgentEvent {}

  record TurnFailed(String reason) implements AgentEvent {}
}
