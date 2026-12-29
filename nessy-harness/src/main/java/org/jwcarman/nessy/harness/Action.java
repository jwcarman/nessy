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
import org.jwcarman.varve.ToolResult;

/** A tool call, and how far it has got. */
record Action(IdempotencyKey key, Block.ToolCall call, Progress progress) {

  @JsonTypeInfo(use = JsonTypeInfo.Id.SIMPLE_NAME)
  sealed interface Progress {
    /** Waiting for an approval. */
    record Asked() implements Progress {}

    /** Approved, and being made. */
    record Running() implements Progress {}

    /** Nobody will ever say whether it was done. */
    record Lost() implements Progress {}

    record Over(ToolResult result) implements Progress {}
  }

  Action now(Progress next) {
    return new Action(key, call, next);
  }

  /** Nothing more will be heard of it. */
  boolean isSettled() {
    return progress instanceof Progress.Over || progress instanceof Progress.Lost;
  }

  /** What the model is told, even if the turn ends before there is a result. */
  ToolResult result() {
    return switch (progress) {
      case Progress.Over(ToolResult result) -> result;
      case Progress.Asked() -> ToolResult.failed(call, "Not done: the turn ended first.");
      case Progress.Running(), Progress.Lost() ->
          ToolResult.failed(call, "Nobody knows whether this was done.");
    };
  }
}
