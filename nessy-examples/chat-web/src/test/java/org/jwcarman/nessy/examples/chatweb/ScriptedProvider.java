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

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceNarrator;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.Usage;

/**
 * A model that answers by looking at where the conversation stands, so it needs no memory of its
 * own and a test can run as many agents through it as it likes.
 */
final class ScriptedProvider implements InferenceProvider {

  private static final Usage USAGE = Usage.unreported("script");

  private final Function<InferenceContext, InferenceResult> script;

  ScriptedProvider(Function<InferenceContext, InferenceResult> script) {
    this.script = script;
  }

  static InferenceResult answer(String text) {
    return new InferenceResult.Answer(List.of(new Block.Text(text)), USAGE);
  }

  /** Says it will send something, and asks for one tool. */
  static InferenceResult asking(String callId, String tool, String arguments) {
    return new InferenceResult.ToolCalls(
        List.of(
            new Block.Commentary("I will send that."), new Block.ToolCall(callId, tool, arguments)),
        USAGE);
  }

  static InferenceResult refusal(String reason) {
    return new InferenceResult.Refusal(reason, USAGE);
  }

  static InferenceResult failure(String reason) {
    return new InferenceResult.Failure(InferenceResult.Failure.Kind.PERMANENT, reason, USAGE);
  }

  /** What the person said in the turn under way. */
  static String said(InferenceContext context) {
    return context.activeTurn().input().stream()
        .map(block -> block instanceof Block.Text(String text) ? text : "")
        .reduce("", String::concat);
  }

  /** Asks for one tool the first time it is consulted in a turn, and answers once it has run. */
  static InferenceProvider callingOnce(String callId, String tool, String arguments, String then) {
    return new ScriptedProvider(context ->
        context.activeTurn().exchanges().isEmpty()
            ? asking(callId, tool, arguments)
            : answer(then));
  }

  /**
   * Answers every turn with {@code text}, but holds a turn whose input contains one of the words
   * until that word's latch opens, so a test can send more while a turn is in progress.
   */
  static InferenceProvider holding(Map<String, CountDownLatch> holds, String text) {
    return new ScriptedProvider(context -> {
      String said = said(context);
      holds.forEach((word, release) -> {
        if (said.contains(word)) {
          await(release);
        }
      });
      return answer(text);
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
    return script.apply(context);
  }

  @Override
  public InferenceResult infer(
      InferenceContext context, InferenceOptions options, InferenceNarrator narrator) {
    return script.apply(context);
  }
}
