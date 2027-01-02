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

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.call;
import static org.jwcarman.nessy.harness.Harnesses.callingThenAnswering;
import static org.jwcarman.nessy.harness.Harnesses.echo;
import static org.slf4j.Logger.ROOT_LOGGER_NAME;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import javax.crypto.KeyGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.BoundCodecFactory;
import org.jwcarman.codec.crypto.EnvelopeCodec;
import org.jwcarman.codec.crypto.JceDataKeyProvider;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.harness.ReturnFact.OrderConfirmed;
import org.jwcarman.nessy.harness.ReturnFact.ReasonGiven;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceResult.Failure.Kind;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.tool.annotation.ToolMethod;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

/** What an application and its features add to each part of what the model is shown. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class StrataTest {

  private final HarnessFactory factory = Harnesses.factory();
  private final Harnesses.Turns turns = new Harnesses.Turns();
  private final AgentId agent = AgentId.random();
  private final AgentType type = Harnesses.freshType();

  @AfterEach
  void close() {
    factory.close();
  }

  public static final class Confirming {
    @ToolMethod("Confirms the order")
    public String confirm(ToolContext<ReturnFact> context) {
      context.establish(new OrderConfirmed("A-1"));
      return "confirmed";
    }
  }

  private HarnessBuilder.Settings<String, Void> settings(ScriptedModel model) {
    return factory
        .harness(type.value())
        .input(String.class)
        .instructions("You help.")
        .inference(model, OPTIONS)
        .listener(turns.of(factory, type));
  }

  private void takeATurn(TellHarness<String> harness, String input) {
    var before = turns.heard.size();
    harness.tell(agent, input);
    turns.atLeast(before + 1);
  }

  /** Gives {@code name 1}, then {@code name 2}, and so on. */
  private static BiFunction<AgentId, Turn, String> counting(String name, AtomicInteger asked) {
    return (_, _) -> name + " " + asked.incrementAndGet();
  }

  private static BiFunction<AgentId, Turn, String> saying(String text) {
    return (_, _) -> text;
  }

  private static Section section(String kind, String text) {
    return new Section(kind, text);
  }

  /** Calls a tool in each of the first rounds, then answers. */
  private static ScriptedModel callingTimes(int rounds) {
    return new ScriptedModel(context -> {
      int done = context.activeTurn().exchanges().size();
      return done < rounds ? Samples.calls(call("c" + done, "note")) : Samples.answer("done");
    });
  }

  /** The turn's ambient as it was at each point: before the first call, and after each round. */
  private static List<List<Section>> ambientOf(InferenceContext context) {
    var active = context.activeTurn();
    return Stream.concat(
            Stream.of(active.ambient()), active.exchanges().stream().map(Exchange::ambient))
        .toList();
  }

  private static BoundCodecFactory<Saved, byte[]> envelope() {
    try {
      var generator = KeyGenerator.getInstance("AES");
      generator.init(256);
      var keys = new JceDataKeyProvider("test", Map.of("test", generator.generateKey()));
      return EnvelopeCodec.builder(keys).buildBoundFactory(Saved::toBytes);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @Nested
  class What_is_shown {

    @Test
    void each_stratum_shows_what_was_given_under_its_name() {
      var model = callingTimes(0);
      var harness =
          settings(model)
              .state("account", saying("open"))
              .memory("account", saying("was closed once"))
              .ambient("clock", saying("noon"))
              .build();

      takeATurn(harness, "hello");

      var shown = model.shown.getFirst();
      assertThat(shown.state()).containsExactly(section("account", "open"));
      assertThat(shown.memory()).containsExactly(section("account", "was closed once"));
      assertThat(shown.activeTurn().ambient()).containsExactly(section("clock", "noon"));
    }

    @Test
    void sections_come_in_the_order_given_those_of_features_before_the_harness_s_own() {
      factory.feature(config -> config.state("factory", saying("f")));
      var model = callingTimes(0);
      var harness =
          settings(model)
              .state("own-first", saying("1"))
              .feature(
                  config -> config.state("feature", saying("g")).ambient("feature", saying("h")))
              .state("own-second", saying("2"))
              .ambient("own", saying("i"))
              .build();

      takeATurn(harness, "hello");

      var shown = model.shown.getFirst();
      assertThat(shown.state())
          .extracting(Section::kind)
          .containsExactly("factory", "feature", "own-first", "own-second");
      assertThat(shown.activeTurn().ambient())
          .extracting(Section::kind)
          .containsExactly("feature", "own");
    }

    @Test
    void facts_come_first_and_stay_as_they_are_beside_what_sources_give() {
      var model = new ScriptedModel(callingThenAnswering(call("a", "confirm")));
      var harness =
          factory
              .harness(type.value())
              .input(String.class)
              .facts(
                  ReturnFact.class,
                  facts ->
                      facts
                          .fromInput((input, context) -> context.establish(new ReasonGiven(input)))
                          .shownAs(KnowledgeRenderer.eachFact(Object::toString)))
              .instructions("You help.")
              .inference(model, OPTIONS)
              .listener(turns.of(factory, type))
              .toolMethods(new Confirming(), Approver.allow())
              .state("account", saying("open"))
              .ambient("clock", saying("noon"))
              .build();

      takeATurn(harness, "it broke");

      assertThat(model.shown).hasSize(2);
      var first = model.shown.getFirst();
      var second = model.shown.getLast();
      assertThat(first.state()).extracting(Section::kind).containsExactly("knowledge", "account");
      assertThat(second.state()).isEqualTo(first.state());
      assertThat(ambientOf(second))
          .satisfiesExactly(
              before -> assertThat(before).containsExactly(section("clock", "noon")),
              after ->
                  assertThat(after)
                      .extracting(Section::kind)
                      .containsExactly("knowledge", "clock"));
    }

    @Test
    void a_memory_source_is_given_the_input() {
      var model = callingTimes(0);
      var harness =
          settings(model)
              .memory(
                  "about",
                  (agentId, turn) ->
                      agentId.value() + ": " + ((Block.Text) turn.input().getFirst()).text())
              .build();

      takeATurn(harness, "the ledger");

      assertThat(model.shown.getFirst().memory())
          .containsExactly(section("about", agent.value() + ": the ledger"));
    }

    @Test
    void nothing_is_shown_for_null_or_blank() {
      var model = callingTimes(1);
      var harness =
          settings(model)
              .tool(echo("note"), Approver.allow())
              .state("none", saying(null))
              .state("blank", saying("  \n "))
              .memory("none", saying(null))
              .ambient("none", saying(null))
              .ambient("blank", saying(""))
              .build();

      takeATurn(harness, "hello");

      assertThat(model.shown).hasSize(2);
      var second = model.shown.getLast();
      assertThat(second.state()).isEmpty();
      assertThat(second.memory()).isEmpty();
      assertThat(ambientOf(second)).containsExactly(List.of(), List.of());
    }
  }

  @Nested
  class Within_a_turn {

    @Test
    void state_and_memory_stay_the_same_for_a_turn_though_their_source_changes() {
      var states = new AtomicInteger();
      var memories = new AtomicInteger();
      var model = callingTimes(2);
      var harness =
          settings(model)
              .tool(echo("note"), Approver.allow())
              .state("account", counting("state", states))
              .memory("recall", counting("memory", memories))
              .build();

      takeATurn(harness, "hello");

      assertThat(model.shown).hasSize(3);
      assertThat(model.shown)
          .allSatisfy(shown -> {
            assertThat(shown.state()).containsExactly(section("account", "state 1"));
            assertThat(shown.memory()).containsExactly(section("recall", "memory 1"));
          });
      assertThat(states).hasValue(1);
      assertThat(memories).hasValue(1);

      takeATurn(harness, "again");

      assertThat(model.shown.getLast().state()).containsExactly(section("account", "state 2"));
      assertThat(model.shown.getLast().memory()).containsExactly(section("recall", "memory 2"));
    }

    @Test
    void a_call_made_again_shows_the_state_of_the_first() {
      var states = new AtomicInteger();
      var calls = new AtomicInteger();
      var model =
          new ScriptedModel(_ ->
              calls.incrementAndGet() == 1
                  ? Samples.failure(Kind.TRANSIENT)
                  : Samples.answer("done"));
      var harness = settings(model).state("account", counting("state", states)).build();

      takeATurn(harness, "hello");

      assertThat(model.shown).hasSize(2);
      assertThat(model.shown.getLast().state()).containsExactly(section("account", "state 1"));
      assertThat(states).hasValue(1);
    }

    @Test
    void ambient_is_asked_before_every_call_and_what_was_said_earlier_stays() {
      var asked = new AtomicInteger();
      var model = callingTimes(2);
      var harness =
          settings(model)
              .tool(echo("note"), Approver.allow())
              .ambient("plan", counting("plan", asked))
              .build();

      takeATurn(harness, "hello");

      var one = List.of(section("plan", "plan 1"));
      var two = List.of(section("plan", "plan 2"));
      var three = List.of(section("plan", "plan 3"));
      assertThat(model.shown).hasSize(3);
      assertThat(ambientOf(model.shown.get(0))).containsExactly(one);
      assertThat(ambientOf(model.shown.get(1))).containsExactly(one, two);
      assertThat(ambientOf(model.shown.get(2))).containsExactly(one, two, three);
    }

    @Test
    void an_earlier_point_shows_what_the_call_that_went_on_from_it_was_shown() {
      var asked = new AtomicInteger();
      var calls = new AtomicInteger();
      var model =
          new ScriptedModel(context -> {
            if (calls.incrementAndGet() == 1) {
              return Samples.failure(Kind.TRANSIENT);
            }
            return callingThenAnswering(call("a", "note")).apply(context);
          });
      var harness =
          settings(model)
              .tool(echo("note"), Approver.allow())
              .ambient("plan", counting("plan", asked))
              .build();

      takeATurn(harness, "hello");

      assertThat(model.shown).hasSize(3);
      assertThat(ambientOf(model.shown.getLast()))
          .containsExactly(List.of(section("plan", "plan 2")), List.of(section("plan", "plan 3")));
    }
  }

  @Nested
  class A_source_that_throws {

    @Test
    void fails_the_attempt_and_is_asked_again() {
      var asked = new AtomicInteger();
      var model = callingTimes(0);
      var harness =
          settings(model)
              .state(
                  "account",
                  (_, _) -> {
                    if (asked.incrementAndGet() == 1) {
                      throw new IllegalStateException("SECRET-balance");
                    }
                    return "open";
                  })
              .build();
      var root = (Logger) LoggerFactory.getLogger(ROOT_LOGGER_NAME);
      var logged = new ListAppender<ILoggingEvent>();
      var level = root.getLevel();
      logged.start();
      root.addAppender(logged);
      root.setLevel(Level.DEBUG);
      try {
        takeATurn(harness, "hello");
        await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);
      } finally {
        root.setLevel(level);
        root.detachAppender(logged);
      }

      assertThat(asked).hasValue(2);
      assertThat(model.shown).hasSize(1);
      assertThat(model.shown.getFirst().state()).containsExactly(section("account", "open"));
      var said = List.copyOf(logged.list).stream().map(StrataTest::everythingIn).toList();
      assertThat(said)
          .anyMatch(line ->
              line.contains("state source account")
                  && line.contains("java.lang.IllegalStateException"));
      assertThat(said).noneMatch(line -> line.contains("SECRET"));
    }
  }

  private static String everythingIn(ILoggingEvent event) {
    var said = new StringBuilder(event.getFormattedMessage());
    for (var cause = event.getThrowableProxy(); cause != null; cause = cause.getCause()) {
      said.append(' ').append(cause.getMessage());
    }
    return said.toString();
  }

  @Nested
  class A_name {

    @Test
    void twice_in_a_stratum_is_refused_whoever_gave_it() {
      var builder =
          settings(callingTimes(0))
              .state("account", saying("a"))
              .feature(config -> config.state("account", saying("b")));

      assertThatThrownBy(builder::build)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("state")
          .hasMessageContaining("account");
    }

    @Test
    void twice_from_features_alone_is_refused() {
      var builder =
          settings(callingTimes(0))
              .feature(config -> config.ambient("plan", saying("a")))
              .feature(config -> config.ambient("plan", saying("b")));

      assertThatThrownBy(builder::build)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("ambient")
          .hasMessageContaining("plan");
    }

    @Test
    void twice_in_memory_is_refused() {
      var builder = settings(callingTimes(0)).memory("m", saying("a")).memory("m", saying("b"));

      assertThatThrownBy(builder::build).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void that_the_harness_uses_is_refused() {
      var state = settings(callingTimes(0)).state("knowledge", saying("a"));
      var ambient =
          settings(callingTimes(0)).feature(config -> config.ambient("knowledge", saying("a")));

      assertThatThrownBy(state::build)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("knowledge");
      assertThatThrownBy(ambient::build)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("knowledge");
    }

    @Test
    void that_a_section_cannot_have_is_refused_when_given() {
      var builder = settings(callingTimes(0));
      var source = saying("a");

      assertThatThrownBy(() -> builder.state("My Account", source))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Nested
  class The_instructions {

    @Test
    void a_feature_adds_to_the_instructions_after_the_harness_s_own() {
      factory.feature(config -> config.instructions("Be brief."));
      var model = callingTimes(0);
      var harness =
          settings(model)
              .feature(config -> config.instructions("Keep notes."))
              .feature(config -> config.instructions("Make plans."))
              .build();

      takeATurn(harness, "hello");

      assertThat(model.shown.getFirst().instructions())
          .isEqualTo("You help.\n\nBe brief.\n\nKeep notes.\n\nMake plans.");
    }

    @Test
    void that_are_blank_are_refused() {
      var builder = settings(callingTimes(0)).feature(config -> config.instructions(" "));

      assertThatThrownBy(builder::build).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void what_was_shown_is_saved_encrypted() {
    var model = callingTimes(1);
    var harness =
        settings(model)
            .tool(echo("note"), Approver.allow())
            .encryption(envelope())
            .feature(config -> config.instructions("SECRET-instructions"))
            .state("account", saying("SECRET-state"))
            .memory("recall", saying("SECRET-memory"))
            .ambient("plan", saying("SECRET-plan"))
            .build();

    takeATurn(harness, "hello");

    // The second call read the first's state and memory back out of what was saved.
    assertThat(model.shown).hasSize(2);
    assertThat(model.shown.getLast().state()).containsExactly(section("account", "SECRET-state"));
    var saved =
        JdbcClient.create(Harnesses.anotherDataSource())
            .sql("SELECT body FROM nessy_content WHERE agent_id = ?")
            .param(agent.value())
            .query((row, _) -> new String(row.getBytes("body"), ISO_8859_1))
            .list();
    assertThat(saved).isNotEmpty();
    assertThat(saved).noneMatch(body -> body.contains("SECRET"));
  }
}
