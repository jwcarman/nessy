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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.RENDERER;
import static org.jwcarman.nessy.harness.Harnesses.call;
import static org.jwcarman.nessy.harness.Harnesses.callingThenAnswering;
import static org.jwcarman.nessy.harness.Harnesses.echo;
import static org.jwcarman.nessy.harness.Harnesses.running;
import static org.jwcarman.nessy.harness.Harnesses.tool;
import static org.jwcarman.nessy.harness.Samples.answer;
import static org.jwcarman.nessy.harness.Samples.calls;
import static org.jwcarman.nessy.harness.Samples.refusal;

import java.util.List;
import java.util.OptionalInt;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.harness.Harnesses.Note;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.pawl.TaskPolicy;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.ToolChoice;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.Usage;
import org.jwcarman.varve.tool.ToolSource;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class TellHarnessTest {

  private static final String UNKNOWN =
      "Nobody knows whether this was done. It may have been. Check before trying it again.";

  private final TellHarnessFactory factory = Harnesses.factory();
  private final Turns turns = new Turns();
  private final AgentId agent = AgentId.random();

  @AfterEach
  void close() {
    factory.close();
  }

  private TellHarness<Note> harness(ScriptedModel model, Customizer<TellHarnessConfig<Note>> more) {
    return factory.create(
        Harnesses.freshType(),
        Note.class,
        config -> {
          config
              .instructions("You take notes.")
              .inference(model, OPTIONS)
              .inputRenderer(RENDERER)
              .whenTurnEnds(turns);
          more.customize(config);
        });
  }

  private TellHarness<Note> harness(ScriptedModel model, ToolSource... tools) {
    return harness(
        model,
        config -> {
          for (ToolSource source : tools) {
            config.tools(source, Approver.allow());
          }
        });
  }

  private static Note note(String body) {
    return new Note("ann", body);
  }

  private static List<Block.InputContent> rendered(String body) {
    return RENDERER.render(note(body));
  }

  private static ScriptedModel answering() {
    return new ScriptedModel(context -> answer("done"));
  }

  /** Answers only once it is let go, so that a turn stays open. */
  private static ScriptedModel held(CountDownLatch go) {
    return new ScriptedModel(context -> {
      waitFor(go);
      return answer("done");
    });
  }

  private static void waitFor(CountDownLatch latch) {
    try {
      if (!latch.await(LIMIT.toSeconds(), TimeUnit.SECONDS)) {
        throw new IllegalStateException("never let go");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static void meet(CyclicBarrier barrier) {
    try {
      barrier.await(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    } catch (BrokenBarrierException | TimeoutException e) {
      throw new IllegalStateException("the other never came", e);
    }
  }

  private static List<ToolResult> resultsOf(Turn turn) {
    return turn.exchanges().getLast().results();
  }

  private static Turn.Result resultOf(Turn turn) {
    return turn.result().orElseThrow();
  }

  private static Turn.Result answered() {
    return new Turn.Result.Answered(answer("done").content());
  }

  @Nested
  class A_turn {

    @Test
    void with_two_calls_ends_with_an_answer_and_the_next_turn_sees_it_in_full() {
      var model = new ScriptedModel(callingThenAnswering(call("a", "read"), call("b", "look")));
      var harness = harness(model, echo("read"), echo("look"));

      assertThat(harness.tell(agent, note("one"))).isEqualTo(new TellOutcome.Accepted());
      var first = turns.atLeast(1).getFirst();
      harness.tell(agent, note("two"));
      turns.atLeast(2);

      assertThat(resultOf(first)).isEqualTo(answered());
      assertThat(resultsOf(first))
          .containsExactly(
              ToolResult.of(call("a", "read"), "read done"),
              ToolResult.of(call("b", "look"), "look done"));
      assertThat(model.shown.get(2).history()).containsExactly(first);
      assertThat(model.shown.get(2).activeTurn().input()).isEqualTo(rendered("two"));
    }

    @Test
    void is_shown_the_instructions_and_the_tools() {
      var model = answering();
      var harness = harness(model, echo("read"));

      harness.tell(agent, note("one"));
      turns.atLeast(1);

      assertThat(model.shown.getFirst().instructions()).isEqualTo("You take notes.");
      assertThat(model.shown.getFirst().tools())
          .extracting(descriptor -> descriptor.name())
          .containsExactly("read");
    }

    @Test
    void is_heard_by_the_callback_with_its_agent_and_its_answer() {
      var harness = harness(answering());

      harness.tell(agent, note("one"));

      assertThat(turns.atLeast(1)).containsExactly(Turn.of(rendered("one")).ended(answered()));
      assertThat(turns.agents).containsExactly(agent);
    }

    @Test
    void may_not_call_tools_in_its_last_round() {
      Function<InferenceContext, InferenceResult> script =
          context ->
              context.activeTurn().exchanges().size() < AgentRules.MOST_ROUNDS - 1
                  ? calls(call("c" + context.activeTurn().exchanges().size(), "read"))
                  : answer("done");
      var model = new ScriptedModel(script);
      var harness = harness(model, echo("read"));

      harness.tell(agent, note("one"));
      turns.atLeast(1);

      assertThat(model.asked).hasSize(AgentRules.MOST_ROUNDS);
      assertThat(model.asked.subList(0, AgentRules.MOST_ROUNDS - 1))
          .allSatisfy(options -> assertThat(options.toolChoice()).isEqualTo(ToolChoice.AUTO));
      assertThat(model.asked.getLast().toolChoice()).isEqualTo(ToolChoice.ANSWER);
    }

    @Test
    void that_is_refused_is_not_in_the_next_turns_context() {
      var model =
          new ScriptedModel(context ->
              context.activeTurn().input().equals(rendered("bad")) ? refusal() : answer("ok"));
      var harness = harness(model);

      harness.tell(agent, note("bad"));
      assertThat(resultOf(turns.atLeast(1).getFirst())).isEqualTo(new Turn.Result.Refused());
      harness.tell(agent, note("good"));
      turns.atLeast(2);

      assertThat(model.shown.getLast().history()).isEmpty();
    }
  }

  @Nested
  class The_model {

    @Test
    void that_fails_and_is_asked_again_leaves_the_usage_of_both_calls() {
      var first = usage(3);
      var second = usage(5);
      var failed = new AtomicBoolean();
      var model =
          new ScriptedModel(context ->
              failed.compareAndSet(false, true)
                  ? new InferenceResult.Failure(
                      InferenceResult.Failure.Kind.TRANSIENT, "busy", first)
                  : new InferenceResult.Answer(List.of(new Block.Text("done")), second));
      var harness = harness(model);

      harness.tell(agent, note("one"));
      turns.atLeast(1);

      assertThat(running(harness).events(agent))
          .filteredOn(AgentEvent.ModelHeard.class::isInstance)
          .extracting(event -> ((AgentEvent.ModelHeard) event).result().usage())
          .containsExactly(first, second);
    }

    @Test
    void that_throws_is_asked_again() {
      var thrown = new AtomicBoolean();
      var model =
          new ScriptedModel(context -> {
            if (thrown.compareAndSet(false, true)) {
              throw new IllegalStateException("the vendor fell over");
            }
            return answer("done");
          });
      var harness = harness(model);

      harness.tell(agent, note("one"));

      assertThat(resultOf(turns.atLeast(1).getFirst())).isEqualTo(answered());
      assertThat(model.shown).hasSize(2);
    }

    private Usage usage(int input) {
      return new Usage(
          "script",
          OptionalInt.of(input),
          OptionalInt.empty(),
          OptionalInt.empty(),
          OptionalInt.empty(),
          OptionalInt.empty());
    }
  }

  @Nested
  class The_backlog {

    @Test
    void holds_what_is_told_during_a_turn_for_the_next() {
      var go = new CountDownLatch(1);
      var harness = harness(held(go));

      harness.tell(agent, note("one"));
      harness.tell(agent, note("two"));
      harness.tell(agent, note("three"));
      assertThat(running(harness).waiting(agent)).containsExactly(note("two"), note("three"));
      go.countDown();

      assertThat(turns.atLeast(3))
          .extracting(Turn::input)
          .containsExactly(rendered("one"), rendered("two"), rendered("three"));
      assertThat(running(harness).waiting(agent)).isEmpty();
    }

    @Test
    void keeps_the_object_that_was_told_and_renders_it_when_its_turn_begins() {
      var go = new CountDownLatch(1);
      var changed = new AtomicBoolean();
      InputRenderer<Note> changing =
          told -> List.of(new Block.Text((changed.get() ? "new " : "old ") + told.body()));
      var harness = harness(held(go), config -> config.inputRenderer(changing));

      harness.tell(agent, note("one"));
      harness.tell(agent, note("two"));
      assertThat(running(harness).waiting(agent)).containsExactly(note("two"));
      changed.set(true);
      go.countDown();

      assertThat(turns.atLeast(2))
          .extracting(Turn::input)
          .containsExactly(List.of(new Block.Text("old one")), List.of(new Block.Text("new two")));
    }

    @Test
    void forgets_an_input_told_in_a_transaction_that_rolls_back() {
      var harness = harness(answering());

      Harnesses.transactions()
          .executeWithoutResult(status -> {
            harness.tell(agent, note("never"));
            status.setRollbackOnly();
          });
      assertThat(running(harness).waiting(agent)).isEmpty();
      assertThat(running(harness).events(agent)).isEmpty();
      harness.tell(agent, note("one"));

      assertThat(turns.atLeast(1)).extracting(Turn::input).containsExactly(rendered("one"));
    }

    @Test
    void saves_nothing_when_the_renderer_fails_or_renders_nothing() {
      InputRenderer<Note> picky =
          told ->
              switch (told.body()) {
                case "fails" -> throw new IllegalStateException("cannot render that");
                case "empty" -> List.of();
                default -> RENDERER.render(told);
              };
      var harness = harness(answering(), config -> config.inputRenderer(picky));
      var fails = note("fails");
      var empty = note("empty");

      assertThatThrownBy(() -> harness.tell(agent, fails))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("cannot render that");
      assertThatThrownBy(() -> harness.tell(agent, empty))
          .isInstanceOf(IllegalArgumentException.class);

      assertThat(running(harness).waiting(agent)).isEmpty();
      assertThat(running(harness).events(agent)).isEmpty();
    }

    @Test
    void refuses_an_input_that_cannot_be_read_back() {
      var harness =
          factory.create(
              Harnesses.freshType(),
              Shape.class,
              config -> config.instructions("Shapes.").inference(answering(), OPTIONS));
      Shape square = new Square(2);

      assertThatThrownBy(() -> harness.tell(agent, square)).isInstanceOf(RuntimeException.class);

      assertThat(running(harness).events(agent)).isEmpty();
      assertThat(Harnesses.rowsWaiting(agent)).isZero();
    }

    @Test
    void keeps_an_input_that_stops_rendering_until_it_can_be_and_accepts_the_next() {
      var go = new CountDownLatch(1);
      var broken = new AtomicBoolean();
      var refused = new AtomicInteger();
      InputRenderer<Note> fragile =
          told -> {
            if (broken.get() && told.body().equals("two")) {
              refused.incrementAndGet();
              throw new IllegalStateException("not now");
            }
            return RENDERER.render(told);
          };
      var harness = harness(held(go), config -> config.inputRenderer(fragile));

      harness.tell(agent, note("one"));
      harness.tell(agent, note("two"));
      broken.set(true);
      go.countDown();
      turns.atLeast(1);
      await().atMost(LIMIT).until(() -> refused.get() > 0);

      assertThat(harness.tell(agent, note("three"))).isEqualTo(new TellOutcome.Accepted());
      assertThat(running(harness).waiting(agent)).containsExactly(note("two"), note("three"));
      broken.set(false);

      assertThat(turns.atLeast(3))
          .extracting(Turn::input)
          .containsExactly(rendered("one"), rendered("two"), rendered("three"));
    }
  }

  @Nested
  class The_callback {

    @Test
    void that_fails_is_called_again_and_does_not_hold_up_the_agent() {
      var go = new CountDownLatch(1);
      var attempts = new AtomicInteger();
      var harness =
          harness(
              answering(),
              config ->
                  config.whenTurnEnds((id, turn) -> {
                    if (turn.input().equals(rendered("one"))) {
                      attempts.incrementAndGet();
                      if (go.getCount() > 0) {
                        throw new IllegalStateException("nobody listening");
                      }
                    }
                    turns.accept(id, turn);
                  }));

      harness.tell(agent, note("one"));
      harness.tell(agent, note("two"));
      assertThat(turns.atLeast(1)).extracting(Turn::input).containsExactly(rendered("two"));
      await().atMost(LIMIT).until(() -> attempts.get() >= 2);
      go.countDown();

      assertThat(turns.atLeast(2))
          .extracting(Turn::input)
          .containsExactly(rendered("two"), rendered("one"));
    }
  }

  @Nested
  class A_tool_call {

    @Test
    void that_is_lost_is_told_to_the_model_and_the_agent_takes_its_next_input() {
      var model =
          new ScriptedModel(context ->
              context.activeTurn().input().equals(rendered("one"))
                      && context.activeTurn().exchanges().isEmpty()
                  ? calls(call("a", "pay"))
                  : answer("done"));
      var harness =
          harness(
              model,
              tool(
                  "pay",
                  it -> {
                    throw new IllegalStateException("the bank hung up");
                  }));

      harness.tell(agent, note("one"));
      harness.tell(agent, note("two"));

      var heard = turns.atLeast(2);
      assertThat(heard)
          .extracting(Turn::input)
          .containsExactlyInAnyOrder(rendered("one"), rendered("two"));
      assertThat(heard).allSatisfy(turn -> assertThat(resultOf(turn)).isEqualTo(answered()));
      assertThat(resultsOf(model.shown.get(1).activeTurn()))
          .containsExactly(ToolResult.failed(call("a", "pay"), UNKNOWN));
      assertThat(running(harness).events(agent))
          .hasAtLeastOneElementOfType(AgentEvent.CallLost.class);
    }

    @Test
    void that_returns_nothing_is_lost() {
      var model = new ScriptedModel(callingThenAnswering(call("a", "pay")));
      var harness = harness(model, tool("pay", it -> null));

      harness.tell(agent, note("one"));

      assertThat(resultOf(turns.atLeast(1).getFirst())).isEqualTo(answered());
      assertThat(resultsOf(model.shown.getLast().activeTurn()))
          .containsExactly(ToolResult.failed(call("a", "pay"), UNKNOWN));
      assertThat(running(harness).events(agent))
          .hasAtLeastOneElementOfType(AgentEvent.CallLost.class);
    }

    @Test
    void has_its_result_filed_under_the_call_it_answers() {
      var model = new ScriptedModel(callingThenAnswering(call("a", "read")));
      var harness =
          harness(model, tool("read", it -> ToolResult.of(call("somebody-else", "read"), "found")));

      harness.tell(agent, note("one"));

      assertThat(resultsOf(turns.atLeast(1).getFirst()))
          .containsExactly(ToolResult.of(call("a", "read"), "found"));
    }

    @Test
    void of_a_tool_that_is_safe_to_repeat_is_tried_again() {
      var attempts = new AtomicInteger();
      var model = new ScriptedModel(callingThenAnswering(call("a", "read")));
      var flaky =
          tool(
              "read",
              it -> {
                if (attempts.incrementAndGet() == 1) {
                  throw new IllegalStateException("try me again");
                }
                return ToolResult.of(it, "found");
              });
      var harness =
          harness(model, config -> config.tools(flaky, Approver.allow(), TaskPolicy.retrying(3)));

      harness.tell(agent, note("one"));

      assertThat(resultsOf(turns.atLeast(1).getFirst()))
          .containsExactly(ToolResult.of(call("a", "read"), "found"));
      assertThat(attempts).hasValue(2);
    }

    @Test
    void runs_beside_the_others_of_its_round() {
      var barrier = new CyclicBarrier(2);
      Function<Block.ToolCall, ToolResult> together =
          it -> {
            meet(barrier);
            return ToolResult.of(it, "met");
          };
      var model = new ScriptedModel(callingThenAnswering(call("a", "left"), call("b", "right")));
      var harness = harness(model, tool("left", together), tool("right", together));

      harness.tell(agent, note("one"));

      assertThat(resultsOf(turns.atLeast(1).getFirst()))
          .containsExactly(
              ToolResult.of(call("a", "left"), "met"), ToolResult.of(call("b", "right"), "met"));
    }
  }

  @Nested
  class Two_agents {

    @Test
    void do_not_share_anything() {
      var go = new CountDownLatch(1);
      var other = AgentId.random();
      var model =
          new ScriptedModel(context -> {
            if (context.activeTurn().input().equals(rendered("mine"))) {
              waitFor(go);
            }
            return answer("done");
          });
      var harness = harness(model);

      harness.tell(agent, note("mine"));
      harness.tell(agent, note("mine again"));
      harness.tell(other, note("theirs"));
      assertThat(turns.atLeast(1)).extracting(Turn::input).containsExactly(rendered("theirs"));
      assertThat(running(harness).waiting(other)).isEmpty();
      assertThat(running(harness).waiting(agent)).containsExactly(note("mine again"));
      go.countDown();
      turns.atLeast(3);

      assertThat(model.shown)
          .filteredOn(context -> context.activeTurn().input().equals(rendered("theirs")))
          .singleElement()
          .satisfies(context -> assertThat(context.history()).isEmpty());
      assertThat(running(harness).state(other).history()).hasSize(1);
      assertThat(running(harness).state(agent).history()).hasSize(2);
    }
  }

  /** Can be written down, but says nothing of which kind it was, so cannot be read back. */
  interface Shape {}

  record Square(int side) implements Shape {}
}
