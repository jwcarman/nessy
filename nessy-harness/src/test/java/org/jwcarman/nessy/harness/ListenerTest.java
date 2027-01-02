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
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.ask;
import static org.jwcarman.nessy.harness.Harnesses.call;
import static org.jwcarman.nessy.harness.Harnesses.callingThenAnswering;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.Trajectory;
import org.jwcarman.nessy.api.TurnDecision;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.TurnOutcome;
import org.jwcarman.nessy.api.TurnPolicy;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.nessy.harness.Harnesses.Outcomes;
import org.jwcarman.nessy.harness.Harnesses.Ref;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.InferenceResult.Failure.Kind;
import org.jwcarman.varve.ToolResult;
import org.springframework.jdbc.core.simple.JdbcClient;

/** What listeners hear of what an agent does. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class ListenerTest {

  private static final Block.ToolCall PAY = call("a", "pay");

  /** The id of an agent's first turn. */
  private static final TurnId FIRST = TurnId.of(1);

  private static final TurnEvent STARTED = new TurnEvent.TurnStarted(FIRST);
  private static final TurnEvent MODEL_CALLED = new TurnEvent.ModelCalled(FIRST);

  /** The end of a first turn that was answered with no call made. */
  private static final TurnEvent ANSWERED = new TurnEvent.TurnEnded(FIRST, Paths.answered());

  /** The end of a first turn that was answered after one call that gave a result. */
  private static TurnEvent answeredAfter(String tool) {
    return after(Paths.ok(tool));
  }

  /** The end of a first turn that was answered after one round of these calls. */
  private static TurnEvent after(Trajectory.Call... calls) {
    return new TurnEvent.TurnEnded(FIRST, Paths.answeredAfter(calls));
  }

  private record Heard(AgentId agentId, TurnEvent event) {}

  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final List<Heard> heard = new CopyOnWriteArrayList<>();
  private final Turns turns = new Turns();
  private final CountDownLatch gate = new CountDownLatch(1);

  private HarnessFactory factory;
  private Harnesses.Server server;

  private final JdbcClient database = JdbcClient.create(Harnesses.anotherDataSource());
  private final String trigger = "listener_" + agent.value().toString().replace('-', '_');

  @AfterEach
  void close() {
    gate.countDown();
    database.sql("DROP FUNCTION IF EXISTS " + trigger + " CASCADE").update();
    database.sql("DROP SEQUENCE IF EXISTS " + trigger + "_tries").update();
    if (factory != null) {
      factory.close();
    }
    if (server != null) {
      server.close();
    }
  }

  /** Runs a statement as a row of this agent's that says this is inserted. */
  private void trigger(String when, String table, String text, String body) {
    database
        .sql(
            "CREATE FUNCTION %s() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN %s RETURN NEW; END $$"
                .formatted(trigger, body))
        .update();
    database
        .sql(
            ("CREATE TRIGGER %1$s %2$s INSERT ON %3$s FOR EACH ROW WHEN (NEW.instance_id = '%4$s'"
                    + " AND convert_from(NEW.body, 'UTF8') LIKE '%%%5$s%%')"
                    + " EXECUTE FUNCTION %1$s()")
                .formatted(trigger, when, table, agent.value(), text))
        .update();
  }

  private static TurnEvent requested(Block.ToolCall call) {
    return new TurnEvent.ToolCallRequested(FIRST, CallId.of(call.id()), ToolName.of(call.tool()));
  }

  private static TurnEvent waitingOn(Block.ToolCall call) {
    return new TurnEvent.ApprovalRequested(FIRST, CallId.of(call.id()), ToolName.of(call.tool()));
  }

  private static TurnEvent succeeded(Block.ToolCall call) {
    return new TurnEvent.ToolCallCompleted(
        FIRST, CallId.of(call.id()), ToolName.of(call.tool()), false);
  }

  private static TurnEvent failed(Block.ToolCall call) {
    return new TurnEvent.ToolCallCompleted(
        FIRST, CallId.of(call.id()), ToolName.of(call.tool()), true);
  }

  private static TurnEvent inside(Block.ToolCall call, TurnEvent event) {
    return new TurnEvent.SubagentEvent(FIRST, CallId.of(call.id()), event);
  }

  private static TurnListener hearing(List<Heard> into) {
    return (agentId, event) -> into.add(new Heard(agentId, event));
  }

  private static ScriptedModel answering() {
    return new ScriptedModel(_ -> Samples.answer("done"));
  }

  private static ScriptedModel paying() {
    return new ScriptedModel(callingThenAnswering(PAY));
  }

  private TellHarness<String> told(
      ScriptedModel model, Customizer<HarnessBuilder.Settings<String, Void>> more) {
    factory = Harnesses.factory();
    var settings =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You pay bills.")
            .inference(model, OPTIONS)
            .listener(turns.of(factory, type));
    more.customize(settings);
    return settings.build();
  }

  private static Customizer<HarnessBuilder.Settings<String, Void>> withPay(
      TurnListener... listeners) {
    return config -> {
      config.tool(Harnesses.echo("pay"), Approver.allow());
      for (TurnListener listener : listeners) {
        config.listener(listener);
      }
    };
  }

  private TellHarness<String> listened(ScriptedModel model) {
    return told(model, withPay(hearing(heard)));
  }

  private static List<TurnEvent> events(List<Heard> from) {
    return from.stream().map(Heard::event).toList();
  }

  private List<TurnEvent> events() {
    return events(heard);
  }

  private void awaitEnded(List<Heard> from) {
    await()
        .atMost(LIMIT)
        .until(() -> events(from).stream().anyMatch(TurnEvent.TurnEnded.class::isInstance));
  }

  /** Makes a tool subagent of a model, which has no listener unless one is given. */
  private Subagent subagent(
      String name, ScriptedModel model, TurnListener listener, Subagent under) {
    var settings =
        factory
            .harness(Harnesses.freshType().value())
            .input(Check.class)
            .instructions("You check.")
            .inference(model, OPTIONS);
    if (listener != null) {
      settings.listener(listener);
    }
    if (under != null) {
      settings.tool(under, Approver.allow());
    }
    return settings.answer(String.class).subagent(name, "Checks an order.").build();
  }

  record Check(String order) {}

  private static void pass(CountDownLatch gate) {
    try {
      gate.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static Block.ToolCall check(String tool) {
    return new Block.ToolCall("s", tool, "{\"order\":\"A1\"}");
  }

  private static ScriptedModel writing(ScriptedModel model, String word) {
    return model.writing(narrator -> narrator.text(word));
  }

  /** A subagent that keeps what it does in a list of its own. */
  private Subagent checker(ScriptedModel model, List<TurnEvent> its) {
    return subagent("check_fraud", model, (_, event) -> its.add(event), null);
  }

  private static long count(List<TurnEvent> events, Class<? extends TurnEvent> kind) {
    return events.stream().filter(kind::isInstance).count();
  }

  @Nested
  class A_turn {

    @Test
    void a_listener_hears_a_turn_with_a_tool_call_in_order() {
      var model =
          paying()
              .writing(narrator -> {
                narrator.thinking("hm");
                narrator.text("ok");
              });

      listened(model).tell(agent, "pay it");

      var thought = new TurnEvent.ThinkingDelta(FIRST, "hm");
      var text = new TurnEvent.TextDelta(FIRST, "ok");
      var requested = requested(PAY);
      var completed = succeeded(PAY);
      await().atMost(LIMIT).until(() -> events().size() >= 10);
      assertThat(events())
          .containsExactlyInAnyOrder(
              STARTED,
              MODEL_CALLED,
              thought,
              text,
              requested,
              completed,
              MODEL_CALLED,
              thought,
              text,
              answeredAfter("pay"));
      // One call's words, and what is saved one after another, are heard in their order.
      assertThat(events()).containsSubsequence(STARTED, requested, completed, answeredAfter("pay"));
      assertThat(events())
          .containsSubsequence(
              MODEL_CALLED, thought, text, MODEL_CALLED, thought, text, answeredAfter("pay"));
      assertThat(heard).extracting(Heard::agentId).containsOnly(agent);
    }

    @Test
    void a_call_made_again_is_a_new_model_called() {
      var calls = new AtomicInteger();
      var model =
          writing(
              new ScriptedModel(_ ->
                  calls.incrementAndGet() == 1
                      ? Samples.failure(Kind.TRANSIENT)
                      : Samples.answer("done")),
              "do");

      listened(model).tell(agent, "pay it");

      awaitEnded(heard);
      var text = new TurnEvent.TextDelta(FIRST, "do");
      assertThat(events())
          .containsSubsequence(MODEL_CALLED, text, MODEL_CALLED, text, ANSWERED)
          .containsOnlyOnce(STARTED)
          .containsOnlyOnce(ANSWERED);
    }

    @Test
    void a_call_that_waits_for_a_person_is_approval_requested() {
      List<ApprovalRequest> inbox = new CopyOnWriteArrayList<>();
      Approver person =
          request -> {
            inbox.add(request);
            return Awaited.deferred();
          };
      var harness =
          told(
              paying(),
              config -> config.tool(Harnesses.echo("pay"), person).listener(hearing(heard)));

      harness.tell(agent, "pay it");

      var waiting = waitingOn(PAY);
      await().atMost(LIMIT).until(() -> events().contains(waiting));
      assertThat(events())
          .containsSubsequence(requested(PAY), waiting)
          .noneMatch(TurnEvent.TurnEnded.class::isInstance)
          .noneMatch(TurnEvent.ToolCallCompleted.class::isInstance);

      // A denial that comes later completes the call.
      factory
          .replies()
          .approve(type, agent, inbox.getFirst().idempotencyKey(), ApprovalResult.denied("no"));

      await().atMost(LIMIT).until(() -> events().contains(after(Paths.deniedCall("pay"))));
      assertThat(events())
          .containsSubsequence(waiting, failed(PAY), after(Paths.deniedCall("pay")));
    }

    @Test
    void a_denied_call_and_a_failed_one_are_completed() {
      var denied = call("d", "erase");
      var broken = call("b", "pay");
      Approver no = _ -> Awaited.ready(ApprovalResult.denied("never"));
      var harness =
          told(
              new ScriptedModel(callingThenAnswering(denied, broken)),
              config ->
                  config
                      .tool(Harnesses.echo("erase"), no)
                      .tool(
                          Harnesses.tool("pay", one -> ToolResult.failed(one, "no funds")),
                          Approver.allow())
                      .listener(hearing(heard)));

      harness.tell(agent, "pay it");

      awaitEnded(heard);
      assertThat(events())
          .contains(failed(denied), failed(broken))
          .noneMatch(TurnEvent.ApprovalRequested.class::isInstance);
    }

    @Test
    void a_call_answered_while_its_approver_was_at_work_is_not_then_said_to_wait() {
      Approver bot =
          request -> {
            factory
                .replies()
                .approve(type, agent, request.idempotencyKey(), ApprovalResult.denied("no"));
            return Awaited.deferred();
          };
      var harness =
          told(
              paying(), config -> config.tool(Harnesses.echo("pay"), bot).listener(hearing(heard)));

      harness.tell(agent, "pay it");

      awaitEnded(heard);
      await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);
      await().pollDelay(Duration.ofSeconds(1)).atMost(LIMIT).until(() -> true);
      assertThat(events())
          .contains(failed(PAY))
          .noneMatch(TurnEvent.ApprovalRequested.class::isInstance);
    }

    @Test
    void a_call_that_is_given_up_on_is_completed() {
      var harness =
          told(
              paying(),
              config ->
                  config
                      .tool(
                          Harnesses.tool(
                              "pay",
                              _ -> {
                                throw new IllegalStateException("broke");
                              }),
                          Approver.allow())
                      .listener(hearing(heard)));

      harness.tell(agent, "pay it");

      awaitEnded(heard);
      assertThat(events()).containsOnlyOnce(failed(PAY));
    }

    @Test
    void the_end_of_a_turn_says_the_path_it_took() {
      var erase = call("d", "erase");
      var pay = call("b", "pay");
      Approver no = _ -> Awaited.ready(ApprovalResult.denied("never"));
      var harness =
          told(
              new ScriptedModel(callingThenAnswering(pay, erase)),
              config ->
                  config
                      .tool(Harnesses.echo("erase"), no)
                      .tool(Harnesses.echo("pay"), Approver.allow())
                      .listener(hearing(heard)));

      harness.tell(agent, "pay it");

      awaitEnded(heard);
      assertThat(events())
          .filteredOn(TurnEvent.TurnEnded.class::isInstance)
          .containsExactly(after(Paths.deniedCall("erase"), Paths.ok("pay")));
    }

    @Test
    void the_end_of_a_turn_whose_input_cannot_be_used_says_it_failed() {
      server = Harnesses.server();
      var outcomes = new Outcomes<String>();
      // The input is rendered when it is asked, and again when its turn starts, which is when
      // this one cannot be used.
      var rendered = new AtomicInteger();
      InputRenderer<String> renderer =
          input -> {
            if (input.equals("two") && rendered.incrementAndGet() > 1) {
              throw new IllegalStateException("cannot");
            }
            return List.of(new Block.Text(input));
          };
      var model =
          new ScriptedModel(_ -> {
            pass(gate);
            return Samples.answer("done");
          });
      var harness =
          server
              .factory
              .harness(type.value())
              .input(String.class, renderer)
              .instructions("You answer.")
              .inference(model, OPTIONS)
              .listener(hearing(heard))
              .deliver(Ref.class, outcomes)
              .build();
      ask(harness, agent, "one");
      // Waits for the turn of the first, and is looked at only once that is over.
      var second = ask(harness, agent, "two");

      gate.countDown();

      assertThat(outcomes.of(second)).isInstanceOf(AskOutcome.Failed.class);
      // Of the first turn, and of the one that failed, whose end may be told twice.
      await()
          .atMost(LIMIT)
          .until(() ->
              events().stream()
                      .filter(TurnEvent.TurnEnded.class::isInstance)
                      .map(TurnEvent::turnId)
                      .distinct()
                      .count()
                  == 2);
      var ends =
          events().stream()
              .filter(TurnEvent.TurnEnded.class::isInstance)
              .map(TurnEvent.TurnEnded.class::cast)
              .filter(end -> !end.turnId().equals(FIRST))
              .toList();
      assertThat(ends)
          .isNotEmpty()
          .extracting(TurnEvent.TurnEnded::trajectory)
          .containsOnly(EndedTurn.withoutCalls(TurnOutcome.FAILED));
    }

    @Test
    void every_ending_is_told() {
      factory = Harnesses.factory();
      TurnPolicy stops = (stats, now) -> new TurnDecision.FailTurn("enough");
      var usual = TurnPolicy.calls(20, 25);

      // Answered, refused, failed, cut off and stopped.
      assertThat(endingsOf(answering(), usual)).isEqualTo(1);
      assertThat(endingsOf(new ScriptedModel(_ -> Samples.refusal()), usual)).isEqualTo(1);
      assertThat(endingsOf(new ScriptedModel(_ -> Samples.failure(Kind.PERMANENT)), usual))
          .isEqualTo(1);
      assertThat(
              endingsOf(
                  new ScriptedModel(_ ->
                      new InferenceResult.Truncated(
                          List.of(new Block.Text("so f")), Samples.USAGE)),
                  usual))
          .isEqualTo(1);
      assertThat(endingsOf(paying(), stops)).isEqualTo(1);
    }

    private long endingsOf(ScriptedModel model, TurnPolicy policy) {
      List<Heard> its = new CopyOnWriteArrayList<>();
      factory
          .harness(Harnesses.freshType().value())
          .input(String.class)
          .instructions("You pay bills.")
          .inference(model, OPTIONS)
          .tool(Harnesses.echo("pay"), Approver.allow())
          .turnPolicy(policy)
          .listener(hearing(its))
          .build()
          .tell(AgentId.random(), "pay it");
      awaitEnded(its);
      return events(its).stream()
          .filter(event -> event instanceof TurnEvent.TurnEnded && event.turnId().equals(FIRST))
          .count();
    }

    @Test
    void whoever_hears_that_a_call_waits_finds_it_marked() {
      factory = Harnesses.factory();
      List<Boolean> marked = new CopyOnWriteArrayList<>();
      var harness =
          factory
              .harness(type.value())
              .input(String.class)
              .instructions("You pay.")
              .inference(new ScriptedModel(callingThenAnswering(call("a", "pay"))), OPTIONS)
              .tool(Harnesses.echo("pay"), (Approver) _ -> Awaited.deferred())
              .listener(
                  TurnListener.of(l ->
                      l.onApprovalRequested((agentId, _) ->
                          marked.add(
                              database
                                  .sql(
                                      "SELECT put_off FROM nessy_approval_task"
                                          + " WHERE agent_id = ?")
                                  .param(agentId.value())
                                  .query(Boolean.class)
                                  .single()))))
              .build();

      harness.tell(agent, "pay it");

      await().atMost(LIMIT).until(() -> !marked.isEmpty());
      assertThat(marked).containsExactly(true);
    }
  }

  @Nested
  class A_subagent {

    @Test
    void a_call_whose_subagent_fails_is_completed_as_failed() {
      factory = Harnesses.factory();
      var child =
          subagent("pay", new ScriptedModel(_ -> Samples.failure(Kind.PERMANENT)), null, null);
      var asks = check("pay");
      factory
          .harness(type.value())
          .input(String.class)
          .instructions("You decide.")
          .inference(new ScriptedModel(callingThenAnswering(asks)), OPTIONS)
          .tool(child, Approver.allow())
          .listener((agentId, event) -> heard.add(new Heard(agentId, event)))
          .build()
          .tell(agent, "refund it");

      await().atMost(LIMIT).until(() -> events().contains(after(Paths.failedCall("pay"))));
      assertThat(events()).containsOnlyOnce(failed(asks));
    }

    @Test
    void a_subagents_events_reach_the_parents_listener_within_the_call() {
      factory = Harnesses.factory();
      List<Heard> childs = new CopyOnWriteArrayList<>();
      var child = subagent("check_fraud", writing(answering(), "clean"), hearing(childs), null);
      var asks = check("check_fraud");
      var parent =
          factory
              .harness(type.value())
              .input(String.class)
              .instructions("You decide.")
              .inference(new ScriptedModel(callingThenAnswering(asks)), OPTIONS)
              .tool(child, Approver.allow())
              .listener(hearing(heard))
              .build();

      parent.tell(agent, "refund it");

      var completed = succeeded(asks);
      await().atMost(LIMIT).until(() -> events().contains(answeredAfter("check_fraud")));
      var word = new TurnEvent.TextDelta(FIRST, "clean");
      assertThat(events())
          .containsSubsequence(
              requested(asks),
              inside(asks, STARTED),
              inside(asks, ANSWERED),
              completed,
              answeredAfter("check_fraud"))
          .containsSubsequence(
              inside(asks, MODEL_CALLED), inside(asks, word), inside(asks, ANSWERED), completed);
      assertThat(heard).extracting(Heard::agentId).containsOnly(agent);
      await().atMost(LIMIT).until(() -> childs.size() >= 4);
      assertThat(events(childs)).containsExactlyInAnyOrder(STARTED, MODEL_CALLED, word, ANSWERED);
    }

    @Test
    void an_event_two_agents_down_is_wrapped_twice_and_reaches_the_outermost_listener() {
      factory = Harnesses.factory();
      // Nobody listens to either subagent, and the outermost listener hears them both.
      var innermost = subagent("check_card", writing(answering(), "deep"), null, null);
      var inner = check("check_card");
      var middle =
          subagent("check_fraud", new ScriptedModel(callingThenAnswering(inner)), null, innermost);
      var outer = check("check_fraud");
      var parent =
          factory
              .harness(type.value())
              .input(String.class)
              .instructions("You decide.")
              .inference(new ScriptedModel(callingThenAnswering(outer)), OPTIONS)
              .tool(middle, Approver.allow())
              .listener(hearing(heard))
              .build();

      parent.tell(agent, "refund it");

      await().atMost(LIMIT).until(() -> events().contains(answeredAfter("check_fraud")));
      assertThat(events())
          .containsSubsequence(
              twice(outer, inner, MODEL_CALLED),
              twice(outer, inner, new TurnEvent.TextDelta(FIRST, "deep")),
              twice(outer, inner, ANSWERED),
              inside(outer, answeredAfter("check_card")),
              answeredAfter("check_fraud"))
          .contains(inside(outer, requested(inner)), twice(outer, inner, STARTED));
      assertThat(heard).extracting(Heard::agentId).containsOnly(agent);
    }

    private TurnEvent twice(Block.ToolCall outer, Block.ToolCall inner, TurnEvent event) {
      return inside(outer, inside(inner, event));
    }

    @Test
    void listeners_of_every_harness_and_of_this_one_both_hear() {
      factory = Harnesses.factory();
      var child = subagent("check_fraud", answering(), null, null);
      var asks = check("check_fraud");
      List<Heard> everyones = new CopyOnWriteArrayList<>();
      var chosen =
          new BuilderSteps.Chosen<String, Void>()
              .instructions("You decide.")
              .inference(new ScriptedModel(callingThenAnswering(asks)), OPTIONS)
              .tool(child, Approver.allow(), Customizer.withDefaults())
              .listener(hearing(heard));
      chosen.shared.listener(hearing(everyones));

      factory.tellHarness(type, String.class, null, chosen).tell(agent, "refund it");

      awaitEnded(heard);
      await()
          .atMost(LIMIT)
          .until(() ->
              everyones.stream().anyMatch(one -> one.event().equals(answeredAfter("check_fraud"))));
      assertThat(events()).contains(STARTED, answeredAfter("check_fraud"), inside(asks, STARTED));
      // Those of every harness hear the subagent itself, so nothing is wrapped for them.
      assertThat(events(everyones))
          .contains(STARTED, answeredAfter("check_fraud"))
          .noneMatch(TurnEvent.SubagentEvent.class::isInstance);
    }

    @Test
    void a_delivery_made_again_and_again_does_not_tell_the_end_each_time() {
      factory = Harnesses.factory();
      List<TurnEvent> parents = new CopyOnWriteArrayList<>();
      List<TurnEvent> childs = new CopyOnWriteArrayList<>();
      var harness =
          factory
              .harness(type.value())
              .input(String.class)
              .instructions("You decide.")
              .inference(new ScriptedModel(callingThenAnswering(check("check_fraud"))), OPTIONS)
              .tool(
                  checker(new ScriptedModel(_ -> Samples.answer("clean")), childs),
                  Approver.allow())
              .listener((_, event) -> parents.add(event))
              .build();
      // The parent cannot take the answer for a while, as when its database fails.
      database.sql("CREATE SEQUENCE " + trigger + "_tries").update();
      database
          .sql(
              ("CREATE FUNCTION %1$s() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN"
                      + " PERFORM nextval('%1$s_tries'); RAISE EXCEPTION 'away'; END $$")
                  .formatted(trigger))
          .update();
      database
          .sql(
              ("CREATE TRIGGER %1$s BEFORE DELETE ON nessy_subagent_call FOR EACH ROW"
                      + " WHEN (OLD.agent_id = '%2$s') EXECUTE FUNCTION %1$s()")
                  .formatted(trigger, agent.value()))
          .update();

      harness.tell(agent, "refund it");

      await()
          .atMost(Duration.ofSeconds(60))
          .until(() ->
              database
                      .sql(
                          "SELECT CASE WHEN is_called THEN last_value ELSE 0 END FROM "
                              + trigger
                              + "_tries")
                      .query(Long.class)
                      .single()
                  >= 4);
      database.sql("DROP FUNCTION " + trigger + " CASCADE").update();
      await()
          .atMost(Duration.ofSeconds(60))
          .until(() -> count(parents, TurnEvent.TurnEnded.class) == 1);
      assertThat(count(childs, TurnEvent.TurnEnded.class)).isBetween(1L, 2L);
    }

    @Test
    void a_subagents_event_names_the_parents_turn_and_holds_its_own() {
      factory = Harnesses.factory();
      List<TurnEvent> parents = new CopyOnWriteArrayList<>();
      List<TurnEvent> childs = new CopyOnWriteArrayList<>();
      var asked = new AtomicInteger();
      var model =
          new ScriptedModel(_ ->
              asked.incrementAndGet() == 2
                  ? Samples.calls(check("check_fraud"))
                  : Samples.answer("done"));
      var harness =
          factory
              .harness(type.value())
              .input(String.class)
              .instructions("You decide.")
              .inference(model, OPTIONS)
              .tool(
                  checker(new ScriptedModel(_ -> Samples.answer("clean")), childs),
                  Approver.allow())
              .listener((_, event) -> parents.add(event))
              .build();
      harness.tell(agent, "first");
      await().atMost(LIMIT).until(() -> count(parents, TurnEvent.TurnEnded.class) == 1);

      harness.tell(agent, "second");

      await().atMost(LIMIT).until(() -> count(parents, TurnEvent.TurnEnded.class) == 2);
      var second =
          parents.stream()
              .filter(TurnEvent.TurnStarted.class::isInstance)
              .map(TurnEvent::turnId)
              .toList()
              .getLast();
      var inside =
          parents.stream()
              .filter(TurnEvent.SubagentEvent.class::isInstance)
              .map(TurnEvent.SubagentEvent.class::cast)
              .toList();
      assertThat(second).isNotEqualTo(TurnId.of(1));
      assertThat(inside).isNotEmpty().allMatch(event -> event.turnId().equals(second));
      assertThat(inside).allMatch(event -> event.event().turnId().equals(TurnId.of(1)));
    }
  }

  @Nested
  class What_is_saved {

    @Test
    void a_turn_is_told_to_have_ended_once_that_is_saved() {
      List<Integer> saved = new CopyOnWriteArrayList<>();
      TurnListener looking =
          TurnListener.of(l ->
              l.onTurnEnded((agentId, _) ->
                  saved.add(
                      database
                          .sql(
                              "SELECT count(*) FROM pawl_event WHERE instance_id = ?"
                                  + " AND convert_from(body, 'UTF8') LIKE '%inference-answered%'")
                          .param(agentId.value().toString())
                          .query(Integer.class)
                          .single())));
      var harness = told(answering(), withPay(looking));
      // Holds the transaction open after the end is written.
      trigger("AFTER", "pawl_event", "inference-answered", "PERFORM pg_sleep(1);");

      harness.tell(agent, "one");

      await().atMost(LIMIT).until(() -> !saved.isEmpty());
      assertThat(saved).containsExactly(1);
    }

    @Test
    void every_event_names_its_turn_and_every_turns_end_is_heard() {
      var harness = listened(answering());

      harness.tell(agent, "one");
      harness.tell(agent, "two");

      await()
          .atMost(LIMIT)
          .until(
              () -> events().stream().filter(TurnEvent.TurnEnded.class::isInstance).count() == 2);
      var named = events().stream().map(TurnEvent::turnId).distinct().sorted().toList();
      assertThat(named).hasSize(2).first().isEqualTo(FIRST);
      for (TurnId turn : named) {
        assertThat(events().stream().filter(event -> event.turnId().equals(turn)).toList())
            .containsExactlyInAnyOrder(
                new TurnEvent.TurnStarted(turn),
                new TurnEvent.ModelCalled(turn),
                new TurnEvent.TurnEnded(turn, Paths.answered()))
            .containsSubsequence(new TurnEvent.TurnStarted(turn), new TurnEvent.ModelCalled(turn));
      }
    }

    @Test
    void a_turn_that_ends_without_a_model_call_tells_its_start_before_its_end() {
      var harness =
          told(
              answering(),
              config ->
                  config
                      .history(_ -> {
                        throw new IllegalStateException("no history");
                      })
                      .listener(hearing(heard)));

      harness.tell(agent, "one");

      awaitEnded(heard);
      assertThat(events())
          .containsExactly(
              STARTED, new TurnEvent.TurnEnded(FIRST, EndedTurn.withoutCalls(TurnOutcome.FAILED)));
    }

    @Test
    void a_step_that_rolled_back_is_not_told() {
      var harness = listened(answering());

      Harnesses.transactions()
          .executeWithoutResult(status -> {
            harness.tell(agent, "never");
            status.setRollbackOnly();
          });
      harness.tell(agent, "once");

      turns.atLeast(1);
      await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);
      awaitEnded(heard);
      assertThat(events()).containsExactlyInAnyOrder(STARTED, MODEL_CALLED, ANSWERED);
    }

    @Test
    void a_model_call_that_keeps_throwing_does_not_tell_the_start_each_time() {
      factory = Harnesses.factory();
      List<TurnEvent> parents = new CopyOnWriteArrayList<>();
      var harness =
          factory
              .harness(type.value())
              .input(String.class)
              .instructions("You answer.")
              .inference(
                  new ScriptedModel(_ -> {
                    throw new IllegalStateException("away");
                  }),
                  OPTIONS)
              .listener((_, event) -> parents.add(event))
              .build();

      harness.tell(agent, "one");

      await()
          .atMost(Duration.ofSeconds(60))
          .until(() -> count(parents, TurnEvent.TurnEnded.class) >= 1);
      assertThat(count(parents, TurnEvent.TurnStarted.class)).isBetween(1L, 2L);
    }
  }

  @Nested
  class A_listener {

    @Test
    void a_listener_that_throws_fails_no_turn_and_the_others_hear() {
      TurnListener broken =
          (_, _) -> {
            throw new IllegalStateException("broken");
          };
      var harness = told(answering(), withPay(broken, hearing(heard)));

      harness.tell(agent, "pay it");

      assertThat(turns.atLeast(1)).hasSize(1);
      await().atMost(LIMIT).until(() -> heard.size() >= 3);
      assertThat(events()).containsExactlyInAnyOrder(STARTED, MODEL_CALLED, ANSWERED);
    }

    @Test
    void that_is_slow_does_not_hold_up_the_agent() {
      var held = new CountDownLatch(1);
      var harness = told(answering(), withPay(stuck(held)));
      var agents = Stream.generate(AgentId::random).limit(20).toList();

      agents.forEach(each -> harness.tell(each, "pay it"));

      // No listener hears of a turn's end while one is stuck, so what is saved says it.
      await()
          .atMost(LIMIT)
          .until(() ->
              agents.stream()
                  .allMatch(each ->
                      factory.turns(type, each).values().stream()
                          .anyMatch(turn -> turn.result().isPresent())));
      // The stuck one is told on another thread, so it may not have been reached yet.
      await().atMost(LIMIT).until(() -> held.getCount() == 0);
      assertThat(gate.getCount()).isOne();
    }

    @Test
    void a_listener_with_a_thread_of_its_own_holds_nobody_up() {
      var held = new CountDownLatch(20);
      var harness = told(answering(), withPay(stuck(held).async(), hearing(heard)));

      for (int i = 0; i < 20; i++) {
        harness.tell(AgentId.random(), "pay it");
      }

      assertThat(turns.atLeast(20)).hasSize(20);
      // The listener behind it hears everything, and it is called again while it is still held.
      await().atMost(LIMIT).until(() -> events().stream().filter(ANSWERED::equals).count() == 20);
      assertThat(held.getCount()).isZero();
      assertThat(gate.getCount()).isOne();
    }

    private TurnListener stuck(CountDownLatch held) {
      return (_, _) -> {
        held.countDown();
        try {
          gate.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      };
    }
  }

  @Nested
  class With_nobody_listening {

    private List<String> savedByTelling(TellHarness<String> harness) {
      return Harnesses.transactions()
          .execute(_ -> {
            harness.tell(agent, "pay it");
            // Read before the commit, so that none of it has been performed yet.
            return JdbcClient.create(Harnesses.dataSource())
                .sql(
                    "SELECT convert_from(body, 'UTF8') FROM pawl_task"
                        + " WHERE instance_id = ? ORDER BY position")
                .param(agent.value().toString())
                .query(String.class)
                .list();
          });
    }

    @Test
    void no_task_is_saved_to_tell_a_listener() {
      var harness = listened(answering());

      assertThat(savedByTelling(harness)).singleElement().asString().contains("perform");
    }

    @Test
    void a_model_is_asked_with_its_words_streamed_though_nobody_listens() {
      var model =
          answering()
              .writing(narrator -> {
                narrator.thinking("hm");
                narrator.text("done");
              });
      var harness = told(model, _ -> {});

      harness.tell(agent, "pay it");

      assertThat(turns.atLeast(1)).hasSize(1);
      assertThat(model.shown).hasSize(1);
      assertThat(model.narrators).hasSize(1);
    }

    @Test
    void adding_a_narrator_does_not_change_what_the_provider_is_given() {
      var model = answering();
      var silent = told(model, withPay());
      var narratedType = Harnesses.freshType();
      var narratedSettings =
          factory
              .harness(narratedType.value())
              .input(String.class)
              .instructions("You pay bills.")
              .inference(model, OPTIONS)
              .listener(turns.of(factory, narratedType))
              .tool(Harnesses.echo("pay"), Approver.allow());
      narratedSettings.listener(hearing(heard));
      var narrated = narratedSettings.build();

      silent.tell(agent, "pay it");
      turns.atLeast(1);
      narrated.tell(AgentId.random(), "pay it");
      turns.atLeast(2);

      assertThat(model.narrators).hasSize(2);
      assertThat(model.shown).hasSize(2);
      assertThat(model.shown.getLast()).isEqualTo(model.shown.getFirst());
      assertThat(model.asked.getLast()).isEqualTo(model.asked.getFirst());
    }
  }

  @Nested
  class An_asked_agent {

    @Test
    void is_heard_too() {
      server = Harnesses.server();
      var outcomes = new Outcomes<String>();
      var harness =
          server
              .factory
              .harness(type.value())
              .input(String.class)
              .instructions("You answer.")
              .inference(answering(), OPTIONS)
              .listener(hearing(heard))
              .deliver(Ref.class, outcomes)
              .build();

      var recipient = ask(harness, agent, "what is it");

      assertThat(outcomes.of(recipient)).isInstanceOf(AskOutcome.Answered.class);
      await().atMost(LIMIT).until(() -> heard.size() >= 3);
      assertThat(events()).containsExactlyInAnyOrder(STARTED, MODEL_CALLED, ANSWERED);
    }
  }
}
