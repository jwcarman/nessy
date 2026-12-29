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
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Turn;

/** What an agent needs from the outside world. */
@JsonTypeInfo(use = JsonTypeInfo.Id.SIMPLE_NAME)
sealed interface AgentTask {

  record AskModel(int step) implements AgentTask {}

  record SeekApproval(IdempotencyKey key, Block.ToolCall call) implements AgentTask {}

  record CallTool(IdempotencyKey key, Block.ToolCall call) implements AgentTask {}

  /** Tell whoever listens that this turn is over. */
  record ReportTurn(Turn turn) implements AgentTask {}

  /** Start on the next input, if there is one. */
  record TakeNext() implements AgentTask {}
}
