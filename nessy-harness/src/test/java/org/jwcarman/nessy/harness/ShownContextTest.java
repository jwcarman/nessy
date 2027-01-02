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

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.harness.ReturnFact.CustomerVerified;
import org.jwcarman.nessy.harness.ReturnFact.OrderConfirmed;
import org.jwcarman.nessy.inference.Failure;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.Schema;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;
import org.springframework.jdbc.core.JdbcTemplate;

/** What the model is shown and offered, on events and facts made by hand. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class ShownContextTest {

  private static final ReturnFact ORDER = new OrderConfirmed("A-1");
  private static final ReturnFact VERIFIED = new CustomerVerified();

  private static final ToolDescriptor LOOK = descriptor("look");
  private static final ToolDescriptor PAY = descriptor("pay");
  private static final List<ToolDescriptor> OWN = List.of(LOOK, PAY);

  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final JdbcTemplate jdbc = new JdbcTemplate(Harnesses.dataSource());
  private final Facts<ReturnFact> facts =
      new Facts<>(jdbc, Codecs.plain(type), RecordFamily.facts(ReturnFact.class));
  private final List<AgentEvent> events = new ArrayList<>();
  private final List<ShownPast.Shown> history = new ArrayList<>();
  private Turn active;

  private static ToolDescriptor descriptor(String name) {
    return new ToolDescriptor(name, "Does " + name, new Schema("{\"type\":\"object\"}"));
  }

  private static BuilderSteps.Chosen<String, ReturnFact> settings() {
    return new BuilderSteps.Chosen<>();
  }

  private static BuilderSteps.Chosen<String, ReturnFact> shownByName() {
    return settings().knowledgeRenderer(KnowledgeRenderer.eachFact(Object::toString));
  }

  /** Both tools, offered when this says so. */
  private static BuilderSteps.Chosen<String, ReturnFact> offering(
      BiPredicate<ToolDescriptor, AgentContext<ReturnFact>> when) {
    return settings()
        .tool(Harnesses.echo("look"), Approver.allow(), tools -> tools.offerWhen(when))
        .tool(Harnesses.echo("pay"), Approver.allow(), tools -> tools.offerWhen(when));
  }

  private static Section knowledge(String... lines) {
    return new Section("knowledge", String.join("\n", lines));
  }

  private ShownContext showing(BuilderSteps.Chosen<String, ReturnFact> settings) {
    var knowledge =
        AgentKnowledge.of(
            settings,
            RecordFamily.facts(ReturnFact.class),
            Bindings.of(settings.offers()),
            jdbc,
            Codecs.plain(type));
    return new ShownContext("Take returns.", OWN, knowledge);
  }

  private ShownContext showingWithoutKnowledge(BuilderSteps.Chosen<String, Void> settings) {
    return new ShownContext(
        "Take returns.",
        OWN,
        AgentKnowledge.of(
            settings, null, Bindings.of(settings.offers()), jdbc, Codecs.plain(type)));
  }

  private Seq next() {
    return Seq.of(events.size() + 1L);
  }

  private TurnId turnBegins() {
    var seq = next();
    var turn = TurnId.of(seq.value());
    events.add(
        new AgentEvent.TurnStarted(
            seq, turn, PayloadRef.of("in"), "String", Instant.EPOCH, Instant.EPOCH));
    active = Turn.of("go");
    return turn;
  }

  /** The model asks for these tools in one round, and gets a result for each. */
  private void round(TurnId turn, String... tools) {
    events.add(
        new AgentEvent.ActionsRequested(
            next(), turn, PayloadRef.of("ask"), List.of(), Stories.USAGE, Optional.empty()));
    List<Block.ToolCallContent> request = new ArrayList<>();
    List<ToolResult> results = new ArrayList<>();
    for (String tool : tools) {
      var call = new Block.ToolCall(next().value() + "-" + request.size(), tool, "{}");
      request.add(call);
      results.add(ToolResult.of(call, "done"));
    }
    active = active.with(new Exchange(request, results, List.of()));
  }

  /** A call of the round succeeds, with whatever it changed. */
  private void succeeds(TurnId turn, Consumer<Changes<ReturnFact>> found) {
    var seq = next();
    events.add(
        new AgentEvent.ToolSucceeded(
            seq,
            turn,
            CallId.of("c" + seq.value()),
            PayloadRef.of("out"),
            "done",
            IdempotencyKey.of(new UUID(0, seq.value()))));
    save(seq, turn, found);
  }

  private void save(Seq at, TurnId turn, Consumer<Changes<ReturnFact>> found) {
    var changes = new Changes<ReturnFact>(RecordFamily.facts(ReturnFact.class));
    found.accept(changes);
    Harnesses.transactions()
        .executeWithoutResult(
            status -> facts.save(agent, at, turn, Optional.of(CallId.of("c")), changes));
  }

  private void attempted(TurnId turn) {
    events.add(
        new AgentEvent.InferenceAttempted(
            next(), turn, new Failure.Transient("down"), Stories.USAGE, Optional.empty()));
  }

  private void answers(TurnId turn) {
    events.add(
        new AgentEvent.InferenceAnswered(
            next(), turn, PayloadRef.of("answer"), false, Stories.USAGE, Optional.empty()));
    var said = active.ended(new Turn.Result.Answered(List.of(new Block.Text("ok"))));
    history.add(new ShownPast.Shown(turn, said, false));
    active = null;
  }

  private void refused(TurnId turn) {
    events.add(
        new AgentEvent.InferenceRefused(next(), turn, "no", Stories.USAGE, Optional.empty()));
    // A refused turn is never part of a past.
    active = null;
  }

  private InferenceContext shown(ShownContext context, TurnId turn) {
    return context.of(agent, turn, List.copyOf(events), new ShownPast(List.of(), history), active);
  }

  private static List<List<Section>> ambients(InferenceContext context) {
    return context.activeTurn().exchanges().stream().map(Exchange::ambient).toList();
  }

  private static List<String> offered(InferenceContext context) {
    return context.tools().stream().map(ToolDescriptor::name).toList();
  }

  @Nested
  class State {

    @Test
    void holds_the_facts_as_the_turn_began_and_the_round_that_changed_them_carries_the_new_text() {
      var first = turnBegins();
      save(Seq.of(1), first, found -> found.establish(ORDER));
      answers(first);
      var turn = turnBegins();
      round(turn, "look");
      succeeds(turn, found -> found.establish(VERIFIED));

      var context = shown(showing(shownByName()), turn);

      assertThat(context.state()).containsExactly(knowledge(ORDER.toString()));
      assertThat(ambients(context))
          .containsExactly(List.of(knowledge(ORDER.toString(), VERIFIED.toString())));
    }

    @Test
    void tells_of_a_fact_known_as_the_turn_began_though_the_turn_that_saw_it_was_refused() {
      var first = turnBegins();
      round(first, "look");
      succeeds(first, found -> found.establish(ORDER));
      refused(first);
      var second = turnBegins();
      round(second, "look");
      succeeds(second, found -> found.refute(ORDER));

      var context = shown(showing(shownByName()), second);

      assertThat(context.state()).containsExactly(knowledge(ORDER.toString()));
      assertThat(ambients(context))
          .containsExactly(List.of(knowledge("No longer true:", ORDER.toString())));
    }

    @Test
    void tells_of_a_fact_that_was_learned_and_refuted_in_the_turn_under_way() {
      var turn = turnBegins();
      round(turn, "look");
      succeeds(turn, found -> found.establish(ORDER));
      round(turn, "look");
      succeeds(turn, found -> found.refute(ORDER));

      var context = shown(showing(shownByName()), turn);

      assertThat(ambients(context))
          .containsExactly(
              List.of(knowledge(ORDER.toString())),
              List.of(knowledge("No longer true:", ORDER.toString())));
    }

    @Test
    void does_not_tell_of_a_fact_that_only_a_refused_turn_saw_even_with_summaries() {
      var first = turnBegins();
      round(first, "look");
      succeeds(first, found -> found.establish(ORDER));
      refused(first);
      var second = turnBegins();
      save(Seq.of(events.size()), second, found -> found.refute(ORDER));
      var summarized = new ShownPast(List.of(new Section("summary", "They talked.")), history);

      var context =
          showing(shownByName()).of(agent, second, List.copyOf(events), summarized, active);

      assertThat(context.state()).isEmpty();
    }

    @Test
    void is_left_out_when_nothing_is_known() {
      var turn = turnBegins();

      var context = shown(showing(shownByName()), turn);

      assertThat(context.state()).isEmpty();
    }

    @Test
    void still_holds_a_refuted_fact_under_no_longer_true_in_the_next_turn() {
      var first = turnBegins();
      round(first, "look");
      succeeds(first, found -> found.establish(ORDER));
      answers(first);
      var second = turnBegins();
      round(second, "look");
      succeeds(second, found -> found.refute(ORDER));

      var during = shown(showing(shownByName()), second);

      assertThat(during.state()).containsExactly(knowledge(ORDER.toString()));
      assertThat(ambients(during))
          .containsExactly(List.of(knowledge("No longer true:", ORDER.toString())));
      answers(second);
      var third = turnBegins();
      assertThat(shown(showing(shownByName()), third).state())
          .containsExactly(knowledge("No longer true:", ORDER.toString()));
    }

    @Test
    void does_not_tell_of_a_fact_that_only_a_refused_turn_saw() {
      var first = turnBegins();
      round(first, "look");
      succeeds(first, found -> found.establish(ORDER));
      refused(first);
      var second = turnBegins();
      save(Seq.of(events.size()), second, found -> found.refute(ORDER));

      assertThat(shown(showing(shownByName()), second).state()).isEmpty();
    }
  }

  @Nested
  class Rounds {

    @Test
    void that_changed_nothing_carry_nothing() {
      var turn = turnBegins();
      round(turn, "look");
      succeeds(turn, found -> {});

      var context = shown(showing(shownByName()), turn);

      assertThat(ambients(context)).containsExactly(List.of());
    }

    @Test
    void that_changed_something_each_carry_their_own_text() {
      var turn = turnBegins();
      round(turn, "look");
      succeeds(turn, found -> found.establish(ORDER));
      round(turn, "look");
      succeeds(turn, found -> {});
      round(turn, "look", "pay");
      succeeds(turn, found -> {});
      succeeds(turn, found -> found.establish(VERIFIED));

      var context = shown(showing(shownByName()), turn);

      assertThat(ambients(context))
          .containsExactly(
              List.of(knowledge(ORDER.toString())),
              List.of(),
              List.of(knowledge(ORDER.toString(), VERIFIED.toString())));
    }

    @Test
    void whose_text_would_be_blank_carry_nothing() {
      var turn = turnBegins();
      round(turn, "look");
      succeeds(turn, found -> found.establish(ORDER));
      var blank = settings().knowledgeRenderer((known, refuted) -> " \n");

      var context = shown(showing(blank), turn);

      assertThat(context.state()).isEmpty();
      assertThat(ambients(context)).containsExactly(List.of());
    }
  }

  @Nested
  class One_turn {

    @Test
    void never_changes_what_an_earlier_request_had_already_sent() {
      var earlier = turnBegins();
      round(earlier, "look");
      succeeds(earlier, found -> found.establish(ORDER));
      answers(earlier);
      var turn = turnBegins();
      var context = showing(shownByName());

      var first = shown(context, turn);
      round(turn, "look");
      succeeds(turn, found -> found.establish(VERIFIED));
      var second = shown(context, turn);
      attempted(turn);
      var retried = shown(context, turn);
      round(turn, "look");
      succeeds(turn, found -> found.refute(ORDER));
      var third = shown(context, turn);

      assertThat(retried).isEqualTo(second);
      assertThat(second.activeTurn().exchanges()).hasSize(1);
      assertThat(third.activeTurn().exchanges()).hasSize(2);
      assertThat(third.activeTurn().exchanges().getFirst())
          .isEqualTo(second.activeTurn().exchanges().getFirst());
      assertThat(second.withActiveTurn(first.activeTurn())).isEqualTo(first);
      assertThat(third.withActiveTurn(first.activeTurn())).isEqualTo(first);
    }
  }

  @Nested
  class Without_a_renderer {

    @Test
    void nothing_is_shown() {
      var turn = turnBegins();
      save(Seq.of(1), turn, found -> found.establish(ORDER));
      round(turn, "look");
      succeeds(turn, found -> found.establish(VERIFIED));

      var context = shown(showing(settings()), turn);

      assertThat(context.state()).isEmpty();
      assertThat(ambients(context)).containsExactly(List.of());
      assertThat(offered(context)).containsExactly("look", "pay");
    }
  }

  @Nested
  class Tools_offered {

    private final BuilderSteps.Chosen<String, ReturnFact> none = offering((tool, context) -> false);

    private List<String> stoodIn(InferenceContext context) {
      return context.tools().stream()
          .filter(tool -> tool.description().equals("No longer available"))
          .map(ToolDescriptor::name)
          .toList();
    }

    @Test
    void are_those_said_yes_to_and_those_called_in_their_own_order() {
      var turn = turnBegins();
      var onlyPay = offering((tool, context) -> tool.name().equals("pay"));
      assertThat(offered(shown(showing(onlyPay), turn))).containsExactly("pay");

      round(turn, "look");

      assertThat(offered(shown(showing(onlyPay), turn))).containsExactly("look", "pay");
      assertThat(offered(shown(showing(none), turn))).containsExactly("look");
    }

    @Test
    void are_chosen_by_what_is_known_now() {
      var turn = turnBegins();
      var whenConfirmed =
          offering((tool, context) -> context.knowledge().has(OrderConfirmed.class));
      assertThat(offered(shown(showing(whenConfirmed), turn))).isEmpty();

      save(Seq.of(1), turn, found -> found.establish(ORDER));

      assertThat(offered(shown(showing(whenConfirmed), turn))).containsExactly("look", "pay");
    }

    @Test
    void stand_in_for_a_tool_that_is_gone_in_the_order_it_was_first_called() {
      var first = turnBegins();
      round(first, "zeta", "look");
      answers(first);
      var second = turnBegins();
      round(second, "alpha", "zeta");

      var context = shown(showing(none), second);

      assertThat(offered(context)).containsExactly("look", "zeta", "alpha");
      assertThat(context.tools())
          .last()
          .isEqualTo(
              new ToolDescriptor(
                  "alpha", "No longer available", new Schema("{\"type\":\"object\"}")));
    }

    @Test
    void stand_in_for_no_name_that_a_vendor_would_turn_away() {
      var turn = turnBegins();
      var longest = "a".repeat(64);
      round(turn, "pay.now!", "with space", "a".repeat(65), "pay_now-2", longest, "naïve");

      var context = shown(showing(none), turn);

      assertThat(stoodIn(context)).containsExactlyElementsOf(Arrays.asList("pay_now-2", longest));
    }

    @Test
    void are_hidden_only_by_the_settings_they_were_given_with() {
      var turn = turnBegins();
      var payHidden =
          settings()
              .tool(Harnesses.echo("look"), Approver.allow())
              .tool(
                  Harnesses.echo("pay"),
                  Approver.allow(),
                  tools -> tools.offerWhen((tool, context) -> false));

      assertThat(offered(shown(showing(payHidden), turn))).containsExactly("look");
    }

    @Test
    void may_be_chosen_without_any_knowledge() {
      var turn = turnBegins();
      var known = new ArrayList<Object>();
      var payHidden =
          new BuilderSteps.Chosen<String, Void>()
              .tool(
                  Harnesses.echo("pay"),
                  Approver.allow(),
                  tools ->
                      tools.offerWhen((tool, context) -> {
                        known.add(context.knowledge().all());
                        return false;
                      }));

      assertThat(offered(shown(showingWithoutKnowledge(payHidden), turn))).containsExactly("look");
      assertThat(known).containsExactly(List.of());
    }

    @Test
    void are_all_offered_without_knowledge_and_stand_ins_still_are() {
      var turn = turnBegins();
      round(turn, "gone");

      var request = shown(showingWithoutKnowledge(new BuilderSteps.Chosen<>()), turn);

      assertThat(offered(request)).containsExactly("look", "pay", "gone");
      assertThat(request.state()).isEmpty();
      assertThat(ambients(request)).containsExactly(List.of());
    }
  }
}
