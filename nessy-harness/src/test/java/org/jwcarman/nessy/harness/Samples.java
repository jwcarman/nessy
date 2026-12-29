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
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.InferenceResult.Failure.Kind;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.Usage;

/** Ready-made values for tests. */
final class Samples {

  static final Usage USAGE = Usage.unreported("some-model");
  static final List<Block.InputContent> INPUT = List.of(new Block.Text("hello"));
  static final IdempotencyKey FIRST = key(1);
  static final IdempotencyKey SECOND = key(2);
  static final Block.ToolCall READ = new Block.ToolCall("call-1", "read", "{\"id\":7}");
  static final Block.ToolCall PAY = new Block.ToolCall("call-2", "pay", "{\"cents\":1}");

  private Samples() {}

  static IdempotencyKey key(int n) {
    return new IdempotencyKey(new UUID(0, n));
  }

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

  static InferenceResult.Truncated truncated() {
    return new InferenceResult.Truncated(List.of(new Block.Text("Te")), USAGE);
  }

  /** A turn that has been through this many rounds of tool calls and is not over. */
  static Turn turnAfter(int rounds) {
    Turn turn = Turn.of(INPUT);
    for (int round : IntStream.range(0, rounds).toArray()) {
      var call = new Block.ToolCall("round-" + round, "read", "{}");
      turn = turn.with(new Exchange(List.of(call), List.of(ToolResult.of(call, "ok")), List.of()));
    }
    return turn;
  }

  /** A turn holding every kind of block. */
  static Turn everything(Turn.Result result) {
    var picture = Block.Media.of("image/png", new byte[] {1, 2}).named("chart.png");
    var text = new Block.Text("text");
    var vendorData = new Block.VendorData("some-vendor", "secret");
    var commentary = new Block.Commentary("Let me look.");
    var ambient = List.of(new Section("clock", "Noon."));
    var exchange =
        new Exchange(
            List.of(vendorData, commentary, READ, PAY),
            List.of(
                ToolResult.of(READ, List.of(text, picture)), ToolResult.failed(PAY, "no money")),
            ambient);
    return new Turn(
        List.of(text, picture), ambient, List.of(exchange), Optional.ofNullable(result));
  }
}
