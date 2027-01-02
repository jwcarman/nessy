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
import java.util.Objects;
import java.util.OptionalInt;
import java.util.stream.Collectors;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.harness.PastTurn;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.InferenceResult;

/**
 * Has a model write the summaries, as prose.
 *
 * <p>What is to be summarized goes in as plain text in one message, with no tools and no history. A
 * model that is shown tool calls and offered no tools may answer nothing; written out as lines, a
 * call is something it reads rather than something it is expected to continue.
 *
 * <p>A summary that is cut off, refused or failed is an {@link IllegalStateException}, which says
 * which of these happened. It quotes nothing, except that a failed call also has the vendor's own
 * reason. An answer always holds words, so a model that wrote none is a failed call.
 */
final class ProseWriter implements Writing {

  /** What the model is told when it summarizes turns. */
  private static final String PROMPT =
      """
      You are writing the record of one part of a longer conversation. It will be shown in place of that
      part, and it is the only trace of it that is kept in view, so it must stand alone.

      Keep what a reader would need in order to continue:
      - who said or did what, with names, places, numbers, identifiers and dates exactly as given
      - decisions made, and what they were made for
      - commitments and obligations, in either direction, and how things turned out
      - questions raised that are still open

      Work out actual dates when someone says "yesterday" or "last week" and the date is known. Do not
      narrate, and do not describe the conversation as a conversation. Keep exact values: a name, a
      number or an identifier is worth more than a sentence about it.
      """;

  /** What the model is told when it folds summaries into one. */
  private static final String FOLD_PROMPT =
      """
      You are given the records of several earlier parts of one long conversation, oldest first. Write one
      shorter record that will be shown in place of them. It is the only trace of them that is kept in view.

      Use at most 1,200 words. Keep it in order of time. Keep what may still matter: who people are, what was
      decided and why, promises not yet kept, questions still open, and the exact names, numbers, identifiers
      and dates that go with them. Leave out what is settled and has no bearing on anything later. Do not
      describe the conversation as a conversation.
      """;

  private static final String ASK = "Write the record of everything above now.";

  private final InferenceProvider provider;
  private final InferenceOptions options;

  ProseWriter(InferenceProvider provider, InferenceOptions options) {
    this.provider = Objects.requireNonNull(provider, "provider must not be null");
    this.options = Objects.requireNonNull(options, "options must not be null");
    provider.validate(options);
  }

  @Override
  public Text summarize(List<PastTurn> turns) {
    if (turns.isEmpty()) {
      throw new IllegalStateException("there are no turns to summarize");
    }
    // The text ends with a line break, so this leaves a blank line before the ask.
    return write(PROMPT, TurnText.of(turns.stream().map(PastTurn::turn).toList()) + "\n" + ASK);
  }

  @Override
  public Text fold(List<String> older) {
    if (older.isEmpty()) {
      throw new IllegalStateException("there are no summaries to fold");
    }
    var records = older.stream().map(TurnText::indented).collect(Collectors.joining("\n\n"));
    return write(FOLD_PROMPT, records + "\n\n" + ASK);
  }

  private Text write(String instructions, String message) {
    var result = provider.infer(InferenceContext.of(instructions, message), options);
    return switch (result) {
      case InferenceResult.Answer answer -> new Text(answer.text(), usage(answer));
      case InferenceResult.Truncated _ ->
          throw new IllegalStateException("the summary was cut off at the output limit");
      case InferenceResult.Refusal _ ->
          throw new IllegalStateException("the model refused to write the summary");
      case InferenceResult.Failure failure ->
          throw new IllegalStateException(
              "the call for the summary failed: " + failure.kind() + ": " + failure.reason());
      case InferenceResult.ToolCalls _ ->
          throw new IllegalStateException(
              "the model asked for a tool instead of writing the summary");
    };
  }

  private static Usage usage(InferenceResult result) {
    var spent = result.usage();
    return new Usage(
        spent.model(),
        count(spent.input()),
        count(spent.output()),
        count(spent.cacheRead()),
        count(spent.cacheWrite()),
        count(spent.reasoning()));
  }

  private static Integer count(OptionalInt tokens) {
    return tokens.isPresent() ? tokens.getAsInt() : null;
  }
}
