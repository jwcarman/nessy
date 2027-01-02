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

import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import org.jwcarman.varve.Block;

/**
 * How an input becomes something a model can read.
 *
 * <p>It runs when an input is sent, and if that fails, the sender is thrown to and nothing is
 * saved. It runs again when the input's turn begins, and if it fails then, that turn ends as
 * failed. It may run inside a transaction, so it should format and not fetch.
 *
 * @param <I> the input
 */
@FunctionalInterface
public interface InputRenderer<I> {

  List<Block.InputContent> render(I input);

  /** For an input whose string is what the model should read. */
  static <I> InputRenderer<I> asString() {
    return input -> List.of(new Block.Text(String.valueOf(input)));
  }

  /** For an input that is shown as one piece of text. */
  static <I> InputRenderer<I> text(Function<? super I, String> text) {
    Objects.requireNonNull(text, "text");
    return input -> List.of(new Block.Text(text.apply(input)));
  }
}
