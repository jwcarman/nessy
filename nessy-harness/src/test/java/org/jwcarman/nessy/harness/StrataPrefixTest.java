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
import static org.jwcarman.nessy.harness.Harnesses.call;
import static org.jwcarman.nessy.harness.Harnesses.echo;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;
import javax.crypto.KeyGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.jwcarman.codec.crypto.EnvelopeCodec;
import org.jwcarman.codec.crypto.JceDataKeyProvider;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest;
import org.jwcarman.nessy.harness.ReturnFact.OrderConfirmed;
import org.jwcarman.nessy.harness.ReturnFact.ReasonGiven;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.InferenceResult.Failure.Kind;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.spi.Rendering;
import org.jwcarman.varve.tool.annotation.ToolMethod;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Within a turn, each call's request begins as the one before it did. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class StrataPrefixTest {

  private final List<HarnessFactory> started = new ArrayList<>();
  private final Harnesses.Turns turns = new Harnesses.Turns();
  private final AgentId agent = AgentId.random();
  private final AgentType type = Harnesses.freshType();
  private final List<ApprovalRequest> inbox = new CopyOnWriteArrayList<>();

  @AfterEach
  void close() {
    started.forEach(HarnessFactory::close);
  }

  private HarnessFactory start() {
    var factory = Harnesses.factory();
    started.add(factory);
    return factory;
  }

  /** Changes what is known in each of its calls. */
  public static final class Confirming {
    private final AtomicInteger done = new AtomicInteger();

    @ToolMethod("Confirms the order")
    public String confirm(ToolContext<ReturnFact> context) {
      int now = done.incrementAndGet();
      if (now > 1) {
        context.refute(new OrderConfirmed("A-" + (now - 1)));
      }
      context.establish(new OrderConfirmed("A-" + now));
      return "confirmed";
    }
  }

  private TellHarness<String> knowing(
      HarnessFactory factory,
      ScriptedModel model,
      KnowledgeRenderer<ReturnFact> renderer,
      Customizer<HarnessBuilder.Settings<String, ReturnFact>> more) {
    var settings =
        factory
            .harness(type.value())
            .input(String.class)
            .facts(
                ReturnFact.class,
                facts -> {
                  facts.fromInput((input, context) -> context.establish(new ReasonGiven(input)));
                  if (renderer != null) {
                    facts.shownAs(renderer);
                  }
                })
            .instructions("You help.")
            .inference(model, OPTIONS)
            .toolMethods(new Confirming(), Approver.allow())
            .tool(
                echo("wait"),
                request -> {
                  inbox.add(request);
                  return Awaited.deferred();
                })
            .listener(turns.of(factory, type));
    more.customize(settings);
    return settings.build();
  }

  private static ScriptedModel calling(String... tools) {
    return new ScriptedModel(context -> next(context, tools));
  }

  private static InferenceResult next(InferenceContext context, String... tools) {
    int done = context.activeTurn().exchanges().size();
    return done < tools.length
        ? Samples.calls(call("c" + done, tools[done]))
        : Samples.answer("done");
  }

  private static BiFunction<AgentId, Turn, String> saying(String text) {
    return (_, _) -> text;
  }

  private static BiFunction<AgentId, Turn, String> inTurn(String... texts) {
    var asked = new AtomicInteger();
    return (_, _) -> texts[Math.min(asked.getAndIncrement(), texts.length - 1)];
  }

  private static List<List<Section>> ambientOf(InferenceContext context) {
    var active = context.activeTurn();
    return Stream.concat(
            Stream.of(active.ambient()), active.exchanges().stream().map(Exchange::ambient))
        .toList();
  }

  /** Each of these calls goes on from the one before it. */
  private static void assertEachBeginsAsTheOneBefore(List<InferenceContext> calls) {
    assertThat(calls).hasSizeGreaterThan(1);
    for (int i = 1; i < calls.size(); i++) {
      var before = calls.get(i - 1);
      var after = calls.get(i);
      assertThat(after.instructions()).isEqualTo(before.instructions());
      assertThat(after.tools()).isEqualTo(before.tools());
      assertThat(after.summaries()).isEqualTo(before.summaries());
      assertThat(after.history()).isEqualTo(before.history());
      assertThat(after.state()).as("state of call %s", i).isEqualTo(before.state());
      assertThat(after.memory()).as("memory of call %s", i).isEqualTo(before.memory());
      assertThat(after.activeTurn().input()).isEqualTo(before.activeTurn().input());
      assertThat(after.activeTurn().ambient()).isEqualTo(before.activeTurn().ambient());
      var rounds = before.activeTurn().exchanges();
      assertThat(after.activeTurn().exchanges().subList(0, rounds.size())).isEqualTo(rounds);
      var said = Rendering.ambient(before.activeTurn());
      assertThat(Rendering.ambient(after.activeTurn()).subList(0, said.size())).isEqualTo(said);
    }
  }

  private List<InferenceRequestManifest> records(TellHarness<String> harness) {
    return TurnEvents.split(Harnesses.running(harness).events(agent)).stream()
        .flatMap(turn -> turn.calls().stream())
        .map(TurnEvents.Call::manifest)
        .toList();
  }

  private static List<String> kinds(List<InferenceRequestManifest.Section> sections) {
    return sections.stream().map(InferenceRequestManifest.Section::kind).toList();
  }

  // ---- what changes between rounds

  @Test
  void holds_for_sources_that_change_change_back_and_go_blank_beside_facts() {
    var model = calling("confirm", "confirm", "wait", "confirm", "confirm");
    var harness =
        knowing(
            start(),
            model,
            KnowledgeRenderer.eachFact(Object::toString),
            settings ->
                settings
                    .feature(config ->
                        config
                            .ambient("plan", inTurn("one", "two", "one", "", "one", null))
                            .state("s", inTurn("s1", "s2")))
                    .memory("m", inTurn("m1", ""))
                    .state("late", inTurn("", "now"))
                    .ambient("clock", inTurn(null, "1", "1", "2", " ", "3")));
    harness.tell(agent, "it broke");
    await().atMost(LIMIT).until(() -> deferred(harness) == 1);
    Harnesses.running(harness);
    started
        .getFirst()
        .replies()
        .approve(type, agent, inbox.getFirst().idempotencyKey(), ApprovalResult.approvedBy("x"));
    turns.atLeast(1);

    assertThat(model.shown).hasSize(6);
    assertEachBeginsAsTheOneBefore(model.shown);
    var last = model.shown.getLast();
    assertThat(last.state()).extracting(Section::kind).containsExactly("knowledge", "s");
    assertThat(last.memory()).containsExactly(new Section("m", "m1"));
    assertThat(ambientOf(last).stream().map(at -> at.stream().map(Section::kind).toList()))
        .containsExactly(
            List.of("plan"),
            List.of("knowledge", "plan", "clock"),
            List.of("knowledge", "plan", "clock"),
            List.of("clock"),
            List.of("knowledge", "plan"),
            List.of("knowledge", "clock"));
    // Each record names what that call was really shown.
    var records = records(harness);
    assertThat(records).hasSize(6);
    for (int i = 0; i < records.size(); i++) {
      var shown = model.shown.get(i);
      assertThat(kinds(records.get(i).state()))
          .isEqualTo(shown.state().stream().map(Section::kind).toList());
      assertThat(kinds(records.get(i).memory()))
          .isEqualTo(shown.memory().stream().map(Section::kind).toList());
      assertThat(kinds(records.get(i).ambient()))
          .isEqualTo(ambientOf(shown).getLast().stream().map(Section::kind).toList());
    }
  }

  private long deferred(TellHarness<String> harness) {
    return Harnesses.running(harness).events(agent).stream()
        .filter(AgentEvent.ApprovalDeferred.class::isInstance)
        .count();
  }

  // ---- a call made again

  enum Lost {
    FAILED,
    THREW
  }

  @ParameterizedTest
  @EnumSource(Lost.class)
  void holds_for_a_call_made_again_at_the_first_round_and_at_a_later_one(Lost lost) {
    var calls = new AtomicInteger();
    var went = new CopyOnWriteArrayList<InferenceContext>();
    var model =
        new ScriptedModel(context -> {
          int number = calls.incrementAndGet();
          if (number == 1 || number == 3) {
            if (lost == Lost.THREW) {
              // Nothing of the call is saved, as when the process dies.
              throw new IllegalStateException("lost");
            }
            return Samples.failure(Kind.TRANSIENT);
          }
          went.add(context);
          return next(context, "confirm", "confirm");
        });
    var states = new AtomicInteger();
    var harness =
        knowing(
            start(),
            model,
            KnowledgeRenderer.eachFact(Object::toString),
            settings ->
                settings
                    .state("s", (_, _) -> "s" + states.incrementAndGet())
                    .ambient("plan", inTurn("1", "2", "3", "4", "5")));
    harness.tell(agent, "it broke");
    turns.atLeast(1);

    assertThat(model.shown).hasSize(5);
    assertThat(went).hasSize(3);
    assertEachBeginsAsTheOneBefore(went);
    assertThat(states).hasValue(lost == Lost.FAILED ? 1 : 2);
    assertThat(model.shown.get(2).state()).isEqualTo(went.getLast().state());
  }

  // ---- a deployment while a turn is under way

  private List<InferenceContext> acrossADeployment(
      Function<HarnessFactory, Function<ScriptedModel, TellHarness<String>>> before,
      Function<HarnessFactory, Function<ScriptedModel, TellHarness<String>>> after) {
    var model = calling("confirm", "wait", "confirm");
    var first = start();
    var old = before.apply(first).apply(model);
    old.tell(agent, "it broke");
    await().atMost(LIMIT).until(() -> deferred(old) == 1);
    started.remove(first);
    first.close();
    var second = start();
    after.apply(second).apply(model);
    second
        .replies()
        .approve(type, agent, inbox.getFirst().idempotencyKey(), ApprovalResult.approvedBy("x"));
    turns.atLeast(1);
    assertThat(model.shown).hasSize(4);
    return model.shown;
  }

  private Function<HarnessFactory, Function<ScriptedModel, TellHarness<String>>> deployed(
      KnowledgeRenderer<ReturnFact> renderer,
      Customizer<HarnessBuilder.Settings<String, ReturnFact>> more) {
    return factory -> model -> knowing(factory, model, renderer, more);
  }

  private static final KnowledgeRenderer<ReturnFact> PLAIN =
      KnowledgeRenderer.eachFact(Object::toString);

  @ParameterizedTest
  @ValueSource(strings = {"same", "adds", "removes", "renames", "reorders"})
  void holds_when_a_deployment_changes_the_sources(String what) {
    var shown =
        acrossADeployment(
            deployed(
                PLAIN,
                settings ->
                    settings
                        .state("a", saying("a"))
                        .state("b", saying("b"))
                        .memory("m", saying("m"))
                        .ambient("x", inTurn("x1", "x2", "x3"))
                        .ambient("y", saying("y"))),
            deployed(
                PLAIN,
                settings -> {
                  switch (what) {
                    case "same" ->
                        settings
                            .state("a", saying("a2"))
                            .state("b", saying("b2"))
                            .memory("m", saying("m2"))
                            .ambient("x", saying("x9"))
                            .ambient("y", saying("y"));
                    case "adds" ->
                        settings
                            .state("new", saying("n"))
                            .state("a", saying("a"))
                            .state("b", saying("b"))
                            .memory("m", saying("m"))
                            .ambient("new", saying("n"))
                            .ambient("x", saying("x9"))
                            .ambient("y", saying("y"));
                    case "renames" ->
                        settings
                            .state("a1", saying("a"))
                            .memory("m1", saying("m"))
                            .ambient("x1", saying("x9"));
                    case "reorders" ->
                        settings
                            .state("b", saying("b"))
                            .state("a", saying("a"))
                            .ambient("y", saying("y"))
                            .ambient("x", saying("x9"));
                    default -> {
                      // Takes them all away.
                    }
                  }
                }));

    assertEachBeginsAsTheOneBefore(shown);
    assertThat(shown.getLast().state())
        .extracting(Section::kind)
        .containsExactly("knowledge", "a", "b");
  }

  @Test
  void holds_when_a_deployment_changes_how_facts_are_shown() {
    var shown =
        acrossADeployment(
            deployed(PLAIN, settings -> settings.state("a", saying("a"))),
            deployed(
                KnowledgeRenderer.eachFact(fact -> "- " + fact),
                settings -> settings.state("a", saying("a"))));

    assertEachBeginsAsTheOneBefore(shown);
  }

  @Test
  void holds_when_a_deployment_begins_to_show_facts() {
    var shown =
        acrossADeployment(
            deployed(null, settings -> settings.state("a", saying("a"))),
            deployed(PLAIN, settings -> settings.state("a", saying("a"))));

    assertEachBeginsAsTheOneBefore(shown);
  }

  @Test
  void holds_when_a_deployment_stops_showing_facts() {
    var shown =
        acrossADeployment(
            deployed(PLAIN, settings -> settings.state("a", saying("a"))),
            deployed(null, settings -> settings.state("a", saying("a"))));

    assertEachBeginsAsTheOneBefore(shown);
  }

  // ---- names

  @Test
  void a_memory_named_knowledge_is_shown_in_every_call_of_the_turn() {
    var model = calling("confirm", "confirm");
    knowing(
            start(),
            model,
            null,
            settings -> settings.memory("knowledge", saying("what was recalled")))
        .tell(agent, "it broke");
    turns.atLeast(1);

    assertThat(model.shown).hasSize(3);
    assertThat(model.shown)
        .allSatisfy(shown ->
            assertThat(shown.memory())
                .containsExactly(new Section("knowledge", "what was recalled")));
  }

  record Question(String text) {}

  record Reply(String text) {}

  @Test
  void a_name_is_checked_for_agents_that_are_asked_and_for_subagents_too() {
    var factory = start();
    factory.feature(config -> config.state("plan", saying("f")));
    var asked =
        factory
            .harness(type.value())
            .input(Question.class)
            .instructions("You help.")
            .inference(calling(), OPTIONS)
            .state("plan", saying("own"))
            .answer(Reply.class)
            .deliver(Harnesses.Ref.class, new Harnesses.Outcomes<Reply>());
    var subagent =
        factory
            .harness(type.value())
            .input(Question.class)
            .instructions("You help.")
            .inference(calling(), OPTIONS)
            .ambient("knowledge", saying("own"))
            .answer(Reply.class)
            .subagent("help", "Helps.");

    assertThatThrownBy(asked::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("plan");
    assertThatThrownBy(subagent::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("knowledge");
  }

  // ---- how sources run, and what is saved

  @Test
  void sources_run_outside_any_transaction_and_one_that_throws_costs_no_model_call() {
    var inTransaction = new CopyOnWriteArrayList<Boolean>();
    var rows = new CopyOnWriteArrayList<Integer>();
    var asked = new AtomicInteger();
    BiFunction<AgentId, Turn, String> watching =
        (_, _) -> {
          inTransaction.add(TransactionSynchronizationManager.isActualTransactionActive());
          return "seen";
        };
    var model = calling("confirm");
    knowing(
            start(),
            model,
            PLAIN,
            settings ->
                settings
                    .state("a", watching)
                    .memory("a", watching)
                    .ambient("a", watching)
                    .ambient(
                        "b",
                        (_, _) -> {
                          int now = asked.incrementAndGet();
                          rows.add(contentRows());
                          if (now == 1 || now == 3) {
                            throw new IllegalStateException("no");
                          }
                          return "b";
                        }))
        .tell(agent, "it broke");
    turns.atLeast(1);

    assertThat(inTransaction).isNotEmpty().containsOnly(false);
    assertThat(asked).hasValue(4);
    assertThat(model.shown).hasSize(2);
    assertEachBeginsAsTheOneBefore(model.shown);
    // Nothing was saved by the attempt whose source threw.
    assertThat(rows.get(1)).isEqualTo(rows.get(0));
    assertThat(rows.get(3)).isEqualTo(rows.get(2));
  }

  private int contentRows() {
    return JdbcClient.create(Harnesses.anotherDataSource())
        .sql("SELECT count(*) FROM nessy_content WHERE agent_id = ?")
        .param(agent.value())
        .query(Integer.class)
        .single();
  }

  @Test
  void nothing_shown_is_readable_in_any_table_when_encrypted() throws Exception {
    var generator = KeyGenerator.getInstance("AES");
    generator.init(256);
    var keys = new JceDataKeyProvider("test", Map.of("test", generator.generateKey()));
    knowing(
            start(),
            calling("confirm"),
            null,
            settings ->
                settings
                    .encryption(EnvelopeCodec.builder(keys).buildBoundFactory(Saved::toBytes))
                    .state("a", saying("QXSECRET1"))
                    .memory("a", saying("QXSECRET2"))
                    .ambient("a", saying("QXSECRET3")))
        .tell(agent, "it broke");
    turns.atLeast(1);

    var jdbc = JdbcClient.create(Harnesses.anotherDataSource());
    var tables =
        jdbc.sql("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'")
            .query(String.class)
            .list();
    assertThat(tables).contains("nessy_content");
    for (String table : tables) {
      var found =
          jdbc.sql(
                  "SELECT count(*) FROM "
                      + table
                      + " t WHERE t::text LIKE '%QXSECRET%' OR t::text LIKE '%5158534543524554%'")
              .query(Integer.class)
              .single();
      assertThat(found).as(table).isZero();
    }
  }
}
