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
package org.jwcarman.nessy.test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceNarrator;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Usage;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class ScriptedModelTest {

  private static final InferenceOptions OPTIONS = InferenceOptions.of("script");
  private static final Usage UNREPORTED = Usage.unreported("script");
  private static final Block.ToolCall PAY = new Block.ToolCall("a", "pay", "{\"amount\":1}");
  private static final Block.ToolCall TELL = new Block.ToolCall("b", "tell", "{}");

  private static InferenceContext asked(String input) {
    return InferenceContext.of("You pay bills.", input);
  }

  /** The context of a turn that has made this many rounds of calls. */
  private static InferenceContext after(int rounds) {
    var context = asked("pay it");
    for (int round = 0; round < rounds; round++) {
      var call = new Block.ToolCall("c" + round, "pay", "{}");
      context =
          context.with(
              new Exchange(List.of(call), List.of(ToolResult.of(call, "done")), List.of()));
    }
    return context;
  }

  private static InferenceResult infer(ScriptedModel model, InferenceContext context) {
    return model.infer(context, OPTIONS);
  }

  private static InferenceResult answer(String text) {
    return new InferenceResult.Answer(List.of(new Block.Text(text)), UNREPORTED);
  }

  private static InferenceResult called(Block.ToolCallContent... content) {
    return new InferenceResult.ToolCalls(List.of(content), UNREPORTED);
  }

  private static InferenceResult refusal(String reason) {
    return new InferenceResult.Refusal(reason, UNREPORTED);
  }

  private static InferenceResult failure(String reason) {
    return new InferenceResult.Failure(InferenceResult.Failure.Kind.PERMANENT, reason, UNREPORTED);
  }

  /** Every piece a narrator is told. */
  private static final class Heard implements InferenceNarrator {

    final List<String> text = new ArrayList<>();
    final List<String> thinking = new ArrayList<>();

    @Override
    public void text(String piece) {
      text.add(piece);
    }

    @Override
    public void thinking(String piece) {
      thinking.add(piece);
    }
  }

  @Nested
  class A_provider {

    @Test
    void is_the_vendor_script_and_takes_any_options() {
      var model = ScriptedModel.answers("Paid.");

      model.validate(OPTIONS);

      assertThat(model.vendor()).isEqualTo("script");
    }
  }

  @Nested
  class One_result {

    @Test
    void answers_every_turn_with_the_text() {
      var model = ScriptedModel.answers("Paid.");

      assertThat(infer(model, asked("pay it"))).isEqualTo(answer("Paid."));
      assertThat(infer(model, asked("pay that"))).isEqualTo(answer("Paid."));
      assertThat(infer(model, after(2))).isEqualTo(answer("Paid."));
    }

    @Test
    void gives_a_typed_answer_as_its_json() {
      var model = ScriptedModel.answers("{\"fraud\":true}");

      assertThat(infer(model, asked("check"))).isEqualTo(answer("{\"fraud\":true}"));
    }

    @Test
    void refuses_every_turn() {
      var model = ScriptedModel.refuses("policy");

      assertThat(infer(model, asked("pay it"))).isEqualTo(refusal("policy"));
      assertThat(infer(model, after(1))).isEqualTo(refusal("policy"));
    }

    @Test
    void fails_every_turn_for_good() {
      var model = ScriptedModel.fails("too long");

      assertThat(infer(model, asked("pay it"))).isEqualTo(failure("too long"));
      assertThat(infer(model, after(1))).isEqualTo(failure("too long"));
    }
  }

  @Nested
  class Calls {

    @Test
    void gives_the_ending_to_a_turn_with_more_exchanges_than_steps() {
      var script = ScriptedModel.calls(PAY).thenAnswers("Paid.");

      assertThat(infer(script, after(3))).isEqualTo(answer("Paid."));
    }

    private final ScriptedModel model =
        ScriptedModel.calls("pay", "{\"amount\":1}").thenCalls("tell", "{}").thenAnswers("Paid.");

    @Test
    void calls_a_tool_then_does_each_next_step_numbering_the_calls() {
      assertThat(infer(model, after(0)))
          .isEqualTo(called(new Block.ToolCall("call-1", "pay", "{\"amount\":1}")));
      assertThat(infer(model, after(1)))
          .isEqualTo(called(new Block.ToolCall("call-2", "tell", "{}")));
      assertThat(infer(model, after(2))).isEqualTo(answer("Paid."));
    }

    @Test
    void starts_over_with_each_turn_and_keeps_no_position_of_its_own() {
      infer(model, after(0));
      infer(model, after(1));

      assertThat(infer(model, after(0)))
          .isEqualTo(called(new Block.ToolCall("call-1", "pay", "{\"amount\":1}")));
      assertThat(infer(model, after(2))).isEqualTo(answer("Paid."));
      assertThat(infer(model, after(1)))
          .isEqualTo(called(new Block.ToolCall("call-2", "tell", "{}")));
    }

    @Test
    void sends_whatever_a_model_sends() {
      var commentary = new Block.Commentary("Paying now.");
      var several = ScriptedModel.calls(commentary, PAY, TELL).thenCalls(TELL).thenAnswers("Paid.");

      assertThat(infer(several, after(0))).isEqualTo(called(commentary, PAY, TELL));
      assertThat(infer(several, after(1))).isEqualTo(called(TELL));
    }

    @Test
    void numbers_a_call_by_its_step() {
      var mixed = ScriptedModel.calls(PAY).thenCalls("tell", "{}").thenAnswers("Paid.");

      assertThat(infer(mixed, after(1)))
          .isEqualTo(called(new Block.ToolCall("call-2", "tell", "{}")));
    }

    @Test
    void may_end_in_a_refusal() {
      var ending = ScriptedModel.calls(PAY).thenRefuses("policy");

      assertThat(infer(ending, after(1))).isEqualTo(refusal("policy"));
    }

    @Test
    void may_end_in_a_failure_for_good() {
      var ending = ScriptedModel.calls(PAY).thenFails("too long");

      assertThat(infer(ending, after(1))).isEqualTo(failure("too long"));
    }

    @Test
    void gives_one_beginning_two_endings() {
      var beginning = ScriptedModel.calls(PAY);

      var paid = beginning.thenAnswers("Paid.");
      var longer = beginning.thenCalls(TELL);
      var refused = beginning.thenRefuses("policy");
      var told = longer.thenAnswers("Told.");

      assertThat(infer(paid, after(1))).isEqualTo(answer("Paid."));
      assertThat(infer(refused, after(1))).isEqualTo(refusal("policy"));
      assertThat(infer(told, after(1))).isEqualTo(called(TELL));
    }
  }

  @Nested
  class A_choice {

    @Test
    void does_what_the_model_the_function_returns_would_do() {
      var model =
          ScriptedModel.of(context ->
              context.activeTurn().input().equals(List.of(new Block.Text("money")))
                  ? ScriptedModel.refuses("policy")
                  : ScriptedModel.calls(PAY).thenAnswers("Noted."));

      assertThat(infer(model, asked("money"))).isEqualTo(refusal("policy"));
      assertThat(infer(model, asked("a note"))).isEqualTo(called(PAY));
      assertThat(infer(model, after(1))).isEqualTo(answer("Noted."));
    }

    @Test
    void may_fail_once_and_then_work_and_shows_every_context_itself() {
      var chosen = ScriptedModel.answers("Done.");
      var tries = new ArrayList<InferenceContext>();
      var model =
          ScriptedModel.of(context -> {
            tries.add(context);
            return tries.size() == 1 ? ScriptedModel.fails("down") : chosen;
          });

      assertThat(infer(model, asked("one"))).isEqualTo(failure("down"));
      assertThat(infer(model, asked("two"))).isEqualTo(answer("Done."));
      assertThat(model.shown()).containsExactly(asked("one"), asked("two"));
      assertThat(chosen.shown()).isEmpty();
    }

    @Test
    void may_be_made_of_another_choice() {
      var inner = ScriptedModel.of(_ -> ScriptedModel.answers("Done."));
      var model = ScriptedModel.of(_ -> inner);

      assertThat(infer(model, asked("one"))).isEqualTo(answer("Done."));
      assertThat(model.shown()).hasSize(1);
      assertThat(inner.shown()).isEmpty();
    }
  }

  @Nested
  class What_it_was_shown {

    @Test
    void is_every_context_in_order() {
      var model = ScriptedModel.answers("Paid.");

      infer(model, asked("one"));
      model.infer(asked("two"), OPTIONS, new Heard());

      assertThat(model.shown()).containsExactly(asked("one"), asked("two"));
    }

    @Test
    void is_a_copy_that_cannot_be_changed() {
      var model = ScriptedModel.answers("Paid.");
      infer(model, asked("one"));
      var shown = model.shown();

      infer(model, asked("two"));

      var other = asked("three");
      assertThat(shown).containsExactly(asked("one"));
      assertThatThrownBy(() -> shown.add(other)).isInstanceOf(UnsupportedOperationException.class);
    }
  }

  @Nested
  class A_narrator {

    private final Heard heard = new Heard();

    @Test
    void hears_the_whole_text_of_an_answer_in_one_piece() {
      var result = ScriptedModel.answers("It has been paid.").infer(asked("x"), OPTIONS, heard);

      assertThat(result).isEqualTo(answer("It has been paid."));
      assertThat(heard.text).containsExactly("It has been paid.");
      assertThat(heard.thinking).isEmpty();
    }

    @Test
    void hears_each_commentary_before_the_calls_once() {
      var model =
          ScriptedModel.calls(
                  new Block.Commentary("First."), PAY, new Block.Commentary("Then."), TELL)
              .thenAnswers("Paid.");

      model.infer(asked("x"), OPTIONS, heard);

      assertThat(heard.text).containsExactly("First.", "Then.");
    }

    @Test
    void hears_nothing_of_a_call_a_refusal_or_a_failure() {
      ScriptedModel.calls(PAY).thenAnswers("Paid.").infer(asked("x"), OPTIONS, heard);
      ScriptedModel.refuses("policy").infer(asked("x"), OPTIONS, heard);
      ScriptedModel.fails("down").infer(asked("x"), OPTIONS, heard);

      assertThat(heard.text).isEmpty();
    }
  }
}
