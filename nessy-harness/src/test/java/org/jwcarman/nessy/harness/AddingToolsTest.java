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
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.call;
import static org.jwcarman.nessy.harness.Harnesses.callingThenAnswering;
import static org.jwcarman.nessy.harness.Harnesses.echo;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.pawl.TaskPolicy;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.tool.Tool;
import org.jwcarman.varve.tool.ToolSource;
import org.jwcarman.varve.tool.annotation.AnnotatedTools;
import org.jwcarman.varve.tool.annotation.ToolMethod;

/** The ways an agent is given tools. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AddingToolsTest {

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface Seen {
    @JsonTypeName("seen")
    record High(String sensor) implements Seen {}
  }

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface Heard {
    @JsonTypeName("heard")
    record Loud(String sensor) implements Heard {}
  }

  record Question(String about) {}

  record Price(String amount) {}

  public static final class Lookups {
    @ToolMethod("Looks it up")
    public String lookUp() {
      return "looked up";
    }
  }

  public static final class WantsHeard {
    @ToolMethod("Does it")
    public String act(ToolContext<Heard> context) {
      return "done";
    }
  }

  public static final class SameName {
    @ToolMethod(value = "Looks elsewhere", name = "lookUp")
    public String other() {
      return "elsewhere";
    }
  }

  public static final class AsksPricing {
    @ToolMethod(value = "Works out a price", name = "get_price")
    public String price() {
      return "1";
    }
  }

  /** What a call was given. */
  record Given(AgentId agentId, IdempotencyKey key) {}

  public static final class AnyContext {
    private final List<Given> given = new CopyOnWriteArrayList<>();
    private final AtomicInteger attempts = new AtomicInteger();

    @ToolMethod("Does it")
    public String act(ToolContext<?> context) {
      given.add(new Given(context.agentId(), context.idempotencyKey()));
      if (attempts.incrementAndGet() == 1) {
        throw new IllegalStateException("try me again");
      }
      return "done";
    }

    @ToolMethod("Does it, saying nothing of facts")
    public String raw(ToolContext context) {
      given.add(new Given(context.agentId(), context.idempotencyKey()));
      return "done";
    }
  }

  private final HarnessFactory factory = Harnesses.factory();
  private final Turns turns = new Turns();

  @AfterEach
  void close() {
    factory.close();
  }

  private Subagent pricing(HarnessFactory on, String name) {
    return on.harness(Harnesses.freshType().value())
        .input(Question.class)
        .instructions("You work out prices.")
        .inference(new ScriptedModel(context -> Samples.answer("42")), OPTIONS)
        .answer(String.class)
        .subagent(name, "Works out a price")
        .build();
  }

  private HarnessBuilder.Settings<String, Void> agent(AgentType type, ScriptedModel model) {
    return factory
        .harness(type.value())
        .input(String.class)
        .instructions("You sell things.")
        .inference(model, OPTIONS)
        .listener(turns.of(factory, type));
  }

  private static ScriptedModel answering() {
    return new ScriptedModel(context -> Samples.answer("done"));
  }

  private static List<String> offered(ScriptedModel model, int request) {
    return model.shown.get(request).tools().stream().map(ToolDescriptor::name).toList();
  }

  private static Block.ToolCall asking(String id, String tool) {
    return new Block.ToolCall(id, tool, "{\"about\":\"a bolt\"}");
  }

  private static List<ToolResult> results(Turn turn) {
    return turn.exchanges().getLast().results();
  }

  @Test
  void each_kind_of_tool_reaches_the_model_and_runs() {
    var calls =
        List.of(
            call("a", "one"),
            call("b", "two"),
            call("c", "lookUp"),
            asking("d", "get_price"),
            call("e", "three"),
            call("f", "four"),
            asking("g", "get_cost"));
    var model = new ScriptedModel(callingThenAnswering(calls.toArray(Block.ToolCall[]::new)));
    ToolSource several = () -> List.of(echo("two"));
    ToolSource more = () -> List.of(echo("four"));
    Customizer<ToolsConfig<Void>> retried = tools -> tools.taskPolicy(TaskPolicy.retrying(2));
    var harness =
        agent(Harnesses.freshType(), model)
            .tool(echo("one"), Approver.allow())
            .toolSource(several, Approver.allow())
            .toolMethods(new Lookups(), Approver.allow())
            .tool(pricing(factory, "get_price"), Approver.allow())
            .tool(echo("three"), Approver.allow(), retried)
            .toolSource(more, Approver.allow(), retried)
            .tool(pricing(factory, "get_cost"), Approver.allow(), retried)
            .build();

    harness.tell(AgentId.random(), "sell");
    var turn = turns.atLeast(1).getFirst();

    assertThat(offered(model, 0))
        .containsExactly("one", "two", "lookUp", "get_price", "three", "four", "get_cost");
    assertThat(results(turn))
        .containsExactly(
            ToolResult.of(calls.get(0), "one done"),
            ToolResult.of(calls.get(1), "two done"),
            ToolResult.of(calls.get(2), "looked up"),
            ToolResult.of(calls.get(3), "42"),
            ToolResult.of(calls.get(4), "three done"),
            ToolResult.of(calls.get(5), "four done"),
            ToolResult.of(calls.get(6), "42"));
  }

  @Test
  void tool_methods_can_have_settings_of_their_own() {
    var model = new ScriptedModel(callingThenAnswering(call("a", "lookUp")));
    var seen = new CopyOnWriteArrayList<ApprovalRequest>();
    var harness =
        agent(Harnesses.freshType(), model)
            .toolMethods(
                new Lookups(),
                request -> {
                  seen.add(request);
                  return Awaited.ready(ApprovalResult.approved());
                },
                tools -> tools.enricher(request -> request.evidence("limit", "5")))
            .build();

    harness.tell(AgentId.random(), "sell");
    turns.atLeast(1);

    assertThat(seen).hasSize(1);
    assertThat(seen.getFirst().evidence().get("limit").asString()).isEqualTo("5");
  }

  @Test
  void the_tools_of_every_agent_reach_the_model_too() {
    var model = new ScriptedModel(callingThenAnswering(call("a", "one"), call("b", "lookUp")));
    var config = new BuilderSteps.Chosen<String, Void>().instructions("Hi.");
    var type = Harnesses.freshType();
    config.inference(model, OPTIONS).listener(turns.of(factory, type));
    config.shared.tool(echo("one"), Approver.allow(), TaskPolicy.retrying(2));
    config.shared.toolSource(() -> List.of(echo("two")), Approver.allow());
    config.shared.toolMethods(new Lookups(), Approver.allow());
    config.shared.tool(echo("three"), Approver.allow());
    config.shared.toolSource(() -> List.of(echo("four")), Approver.allow(), TaskPolicy.retrying(2));
    config.shared.toolMethods(new AsksPricing(), Approver.allow(), TaskPolicy.retrying(2));
    var harness = factory.tellHarness(type, String.class, null, config);

    harness.tell(AgentId.random(), "sell");
    var turn = turns.atLeast(1).getFirst();

    assertThat(offered(model, 0))
        .containsExactly("one", "two", "lookUp", "three", "four", "get_price");
    assertThat(results(turn))
        .containsExactly(
            ToolResult.of(call("a", "one"), "one done"),
            ToolResult.of(call("b", "lookUp"), "looked up"));
  }

  @Test
  void a_subagent_that_answers_with_a_record_is_offered_with_its_shape() {
    var model = answering();
    var priced =
        factory
            .harness(Harnesses.freshType().value())
            .input(Question.class)
            .instructions("You work out prices.")
            .inference(new ScriptedModel(context -> Samples.answer("{}")), OPTIONS)
            .answer(Price.class)
            .subagent("get_price", "Works out a price")
            .build();
    var harness = agent(Harnesses.freshType(), model).tool(priced, Approver.allow()).build();

    harness.tell(AgentId.random(), "sell");
    turns.atLeast(1);

    assertThat(model.shown.getFirst().tools())
        .singleElement()
        .extracting(ToolDescriptor::output)
        .isEqualTo(Optional.of(JsonShape.of(Price.class).schema()));
  }

  @Test
  void a_subagent_that_answers_in_text_is_offered_with_no_shape() {
    var model = answering();
    var harness =
        agent(Harnesses.freshType(), model)
            .tool(pricing(factory, "get_price"), Approver.allow())
            .build();

    harness.tell(AgentId.random(), "sell");
    turns.atLeast(1);

    assertThat(model.shown.getFirst().tools())
        .singleElement()
        .extracting(ToolDescriptor::output)
        .isEqualTo(Optional.empty());
  }

  @Test
  void a_subagent_can_be_offered_only_at_times_and_have_an_enricher_of_its_own() {
    var open = new AtomicBoolean();
    var seen = new CopyOnWriteArrayList<ApprovalRequest>();
    var model =
        new ScriptedModel(context ->
            context.activeTurn().exchanges().isEmpty() && !context.tools().isEmpty()
                ? Samples.calls(asking("a", "get_price"))
                : Samples.answer("done"));
    var harness =
        agent(Harnesses.freshType(), model)
            .tool(
                pricing(factory, "get_price"),
                request -> {
                  seen.add(request);
                  return Awaited.ready(ApprovalResult.approved());
                },
                tools ->
                    tools
                        .offerWhen((tool, context) -> open.get())
                        .enricher(request -> request.evidence("limit", "5")))
            .build();
    var agent = AgentId.random();

    harness.tell(agent, "closed");
    turns.atLeast(1);
    open.set(true);
    harness.tell(agent, "open");
    var turn = turns.atLeast(2).get(1);

    assertThat(offered(model, 0)).isEmpty();
    assertThat(offered(model, 1)).containsExactly("get_price");
    assertThat(seen).hasSize(1);
    assertThat(seen.getFirst().evidence().get("limit").asString()).isEqualTo("5");
    assertThat(results(turn)).containsExactly(ToolResult.of(asking("a", "get_price"), "42"));
  }

  @Test
  void a_subagent_is_waited_for_as_long_as_an_approval_whatever_its_policy_says() {
    var timing =
        new Timing(
            Harnesses.QUICK.attempt(),
            Duration.ofSeconds(2),
            Harnesses.QUICK.retryPauses(),
            Harnesses.QUICK.pollEvery());
    try (var hurried = Harnesses.factory(timing)) {
      var silent =
          hurried
              .harness(Harnesses.freshType().value())
              .input(Question.class)
              .instructions("You work out prices.")
              .inference(new ScriptedModel(callingThenAnswering(call("l", "look_up"))), OPTIONS)
              .tool(echo("look_up"), request -> Awaited.deferred())
              .answer(String.class)
              .subagent("get_price", "Works out a price")
              .build();
      var waiting = Harnesses.freshType();
      var harness =
          hurried
              .harness(waiting.value())
              .input(String.class)
              .instructions("You sell things.")
              .inference(new ScriptedModel(callingThenAnswering(asking("a", "get_price"))), OPTIONS)
              .listener(turns.of(hurried, waiting))
              .tool(
                  silent,
                  Approver.allow(),
                  tools ->
                      tools.taskPolicy(TaskPolicy.retrying(2).totalTimeout(Duration.ofDays(30))))
              .build();

      harness.tell(AgentId.random(), "sell");
      var turn = turns.atLeast(1).getFirst();

      assertThat(results(turn)).hasSize(1).allMatch(ToolResult::failed);
    }
  }

  @Test
  void a_method_that_wants_other_facts_is_refused_by_build() {
    var type = Harnesses.freshType();
    var settings =
        factory
            .harness(type.value())
            .input(String.class)
            .facts(Seen.class, Customizer.withDefaults())
            .instructions("You watch.")
            .inference(answering(), OPTIONS)
            .toolMethods(new WantsHeard(), Approver.allow());

    assertThatThrownBy(settings::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "WantsHeard.act takes a ToolContext<Heard>, but the facts of \""
                + type.value()
                + "\" are Seen");
  }

  @Test
  void a_method_that_wants_facts_is_refused_for_an_agent_without_any() {
    var type = Harnesses.freshType();
    var settings = agent(type, answering()).toolMethods(new WantsHeard(), Approver.allow());

    assertThatThrownBy(settings::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "WantsHeard.act takes a ToolContext<Heard>, but \"" + type.value() + "\" has no facts");
  }

  @Test
  void a_method_that_takes_any_context_works_with_and_without_facts() {
    var calls = new Block.ToolCall[] {call("a", "act"), call("b", "raw")};
    var without = new AnyContext();
    var with = new AnyContext();
    Customizer<ToolsConfig<Void>> retried = tools -> tools.taskPolicy(TaskPolicy.retrying(2));
    var plain =
        agent(Harnesses.freshType(), new ScriptedModel(callingThenAnswering(calls)))
            .toolMethods(without, Approver.allow(), retried)
            .build();
    var knowingType = Harnesses.freshType();
    var knowing =
        factory
            .harness(knowingType.value())
            .input(String.class)
            .facts(Seen.class, Customizer.withDefaults())
            .instructions("You watch.")
            .inference(new ScriptedModel(callingThenAnswering(calls)), OPTIONS)
            .listener(turns.of(factory, knowingType))
            .toolMethods(with, Approver.allow(), tools -> tools.taskPolicy(TaskPolicy.retrying(2)))
            .build();

    plain.tell(AgentId.random(), "go");
    turns.atLeast(1);
    knowing.tell(AgentId.random(), "go");
    var heard = turns.atLeast(2);

    assertThat(heard)
        .hasSize(2)
        .allSatisfy(turn ->
            assertThat(results(turn))
                .containsExactly(ToolResult.of(calls[0], "done"), ToolResult.of(calls[1], "done")));
    for (var tools : List.of(without, with)) {
      // The method that was tried again was given the key it was given the first time.
      var keys = tools.given.stream().map(Given::key).toList();
      assertThat(keys).hasSize(3);
      assertThat(keys.stream().distinct()).hasSize(2);
    }
  }

  @Test
  void one_object_serves_two_agents_and_each_call_gets_its_own_context() {
    var shared = new AnyContext();
    shared.attempts.incrementAndGet();
    var first =
        agent(Harnesses.freshType(), new ScriptedModel(callingThenAnswering(call("a", "act"))))
            .toolMethods(shared, Approver.allow())
            .build();
    var second =
        agent(Harnesses.freshType(), new ScriptedModel(callingThenAnswering(call("a", "act"))))
            .toolMethods(shared, Approver.allow())
            .build();
    var one = AgentId.random();
    var two = AgentId.random();

    first.tell(one, "go");
    turns.atLeast(1);
    second.tell(two, "go");
    turns.atLeast(2);

    assertThat(shared.given).extracting(Given::agentId).containsExactly(one, two);
    assertThat(shared.given.stream().map(Given::key).distinct()).hasSize(2);
  }

  @Test
  void an_object_without_tool_methods_is_refused() {
    var settings = agent(Harnesses.freshType(), answering());
    var nothing = new Object();
    var approver = Approver.allow();

    assertThatThrownBy(() -> settings.toolMethods(nothing, approver))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("@ToolMethod");
  }

  @Test
  void a_plain_source_whose_method_takes_a_context_is_refused_when_it_is_made() {
    var tools = new WantsHeard();

    assertThatThrownBy(() -> AnnotatedTools.of(tools))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("context");
  }

  @Test
  void two_tools_with_one_name_are_refused() {
    var type = Harnesses.freshType();
    var methods =
        agent(type, answering())
            .toolMethods(new Lookups(), Approver.allow())
            .toolMethods(new SameName(), Approver.allow());
    var other = Harnesses.freshType();
    var subagent =
        agent(other, answering())
            .tool(pricing(factory, "get_price"), Approver.allow())
            .toolMethods(new AsksPricing(), Approver.allow());

    assertThatThrownBy(methods::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(type.value())
        .hasMessageContaining("lookUp");
    assertThatThrownBy(subagent::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(other.value())
        .hasMessageContaining("get_price");
  }

  @Test
  void a_policy_given_for_a_subagent_says_how_often_it_is_asked() {
    var asked = new AtomicInteger();
    var unaskable =
        factory
            .harness(Harnesses.freshType().value())
            .input(
                Question.class,
                question -> {
                  asked.incrementAndGet();
                  throw new IllegalStateException("cannot be shown");
                })
            .instructions("You work out prices.")
            .inference(answering(), OPTIONS)
            .answer(String.class)
            .subagent("get_price", "Works out a price")
            .build();
    var harness =
        agent(
                Harnesses.freshType(),
                new ScriptedModel(callingThenAnswering(asking("a", "get_price"))))
            .tool(
                unaskable,
                Approver.allow(),
                tools -> tools.taskPolicy(TaskPolicy.once(Duration.ofSeconds(30))))
            .build();

    harness.tell(AgentId.random(), "sell");
    var turn = turns.atLeast(1).getFirst();

    assertThat(results(turn)).hasSize(1).allMatch(ToolResult::failed);
    assertThat(asked).hasValue(1);
  }

  /** A tool that fails the first time it is called, and answers after that. */
  private static Tool failingOnce(String name) {
    var tried = new AtomicInteger();
    return Harnesses.tool(
        name,
        it -> {
          if (tried.incrementAndGet() == 1) {
            throw new IllegalStateException("try me again");
          }
          return ToolResult.of(it, name + " done");
        });
  }

  @Test
  void the_policy_of_a_tool_of_every_agent_is_used() {
    var methods = new AnyContext();
    var sourced = failingOnce("two");
    var config = new BuilderSteps.Chosen<String, Void>().instructions("Hi.");
    var type = Harnesses.freshType();
    config
        .inference(
            new ScriptedModel(
                callingThenAnswering(call("a", "one"), call("b", "two"), call("c", "act"))),
            OPTIONS)
        .listener(turns.of(factory, type));
    config.shared.tool(failingOnce("one"), Approver.allow(), TaskPolicy.retrying(2));
    config.shared.toolSource(() -> List.of(sourced), Approver.allow(), TaskPolicy.retrying(2));
    config.shared.toolMethods(methods, Approver.allow(), TaskPolicy.retrying(2));
    var harness = factory.tellHarness(type, String.class, null, config);

    harness.tell(AgentId.random(), "sell");
    var turn = turns.atLeast(1).getFirst();

    assertThat(results(turn))
        .containsExactly(
            ToolResult.of(call("a", "one"), "one done"),
            ToolResult.of(call("b", "two"), "two done"),
            ToolResult.of(call("c", "act"), "done"));
  }

  @Test
  void a_refused_build_leaves_the_name_free() {
    var type = Harnesses.freshType();
    var clashing =
        agent(type, answering())
            .tool(pricing(factory, "get_price"), Approver.allow())
            .toolMethods(new AsksPricing(), Approver.allow());
    assertThatThrownBy(clashing::build).isInstanceOf(IllegalArgumentException.class);

    var harness = agent(type, answering()).build();
    harness.tell(AgentId.random(), "sell");

    assertThat(turns.atLeast(1)).hasSize(1);
  }

  @Test
  void a_subagent_of_another_factory_is_refused() {
    try (var elsewhere = Harnesses.factory()) {
      var type = Harnesses.freshType();
      var settings =
          agent(type, answering()).tool(pricing(elsewhere, "get_price"), Approver.allow());

      assertThatThrownBy(settings::build)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage(type.value() + ": the subagent get_price was not made by this factory");
    }
  }
}
