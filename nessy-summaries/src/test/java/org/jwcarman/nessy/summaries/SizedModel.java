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
package org.jwcarman.nessy.summaries;

import java.util.List;
import java.util.OptionalInt;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceNarrator;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.Usage;

/** A model that answers, and says each call was as big as what it was shown. */
final class SizedModel implements InferenceProvider {

  final List<InferenceContext> shown = new CopyOnWriteArrayList<>();

  /** Whether it says how big a call was. A vendor may stop. */
  volatile boolean reporting = true;

  @Override
  public String vendor() {
    return "script";
  }

  @Override
  public void validate(InferenceOptions options) {
    // It takes anything.
  }

  @Override
  public InferenceResult infer(InferenceContext context, InferenceOptions options) {
    shown.add(context);
    var none = OptionalInt.empty();
    var usage =
        new Usage(
            "script",
            reporting ? OptionalInt.of(tokens(context)) : none,
            OptionalInt.of(2),
            none,
            none,
            none);
    return new InferenceResult.Answer(List.of(new Block.Text("noted")), usage);
  }

  @Override
  public InferenceResult infer(
      InferenceContext context, InferenceOptions options, InferenceNarrator narrator) {
    return infer(context, options);
  }

  private static int tokens(InferenceContext context) {
    int characters = context.instructions().length();
    characters += context.summaries().stream().mapToInt(it -> it.text().length()).sum();
    for (Turn turn : context.history()) {
      characters += words(turn).length() + "noted".length();
    }
    return (characters + words(context.activeTurn()).length()) / 4;
  }

  /** What was said to begin the turn. */
  static String words(Turn turn) {
    return ((Block.Text) turn.input().getFirst()).text();
  }
}
