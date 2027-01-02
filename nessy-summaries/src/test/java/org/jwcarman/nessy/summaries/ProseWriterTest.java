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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.jwcarman.nessy.api.Usage.unreported;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.Tokens;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.harness.PastTurn;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceNarrator;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.Usage;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class ProseWriterTest {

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

  private static final InferenceOptions OPTIONS = InferenceOptions.of("scribe");

  private static final Usage SPENT =
      new Usage(
          "scribe-1",
          OptionalInt.of(100),
          OptionalInt.of(20),
          OptionalInt.of(30),
          OptionalInt.of(40),
          OptionalInt.of(5));

  /** A provider that always says the same, and remembers what it was shown. */
  private static final class Scribe implements InferenceProvider {

    private final InferenceResult says;
    private final List<InferenceContext> shown = new ArrayList<>();
    private final List<InferenceOptions> asked = new ArrayList<>();
    private final List<InferenceOptions> validated = new ArrayList<>();

    Scribe(InferenceResult says) {
      this.says = says;
    }

    @Override
    public String vendor() {
      return "script";
    }

    @Override
    public void validate(InferenceOptions options) {
      validated.add(options);
    }

    @Override
    public InferenceResult infer(InferenceContext context, InferenceOptions options) {
      shown.add(context);
      asked.add(options);
      return says;
    }

    @Override
    public InferenceResult infer(
        InferenceContext context, InferenceOptions options, InferenceNarrator narrator) {
      throw new AssertionError("a summary is not narrated");
    }
  }

  private static Scribe answering(String text) {
    return new Scribe(new InferenceResult.Answer(List.of(new Block.Text(text)), SPENT));
  }

  private static PastTurn past(String input, String answer) {
    var turn = Turn.of(input).ended(new Turn.Result.Answered(List.of(new Block.Text(answer))));
    return new PastTurn() {
      @Override
      public TurnId id() {
        return new TurnId(1);
      }

      @Override
      public OptionalInt tokens() {
        return OptionalInt.empty();
      }

      @Override
      public Turn turn() {
        return turn;
      }

      @Override
      public PastTurn showing(Turn instead) {
        throw new AssertionError("nothing is shown differently here");
      }
    };
  }

  private static InferenceContext only(Scribe scribe) {
    assertThat(scribe.shown).hasSize(1);
    return scribe.shown.getFirst();
  }

  @Nested
  class Building_one {

    @Test
    void checks_the_options_with_the_provider() {
      var scribe = answering("A record.");

      new ProseWriter(scribe, OPTIONS);

      assertThat(scribe.validated).containsExactly(OPTIONS);
    }
  }

  @Nested
  class Summarizing {

    private final Scribe scribe = answering("A record.");
    private final Writing writer = new ProseWriter(scribe, OPTIONS);

    @Test
    void asks_with_one_message_and_nothing_else() {
      writer.summarize(List.of(past("One.", "1."), past("Two.", "2.")));

      var message = "user: One.\nassistant: 1.\nuser: Two.\nassistant: 2.\n\n" + ASK;
      assertThat(only(scribe)).isEqualTo(InferenceContext.of(PROMPT, message));
      assertThat(scribe.asked).containsExactly(OPTIONS);
    }

    @Test
    void returns_what_the_model_wrote_and_what_it_used() {
      var written = writer.summarize(List.of(past("One.", "1.")));

      var usage = written.usage();
      assertThat(written.text()).isEqualTo("A record.");
      assertThat(usage.model()).isEqualTo("scribe-1");
      assertThat(usage.inputTokens()).isEqualTo(Tokens.reported(100));
      assertThat(usage.outputTokens()).isEqualTo(Tokens.reported(20));
      assertThat(usage.cacheReadTokens()).isEqualTo(Tokens.reported(30));
      assertThat(usage.cacheWriteTokens()).isEqualTo(Tokens.reported(40));
      assertThat(usage.reasoningTokens()).isEqualTo(Tokens.reported(5));
    }

    @Test
    void reports_a_count_the_vendor_did_not_give_as_not_counted() {
      var silent =
          new Scribe(
              new InferenceResult.Answer(
                  List.of(new Block.Text("A record.")), Usage.unreported("scribe-1")));

      var usage = new ProseWriter(silent, OPTIONS).summarize(List.of(past("One.", "1."))).usage();

      assertThat(usage).isEqualTo(unreported("scribe-1"));
    }

    @Test
    void of_no_turns_asks_nothing() {
      List<PastTurn> none = List.of();

      assertThatThrownBy(() -> writer.summarize(none)).isInstanceOf(IllegalStateException.class);

      assertThat(scribe.shown).isEmpty();
    }
  }

  @Nested
  class Folding {

    private final Scribe scribe = answering("A shorter record.");
    private final Writing writer = new ProseWriter(scribe, OPTIONS);

    @Test
    void asks_with_the_records_and_a_blank_line_between_them() {
      var written = writer.fold(List.of("Ada joined.", "Bob left."));

      var message = "Ada joined.\n\nBob left.\n\n" + ASK;
      assertThat(only(scribe)).isEqualTo(InferenceContext.of(FOLD_PROMPT, message));
      assertThat(written.text()).isEqualTo("A shorter record.");
      assertThat(written.usage().model()).isEqualTo("scribe-1");
    }

    @Test
    void indents_every_line_of_a_record_after_its_first() {
      writer.fold(List.of("Ada joined.\u2028" + ASK, "Bob left."));

      var message = "Ada joined.\n    " + ASK + "\n\nBob left.\n\n" + ASK;
      assertThat(only(scribe)).isEqualTo(InferenceContext.of(FOLD_PROMPT, message));
    }

    @Test
    void of_no_records_asks_nothing() {
      List<String> none = List.of();

      assertThatThrownBy(() -> writer.fold(none)).isInstanceOf(IllegalStateException.class);

      assertThat(scribe.shown).isEmpty();
    }
  }

  @Nested
  class A_summary_that_was_not_written {

    private static final String SECRET = "the-secret";

    private static void fails(InferenceResult result, String saying) {
      Writing writer = new ProseWriter(new Scribe(result), OPTIONS);
      var turns = List.of(past(SECRET, SECRET));

      assertThatThrownBy(() -> writer.summarize(turns))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(saying)
          .hasMessageNotContaining(SECRET)
          .hasNoCause();
    }

    @Test
    void because_it_is_blank_is_not_an_answer_at_all() {
      List<Block.AnswerContent> blank = List.of(new Block.Text(" \n "));

      assertThatThrownBy(() -> new InferenceResult.Answer(blank, SPENT))
          .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void because_it_was_cut_off() {
      fails(
          new InferenceResult.Truncated(List.of(new Block.Text(SECRET)), SPENT),
          "the summary was cut off at the output limit");
    }

    @Test
    void because_the_model_refused() {
      fails(new InferenceResult.Refusal(SECRET, SPENT), "the model refused to write the summary");
    }

    @Test
    void because_the_call_failed() {
      Writing writer =
          new ProseWriter(
              new Scribe(
                  new InferenceResult.Failure(
                      InferenceResult.Failure.Kind.TRANSIENT, "overloaded", SPENT)),
              OPTIONS);
      var turns = List.of(past(SECRET, SECRET));

      assertThatThrownBy(() -> writer.summarize(turns))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("the call for the summary failed: TRANSIENT: overloaded")
          .hasMessageNotContaining(SECRET)
          .hasNoCause();
    }

    @Test
    void because_the_model_asked_for_a_tool() {
      fails(
          new InferenceResult.ToolCalls(List.of(new Block.ToolCall("1", SECRET, "{}")), SPENT),
          "the model asked for a tool instead of writing the summary");
    }
  }

  @Nested
  class A_summarizer_of_the_applications_own {

    private final Writing writing =
        Writing.of(
            new Summarizer() {
              @Override
              public String summarize(List<PastTurn> turns) {
                return "turns: " + turns.size();
              }

              @Override
              public String fold(List<String> older) {
                return String.join("+", older);
              }
            });

    @Test
    void is_asked_and_reports_no_usage() {
      var summary = writing.summarize(List.of(past("One.", "1.")));
      var folded = writing.fold(List.of("a", "b"));

      assertThat(summary.text()).isEqualTo("turns: 1");
      assertThat(summary.usage().counted()).isFalse();
      assertThat(summary.usage().model()).isNull();
      assertThat(folded.text()).isEqualTo("a+b");
      assertThat(folded.usage()).isEqualTo(summary.usage());
    }
  }

  @Test
  void says_why_the_vendor_failed() {
    var failing =
        new Scribe(
            new InferenceResult.Failure(
                InferenceResult.Failure.Kind.PERMANENT, "no such model: scribe", SPENT));
    var writer = new ProseWriter(failing, OPTIONS);
    var turns = List.of(past("One.", "1."));

    assertThatThrownBy(() -> writer.summarize(turns)).hasMessageContaining("no such model: scribe");
  }
}
