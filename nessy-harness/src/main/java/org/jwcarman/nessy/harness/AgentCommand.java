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

/** What an agent can be told. */
@JsonTypeInfo(use = JsonTypeInfo.Id.SIMPLE_NAME)
sealed interface AgentCommand {

  record Begin(List<Block.InputContent> input) implements AgentCommand {
    public Begin {
      input = List.copyOf(input);
    }
  }

  /**
   * @param step which model call this answers
   * @param keys one for each tool call in the result, in order
   */
  record HearModel(int step, InferenceResult result, List<IdempotencyKey> keys)
      implements AgentCommand {
    public HearModel {
      keys = List.copyOf(keys);
    }
  }

  record GiveUpOnModel(int step, String reason) implements AgentCommand {}

  record Decide(IdempotencyKey key, ApprovalResult result) implements AgentCommand {}

  record Finish(IdempotencyKey key, ToolResult result) implements AgentCommand {}

  record Lose(IdempotencyKey key) implements AgentCommand {}

  record Abort(String reason) implements AgentCommand {}
}
