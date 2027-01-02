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
package org.jwcarman.nessy.examples.chatweb;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jwcarman.nessy.test.ScriptedModel;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;

/** What this example's tests need of a model beyond {@link ScriptedModel}. */
final class Scripts {

  private Scripts() {}

  /** What the person said in the turn under way. */
  static String said(InferenceContext context) {
    return context.activeTurn().input().stream()
        .map(block -> block instanceof Block.Text(String text) ? text : "")
        .reduce("", String::concat);
  }

  /**
   * Answers every turn with {@code text}, but holds a turn whose input contains one of the words
   * until that word's latch opens, so a test can send more while a turn is in progress.
   */
  static ScriptedModel holding(Map<String, CountDownLatch> holds, String text) {
    return ScriptedModel.of(context -> {
      String said = said(context);
      holds.forEach((word, release) -> {
        if (said.contains(word)) {
          await(release);
        }
      });
      return ScriptedModel.answers(text);
    });
  }

  private static void await(CountDownLatch release) {
    try {
      release.await(30, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while held", e);
    }
  }
}
