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

import java.util.Arrays;
import java.util.List;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.InferenceResult.Failure.Kind;
import org.jwcarman.varve.Usage;

/** Ready-made values for tests. */
final class Samples {

  static final Usage USAGE = Usage.unreported("some-model");
  static final List<Block.InputContent> INPUT = List.of(new Block.Text("hello"));

  private Samples() {}

  static InferenceResult.Answer answer(String text) {
    return new InferenceResult.Answer(List.of(new Block.Text(text)), USAGE);
  }

  static InferenceResult.ToolCalls calls(Block.ToolCall... calls) {
    return new InferenceResult.ToolCalls(Arrays.asList(calls), USAGE);
  }

  static InferenceResult.Failure failure(Kind kind) {
    return new InferenceResult.Failure(kind, "the vendor is down", USAGE);
  }

  static InferenceResult.Refusal refusal() {
    return new InferenceResult.Refusal("no", USAGE);
  }
}
