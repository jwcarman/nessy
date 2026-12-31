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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceNarrator;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.InferenceResult;

/** A model that answers from a function of what it is shown, and remembers all of it. */
final class ScriptedModel implements InferenceProvider {

  private final Function<InferenceContext, InferenceResult> script;
  final List<InferenceContext> shown = new CopyOnWriteArrayList<>();
  final List<InferenceOptions> asked = new CopyOnWriteArrayList<>();
  final List<InferenceNarrator> narrators = new CopyOnWriteArrayList<>();
  private Consumer<InferenceNarrator> pieces = narrator -> {};

  ScriptedModel(Function<InferenceContext, InferenceResult> script) {
    this.script = script;
  }

  /** What it tells a narrator, each time it is given one. */
  ScriptedModel writing(Consumer<InferenceNarrator> written) {
    this.pieces = written;
    return this;
  }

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
    asked.add(options);
    return script.apply(context);
  }

  @Override
  public InferenceResult infer(
      InferenceContext context, InferenceOptions options, InferenceNarrator narrator) {
    narrators.add(narrator);
    pieces.accept(narrator);
    return infer(context, options);
  }
}
