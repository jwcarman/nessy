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
import static org.jwcarman.nessy.harness.Samples.failure;
import static org.jwcarman.nessy.harness.Samples.refusal;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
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
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.CallFailure;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.TellOutcome;
import org.jwcarman.nessy.api.Tokens;
import org.jwcarman.nessy.api.TurnPolicy;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.backend.event.ActionRequest;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.harness.Harnesses.Note;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.pawl.TaskPolicy;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.InferenceResult.Failure.Kind;
import org.jwcarman.varve.ToolChoice;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.Usage;
import org.jwcarman.varve.tool.ToolSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class TellHarnessTest {

  private static final String UNKNOWN =
      "Nobody knows whether this was done. It may have been. Check before trying it again.";

  private final HarnessFactory factory = Harnesses.factory();
  private final Turns turns = new Turns();
  private final AgentId agent = AgentId.random();

  @AfterEach
  void close() {
    factory.close();
  }

  private TellHarness<Note> harness(
      ScriptedModel model, Customizer<HarnessBuilder.Settings<Note, Void>> more) {
    return harness(model, RENDERER, more);
  }

  private TellHarness<Note> harness(
      ScriptedModel model,
      InputRenderer<Note> renderer,
      Customizer<HarnessBuilder.Settings<Note, Void>> more) {
    var settings =
        factory
            .harness(Harnesses.freshType().value())
            .input(Note.class, renderer)
            .instructions("You take notes.")
            .inference(model, OPTIONS)
            .whenTurnEnds(turns);
    more.customize(settings);
    return settings.build();
  }

  private TellHarness<Note> harness(ScriptedModel model, ToolSource... tools) {
    return harness(
        model,
        config -> {
          for (ToolSource source : tools) {
            config.toolSource(source, Approver.allow());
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
    void may_only_answer_once_its_policy_says_so() {
      Function<InferenceContext, InferenceResult> script =
          context ->
              context.activeTurn().exchanges().size() < 2
                  ? calls(call("c" + context.activeTurn().exchanges().size(), "read"))
                  : answer("done");
      var model = new ScriptedModel(script);
      var harness =
          harness(
              model,
              config ->
                  config.tool(echo("read"), Approver.allow()).turnPolicy(TurnPolicy.calls(2, 4)));

      harness.tell(agent, note("one"));
      turns.atLeast(1);

      assertThat(model.asked)
          .extracting(options -> options.toolChoice())
          .containsExactly(ToolChoice.AUTO, ToolChoice.AUTO, ToolChoice.ANSWER);
    }

    @Test
    void that_its_policy_stops_has_failed_with_a_result_for_every_call() {
      Function<InferenceContext, InferenceResult> script =
          context -> calls(call("c" + context.activeTurn().exchanges().size(), "read"));
      var model = new ScriptedModel(script);
      var harness =
          harness(
              model,
              config ->
                  config.tool(echo("read"), Approver.allow()).turnPolicy(TurnPolicy.calls(1, 3)));

      harness.tell(agent, note("one"));

      var turn = turns.atLeast(1).getFirst();
      assertThat(resultOf(turn)).isEqualTo(new Turn.Result.Failed());
      assertThat(turn.exchanges()).hasSize(3);
      assertThat(model.shown).hasSize(3);
    }

    @Test
    void is_labelled_with_the_kind_of_its_input_and_says_what_each_call_would_do() {
      var model = new ScriptedModel(callingThenAnswering(call("a", "read")));
      var harness = harness(model, echo("read"));

      harness.tell(agent, note("one"));
      turns.atLeast(1);

      var events = running(harness).events(agent);
      assertThat(events)
          .filteredOn(AgentEvent.TurnStarted.class::isInstance)
          .extracting(event -> ((AgentEvent.TurnStarted) event).label())
          .containsExactly("Note");
      assertThat(events)
          .filteredOn(AgentEvent.ActionsRequested.class::isInstance)
          .flatExtracting(event -> ((AgentEvent.ActionsRequested) event).actions())
          .extracting(action -> ((ActionRequest.ToolCall) action).action())
          .containsExactly("read({})");
      assertThat(events)
          .filteredOn(AgentEvent.ToolSucceeded.class::isInstance)
          .extracting(event -> ((AgentEvent.ToolSucceeded) event).rendered())
          .containsExactly("read done");
    }

    @Test
    void that_is_refused_twice_in_a_row_is_counted_twice_until_an_answer() {
      var model =
          new ScriptedModel(context ->
              context.activeTurn().input().equals(rendered("good")) ? answer("ok") : refusal());
      var harness = harness(model);

      harness.tell(agent, note("bad"));
      harness.tell(agent, note("worse"));
      turns.atLeast(2);
      assertThat(running(harness).state(agent).refusals()).isEqualTo(2);
      harness.tell(agent, note("good"));
      turns.atLeast(3);

      assertThat(running(harness).state(agent).refusals()).isZero();
    }

    @Test
    void whose_answer_was_cut_off_is_saved_as_cut_off_and_heard_as_far_as_it_got() {
      var cut = new InferenceResult.Truncated(List.of(new Block.Text("so f")), Samples.USAGE);
      var harness = harness(new ScriptedModel(context -> cut));

      harness.tell(agent, note("one"));

      assertThat(resultOf(turns.atLeast(1).getFirst()))
          .isEqualTo(new Turn.Result.Answered(cut.content()));
      assertThat(running(harness).events(agent))
          .filteredOn(AgentEvent.InferenceAnswered.class::isInstance)
          .extracting(event -> ((AgentEvent.InferenceAnswered) event).truncated())
          .containsExactly(true);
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
    void that_fails_and_is_asked_again_leaves_the_usage_of_both_calls_and_counts_both() {
      var first = usage(3);
      var second = usage(5);
      var failed = new AtomicBoolean();
      var model =
          new ScriptedModel(context -> {
            if (failed.compareAndSet(false, true)) {
              return new InferenceResult.Failure(Kind.TRANSIENT, "busy", first);
            }
            return context.activeTurn().exchanges().isEmpty()
                ? new InferenceResult.ToolCalls(List.of(call("a", "read")), second)
                : answer("done");
          });
      var counted = new ArrayList<Integer>();
      var harness =
          harness(
              model,
              config ->
                  config
                      .tool(echo("read"), Approver.allow())
                      .turnPolicy((stats, now) -> {
                        counted.add(stats.modelCalls());
                        return TurnPolicy.unbounded().decide(stats, now);
                      }));

      harness.tell(agent, note("one"));
      turns.atLeast(1);

      var events = running(harness).events(agent);
      assertThat(events)
          .filteredOn(AgentEvent.InferenceAttempted.class::isInstance)
          .extracting(event -> ((AgentEvent.InferenceAttempted) event).usage().inputTokens())
          .containsExactly(Tokens.of(3));
      assertThat(events)
          .filteredOn(AgentEvent.ActionsRequested.class::isInstance)
          .extracting(event -> ((AgentEvent.ActionsRequested) event).usage().inputTokens())
          .containsExactly(Tokens.of(5));
      assertThat(counted).containsExactly(2);
    }

    @Test
    void that_keeps_failing_is_asked_three_times_and_the_turn_fails() {
      var model = new ScriptedModel(context -> failure(Kind.UNKNOWN));
      var harness = harness(model);

      harness.tell(agent, note("one"));

      assertThat(resultOf(turns.atLeast(1).getFirst())).isEqualTo(new Turn.Result.Failed());
      assertThat(model.shown).hasSize(3);
    }

    @Test
    void that_fails_when_it_may_only_answer_is_asked_again_for_an_answer_only() {
      var failed = new AtomicBoolean();
      var model =
          new ScriptedModel(context -> {
            if (context.activeTurn().exchanges().isEmpty()) {
              return calls(call("a", "read"));
            }
            return failed.compareAndSet(false, true) ? failure(Kind.TRANSIENT) : answer("done");
          });
      var harness =
          harness(
              model,
              config ->
                  config.tool(echo("read"), Approver.allow()).turnPolicy(TurnPolicy.calls(1, 5)));

      harness.tell(agent, note("one"));
      turns.atLeast(1);

      assertThat(model.asked)
          .extracting(options -> options.toolChoice())
          .containsExactly(ToolChoice.AUTO, ToolChoice.ANSWER, ToolChoice.ANSWER);
    }

    @Test
    void has_three_tries_at_each_call_and_not_at_the_whole_turn() {
      var asked = new AtomicInteger();
      var model =
          new ScriptedModel(context -> {
            if (asked.incrementAndGet() % 3 != 0) {
              return failure(Kind.TRANSIENT);
            }
            return context.activeTurn().exchanges().isEmpty()
                ? calls(call("a", "read"))
                : answer("done");
          });
      var harness = harness(model, echo("read"));

      harness.tell(agent, note("one"));

      assertThat(resultOf(turns.atLeast(1).getFirst())).isEqualTo(answered());
      assertThat(model.shown).hasSize(6);
    }

    @Test
    void that_can_never_succeed_is_asked_once() {
      var model = new ScriptedModel(context -> failure(Kind.PERMANENT));
      var harness = harness(model);

      harness.tell(agent, note("one"));

      assertThat(resultOf(turns.atLeast(1).getFirst())).isEqualTo(new Turn.Result.Failed());
      assertThat(model.shown).hasSize(1);
    }

    @Test
    void that_uses_one_call_id_twice_has_neither_call_run_and_is_asked_again() {
      var ran = new AtomicInteger();
      var approversAsked = new AtomicInteger();
      var responses = new AtomicInteger();
      var model =
          new ScriptedModel(context ->
              responses.incrementAndGet() == 1
                  ? calls(call("a", "read"), call("a", "pay"))
                  : answer("done"));
      var read =
          tool(
              "read",
              it -> {
                ran.incrementAndGet();
                return ToolResult.of(it, "found");
              });
      var pay =
          tool(
              "pay",
              it -> {
                ran.incrementAndGet();
                return ToolResult.of(it, "paid");
              });
      var harness =
          harness(
              model,
              config ->
                  config
                      .tool(read, Approver.allow())
                      .tool(
                          pay,
                          request -> {
                            approversAsked.incrementAndGet();
                            return Awaited.deferred();
                          }));

      harness.tell(agent, note("one"));

      assertThat(resultOf(turns.atLeast(1).getFirst())).isEqualTo(answered());
      assertThat(model.shown).hasSize(2);
      assertThat(ran).hasValue(0);
      assertThat(approversAsked).hasValue(0);
      assertThat(running(harness).events(agent))
          .hasAtLeastOneElementOfType(AgentEvent.InferenceAttempted.class)
          .noneMatch(AgentEvent.ActionsRequested.class::isInstance);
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
      var harness = harness(held(go), changing, settings -> {});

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
      var harness = harness(answering(), picky, settings -> {});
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
          factory
              .harness(Harnesses.freshType().value())
              .input(Shape.class)
              .instructions("Shapes.")
              .inference(answering(), OPTIONS)
              .build();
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
      var harness = harness(held(go), fragile, settings -> {});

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
  class An_accepted_input {

    @Test
    void has_its_turn_though_its_renderer_failed_just_as_it_was_told() {
      var renderings = new AtomicInteger();
      InputRenderer<Note> flaky =
          told -> {
            if (renderings.incrementAndGet() == 2) {
              throw new IllegalStateException("not just now");
            }
            return RENDERER.render(told);
          };
      var harness = harness(answering(), flaky, settings -> {});
      var one = note("one");

      try {
        harness.tell(agent, one);
      } catch (RuntimeException _) {
        // Refusing it is as good: its teller knows.
        assertThat(running(harness).waiting(agent)).isEmpty();
        return;
      }

      assertThat(turns.atLeast(1)).extracting(Turn::input).containsExactly(rendered("one"));
    }

    @Test
    void has_its_turn_though_its_teller_could_not_see_that_the_last_one_was_over() {
      var go = new CountDownLatch(1);
      var harness = harness(held(go));
      var elsewhere = JdbcClient.create(Harnesses.anotherDataSource());
      var repeatable = Harnesses.transactions();
      repeatable.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
      var two = note("two");
      harness.tell(agent, note("one"));

      try {
        repeatable.executeWithoutResult(status -> {
          // The caller's own first query settles what its transaction can see.
          Harnesses.rowsWaiting(agent);
          go.countDown();
          await()
              .atMost(LIMIT)
              .until(() ->
                  elsewhere
                          .sql("SELECT count(*) FROM pawl_task WHERE instance_id = ?")
                          .param(agent.value().toString())
                          .query(Integer.class)
                          .single()
                      == 0);
          harness.tell(agent, two);
        });
      } catch (RuntimeException _) {
        // Refusing it is as good: its teller knows.
        assertThat(running(harness).waiting(agent)).isEmpty();
        return;
      }

      assertThat(turns.atLeast(2))
          .extracting(Turn::input)
          .containsExactly(rendered("one"), rendered("two"));
    }

    @Test
    void is_not_taken_from_a_transaction_that_is_not_read_committed() {
      var harness = harness(answering());
      var serializable = Harnesses.transactions();
      serializable.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
      var one = note("one");

      assertThatThrownBy(
              () -> serializable.executeWithoutResult(status -> harness.tell(agent, one)))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("read committed");

      assertThat(Harnesses.rowsWaiting(agent)).isZero();
    }

    @Test
    void is_one_whose_turn_can_begin_even_if_the_agent_is_busy_when_it_is_told() {
      var go = new CountDownLatch(1);
      InputRenderer<Note> careless =
          told ->
              told.body().equals("two") ? Collections.singletonList(null) : RENDERER.render(told);
      var harness = harness(held(go), careless, settings -> {});
      var unusable = note("two");
      harness.tell(agent, note("one"));
      harness.tell(agent, note("next"));

      assertThatThrownBy(() -> harness.tell(agent, unusable)).isInstanceOf(RuntimeException.class);

      assertThat(running(harness).waiting(agent)).containsExactly(note("next"));
      go.countDown();
    }

    @Test
    void does_not_fail_the_next_teller() {
      var go = new CountDownLatch(1);
      var broken = new AtomicBoolean();
      InputRenderer<Note> fragile =
          told ->
              broken.get() && told.body().equals("two")
                  ? Collections.singletonList(null)
                  : RENDERER.render(told);
      var harness = harness(held(go), fragile, settings -> {});
      harness.tell(agent, note("one"));
      harness.tell(agent, note("two"));
      broken.set(true);
      go.countDown();
      turns.atLeast(1);

      assertThat(harness.tell(agent, note("three"))).isEqualTo(new TellOutcome.Accepted());
      assertThat(running(harness).waiting(agent)).containsExactly(note("two"), note("three"));
    }
  }

  @Nested
  class A_pool_that_reads_repeatably_unless_told_otherwise {

    @Test
    void can_be_told_and_has_its_turns() {
      try (var pool = Harnesses.pool()) {
        pool.setTransactionIsolation("TRANSACTION_REPEATABLE_READ");
        try (var its =
            HarnessFactory.of(pool, new DataSourceTransactionManager(pool), Harnesses.QUICK)) {
          its.start();
          var harness =
              its.harness(Harnesses.freshType().value())
                  .input(Note.class)
                  .instructions("You take notes.")
                  .inference(answering(), OPTIONS)
                  .whenTurnEnds(turns)
                  .build();

          harness.tell(agent, note("one"));
          harness.tell(agent, note("two"));

          assertThat(turns.atLeast(2))
              .allSatisfy(turn -> assertThat(resultOf(turn)).isEqualTo(answered()));
        }
      }
    }
  }

  @Nested
  class A_pool_whose_connections_do_not_commit_by_themselves {

    @Test
    void keeps_everything_the_agent_said_and_was_told() {
      try (var pool = Harnesses.pool()) {
        pool.setAutoCommit(false);
        try (var its =
            HarnessFactory.of(pool, new DataSourceTransactionManager(pool), Harnesses.QUICK)) {
          its.start();
          var harness =
              its.harness(Harnesses.freshType().value())
                  .input(Note.class)
                  .instructions("You take notes.")
                  .inference(answering(), OPTIONS)
                  .whenTurnEnds(turns)
                  .build();

          harness.tell(agent, note("one"));

          assertThat(resultOf(turns.atLeast(1).getFirst())).isEqualTo(answered());
        }
      }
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

    private List<AgentEvent.ToolFailed> failures(TellHarness<Note> harness) {
      return running(harness).events(agent).stream()
          .filter(AgentEvent.ToolFailed.class::isInstance)
          .map(AgentEvent.ToolFailed.class::cast)
          .toList();
    }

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
      assertThat(failures(harness))
          .extracting(AgentEvent.ToolFailed::kind)
          .containsExactly(CallFailure.FAILED);
    }

    @Test
    void that_returns_nothing_is_lost() {
      var model = new ScriptedModel(callingThenAnswering(call("a", "pay")));
      var harness = harness(model, tool("pay", it -> null));

      harness.tell(agent, note("one"));

      assertThat(resultOf(turns.atLeast(1).getFirst())).isEqualTo(answered());
      assertThat(resultsOf(model.shown.getLast().activeTurn()))
          .containsExactly(ToolResult.failed(call("a", "pay"), UNKNOWN));
      assertThat(failures(harness))
          .extracting(AgentEvent.ToolFailed::kind)
          .containsExactly(CallFailure.FAILED);
    }

    @Test
    void that_never_comes_back_is_lost_past_its_deadline() {
      var release = new CountDownLatch(1);
      var model = new ScriptedModel(callingThenAnswering(call("a", "pay")));
      var silent =
          tool(
              "pay",
              it -> {
                waitFor(release);
                return ToolResult.of(it, "too late");
              });
      var harness =
          harness(
              model,
              config ->
                  config.tool(
                      silent,
                      Approver.allow(),
                      tools -> tools.taskPolicy(TaskPolicy.once(Duration.ofMillis(300)))));

      harness.tell(agent, note("one"));
      var turn = turns.atLeast(1).getFirst();
      release.countDown();

      assertThat(resultsOf(turn)).containsExactly(ToolResult.failed(call("a", "pay"), UNKNOWN));
      assertThat(failures(harness))
          .extracting(AgentEvent.ToolFailed::kind)
          .containsExactly(CallFailure.PAST_DEADLINE);
    }

    @Test
    void that_says_it_failed_is_told_to_the_model_in_its_own_words() {
      var model = new ScriptedModel(callingThenAnswering(call("a", "pay")));
      var harness = harness(model, tool("pay", it -> ToolResult.failed(it, "no money")));

      harness.tell(agent, note("one"));

      assertThat(resultsOf(turns.atLeast(1).getFirst()))
          .containsExactly(ToolResult.failed(call("a", "pay"), "no money"));
      assertThat(failures(harness))
          .extracting(AgentEvent.ToolFailed::kind)
          .containsExactly(CallFailure.FAILED);
    }

    private List<AgentEvent.ToolFailed> failedWith(
        AgentType type, ScriptedModel model, List<Block.ToolResultContent> content) {
      var harness =
          factory
              .harness(type.value())
              .input(Note.class, RENDERER)
              .instructions("You take notes.")
              .inference(model, OPTIONS)
              .whenTurnEnds(turns)
              .tool(tool("pay", it -> new ToolResult(it.id(), content, true)), Approver.allow())
              .build();

      harness.tell(agent, note("one"));
      turns.atLeast(1);

      return failures(harness);
    }

    @Test
    void whose_failed_result_is_kept_whole_while_the_model_reads_the_short_text() {
      var type = Harnesses.freshType();
      var model = new ScriptedModel(callingThenAnswering(call("a", "pay")));
      List<Block.ToolResultContent> content =
          List.of(
              new Block.Text("x".repeat(5_000)),
              Block.Media.of("image/png", new byte[] {1, 2}).named("chart.png"));
      var contents =
          new Contents(
              new JdbcTemplate(Harnesses.dataSource()),
              Codecs.plain(type),
              Harnesses.transactions());

      var failures = failedWith(type, model, content);

      assertThat(failures).hasSize(1);
      var failed = failures.getFirst();
      var ref = failed.result().orElseThrow();
      assertThat(contents.get(agent, List.of(ref)).values()).containsExactly(List.copyOf(content));
      assertThat(failed.message()).hasSizeLessThanOrEqualTo(1_000);
      assertThat(resultsOf(model.shown.getLast().activeTurn()))
          .containsExactly(ToolResult.failed(call("a", "pay"), failed.message()));
    }

    @Test
    void whose_failure_has_nothing_in_it_refers_to_nothing() {
      var model = new ScriptedModel(callingThenAnswering(call("a", "pay")));

      var failures = failedWith(Harnesses.freshType(), model, List.of());

      assertThat(failures).hasSize(1);
      assertThat(failures.getFirst().result()).isEmpty();
    }

    @Test
    void is_made_only_once_unless_told_otherwise() {
      var attempts = new AtomicInteger();
      var model = new ScriptedModel(callingThenAnswering(call("a", "pay")));
      var harness =
          harness(
              model,
              tool(
                  "pay",
                  it -> {
                    attempts.incrementAndGet();
                    throw new IllegalStateException("the bank hung up");
                  }));

      harness.tell(agent, note("one"));
      turns.atLeast(1);

      assertThat(attempts).hasValue(1);
    }

    @Test
    void whose_result_is_very_long_does_not_end_the_agent() {
      var model = new ScriptedModel(callingThenAnswering(call("a", "read")));
      var harness = harness(model, tool("read", it -> ToolResult.of(it, "x".repeat(101_000_000))));

      harness.tell(agent, note("one"));

      assertThat(resultOf(turns.atLeast(1).getFirst())).isEqualTo(answered());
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
          harness(
              model,
              config ->
                  config.tool(
                      flaky, Approver.allow(), tools -> tools.taskPolicy(TaskPolicy.retrying(3))));

      harness.tell(agent, note("one"));

      assertThat(resultsOf(turns.atLeast(1).getFirst()))
          .containsExactly(ToolResult.of(call("a", "read"), "found"));
      assertThat(attempts).hasValue(2);
    }

    @Test
    void of_a_tool_with_settings_of_its_own_is_tried_as_they_say() {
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
          harness(
              model,
              config ->
                  config.tool(
                      flaky, Approver.allow(), tools -> tools.taskPolicy(TaskPolicy.retrying(3))));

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
      assertThat(running(harness).events(other))
          .filteredOn(AgentEvent.TurnStarted.class::isInstance)
          .hasSize(1);
      assertThat(running(harness).events(agent))
          .filteredOn(AgentEvent.TurnStarted.class::isInstance)
          .hasSize(2);
    }
  }

  /** Can be written down, but says nothing of which kind it was, so cannot be read back. */
  interface Shape {}

  record Square(int side) implements Shape {}
}
