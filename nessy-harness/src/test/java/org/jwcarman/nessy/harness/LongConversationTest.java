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
import static org.jwcarman.nessy.harness.Harnesses.call;
import static org.jwcarman.nessy.harness.Harnesses.running;
import static org.jwcarman.nessy.harness.Harnesses.tool;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.IntStream;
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
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.nessy.harness.ReturnFact.OrderConfirmed;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.InferenceResult.Failure.Kind;
import org.jwcarman.varve.Schema;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.Usage;
import org.jwcarman.varve.tool.annotation.ToolMethod;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** An agent that lives long enough for its past to be chosen from. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class LongConversationTest {

  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final Turns turns = new Turns();
  private final List<HarnessFactory> started = new ArrayList<>();
  private final Logger pastLog = (Logger) LoggerFactory.getLogger(Past.class);
  private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

  private int said;

  @AfterEach
  void close() {
    pastLog.detachAppender(logged);
    started.forEach(HarnessFactory::close);
  }

  private HarnessFactory start() {
    var factory = Harnesses.factory();
    started.add(factory);
    return factory;
  }

  private RunningTellHarness<String> harness(
      ScriptedModel model, Customizer<HarnessBuilder.Settings<String, Void>> more) {
    return harness(start(), model, more);
  }

  private RunningTellHarness<String> harness(
      HarnessFactory factory,
      ScriptedModel model,
      Customizer<HarnessBuilder.Settings<String, Void>> more) {
    var settings =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You take notes.")
            .inference(model, OPTIONS)
            .listener(turns.of(factory, type));
    more.customize(settings);
    return running(settings.build());
  }

  /** Tells the agent, and waits until the turn is over. */
  private Turn say(TellHarness<String> harness, String input) {
    return say(harness, agent, input);
  }

  private Turn say(TellHarness<String> harness, AgentId to, String input) {
    harness.tell(to, input);
    return turns.atLeast(++said).get(said - 1);
  }

  /** An input that says which it is, made up to a length. */
  private static String padded(String name, int length) {
    return (name + " " + "x".repeat(length)).substring(0, length);
  }

  private static String inputOf(Turn turn) {
    return ((Block.Text) turn.input().getFirst()).text();
  }

  private static List<String> inputs(InferenceContext context) {
    return context.history().stream().map(LongConversationTest::inputOf).toList();
  }

  private static int length(Object block) {
    return block instanceof Block.Text(String text) ? text.length() : block.toString().length();
  }

  private static int length(List<Section> sections) {
    return sections.stream().mapToInt(section -> section.text().length()).sum();
  }

  private static int length(Turn turn) {
    int length = turn.input().stream().mapToInt(LongConversationTest::length).sum();
    for (Exchange exchange : turn.exchanges()) {
      length += exchange.request().stream().mapToInt(LongConversationTest::length).sum();
      length +=
          exchange.results().stream()
              .flatMap(result -> result.content().stream())
              .mapToInt(LongConversationTest::length)
              .sum();
      length += length(exchange.ambient());
    }
    if (turn.result().orElse(null) instanceof Turn.Result.Answered(var answer)) {
      length += answer.stream().mapToInt(LongConversationTest::length).sum();
    }
    return length;
  }

  /** Everything the model is shown, counted as one token to a character. */
  private static int size(InferenceContext context) {
    return context.instructions().length()
        + context.tools().stream()
            .mapToInt(it ->
                it.name().length() + it.description().length() + it.arguments().json().length())
            .sum()
        + length(context.summaries())
        + context.history().stream().mapToInt(LongConversationTest::length).sum()
        + length(context.state())
        + length(context.memory())
        + length(context.activeTurn());
  }

  private Usage reported(InferenceContext context, int written) {
    int size = size(context);
    var none = OptionalInt.empty();
    return new Usage("script", OptionalInt.of(size), OptionalInt.of(written), none, none, none);
  }

  private InferenceResult answered(InferenceContext context) {
    var answer = "noted, that is done";
    return new InferenceResult.Answer(
        List.of(new Block.Text(answer)), reported(context, answer.length()));
  }

  private InferenceResult calling(InferenceContext context, String... tools) {
    var round = context.activeTurn().exchanges().size();
    var calls =
        IntStream.range(0, tools.length)
            .<Block.ToolCallContent>mapToObj(
                i -> call(context.history().size() + "-" + round + "-" + i, tools[i]))
            .toList();
    return new InferenceResult.ToolCalls(calls, reported(context, 20));
  }

  private ScriptedModel answering() {
    return new ScriptedModel(this::answered);
  }

  @Nested
  class The_cap {

    @Test
    void cuts_a_long_life_to_half_and_between_cuts_each_call_begins_as_the_last_did() {
      int cap = 2000;
      var model = answering();
      var harness = harness(model, config -> config.history(HistoryContributor.capped(cap)));

      for (int turn = 1; turn <= 60; turn++) {
        say(harness, padded("turn " + turn, 60 + turn % 5 * 40));
      }

      var shown = List.copyOf(model.shown);
      int largest =
          shown.stream()
              .mapToInt(context -> length(context.activeTurn()) + "noted, that is done".length())
              .max()
              .orElseThrow();
      var afterCuts = new ArrayList<Integer>();
      for (int i = 1; i < shown.size(); i++) {
        var earlier = shown.get(i - 1);
        var later = shown.get(i);
        var begins = inputs(later);
        var asBefore = new ArrayList<>(inputs(earlier));
        asBefore.add(inputOf(earlier.activeTurn()));
        if (begins.equals(asBefore)) {
          assertThat(later.instructions()).isEqualTo(earlier.instructions());
          assertThat(later.tools()).isEqualTo(earlier.tools());
          assertThat(later.summaries()).isEqualTo(earlier.summaries());
          assertThat(later.history().subList(0, earlier.history().size()))
              .isEqualTo(earlier.history());
        } else {
          // Anything else is a cut: the oldest turns are gone, and the rest are as they were.
          assertThat(asBefore).endsWith(begins.toArray(String[]::new));
          afterCuts.add(size(later));
        }
      }
      assertThat(afterCuts).hasSizeGreaterThanOrEqualTo(3);
      assertThat(afterCuts)
          .allSatisfy(size ->
              assertThat(size)
                  .isLessThanOrEqualTo(cap / 2 + largest + ShownPast.NOTE.text().length()));
    }

    @Test
    void is_not_applied_partway_through_a_turn() {
      int cap = 800;
      var model =
          new ScriptedModel(context ->
              inputOf(context.activeTurn()).equals("work")
                      && context.activeTurn().exchanges().size() < 5
                  ? calling(context, "look")
                  : answered(context));
      var harness =
          harness(
              model,
              config ->
                  config
                      .history(HistoryContributor.capped(cap))
                      .tool(
                          tool("look", it -> ToolResult.of(it, "x".repeat(200))),
                          Approver.allow()));
      say(harness, padded("one", 100));
      say(harness, padded("two", 100));
      say(harness, padded("three", 100));

      say(harness, "work");
      say(harness, "after");

      var during = List.copyOf(model.shown).subList(3, 9);
      assertThat(size(during.getLast())).isGreaterThan(cap);
      assertThat(during)
          .allSatisfy(context -> {
            assertThat(context.history()).isEqualTo(during.getFirst().history());
            assertThat(context.summaries()).isEqualTo(during.getFirst().summaries());
          });
      assertThat(model.shown.getLast().history()).hasSizeLessThan(4);
    }

    @Test
    void counts_turns_where_the_model_reports_no_sizes() {
      var model = new ScriptedModel(context -> Samples.answer("done"));
      var harness = harness(model, config -> {});

      for (int turn = 1; turn <= 42; turn++) {
        say(harness, "turn " + turn);
      }

      assertThat(model.shown.get(40).history()).hasSize(40);
      assertThat(model.shown.get(41).history()).hasSize(20);
    }
  }

  @Nested
  class The_past_of_a_turn {

    private final Section talked = new Section("summary", "They talked.");

    @Test
    void stays_the_same_after_a_restart_in_the_middle_of_it() {
      var pay = call("a", "pay");
      var inbox = new CopyOnWriteArrayList<ApprovalRequest>();
      Approver askingAPerson =
          request -> {
            inbox.add(request);
            return Awaited.deferred();
          };
      var script =
          new ScriptedModel(context ->
              inputOf(context.activeTurn()).equals("pay it")
                  ? Harnesses.callingThenAnswering(pay).apply(context)
                  : Samples.answer("done"));
      var first = start();
      var before =
          harness(
              first,
              script,
              config ->
                  config
                      .history(past -> past.last(2), past -> List.of(talked))
                      .tool(Harnesses.echo("pay"), askingAPerson));
      say(before, "one");
      say(before, "two");
      say(before, "three");
      before.tell(agent, "pay it");
      await()
          .atMost(LIMIT)
          .until(() ->
              before.events(agent).stream()
                  .anyMatch(AgentEvent.ApprovalDeferred.class::isInstance));
      first.close();
      var askedAfterwards = new AtomicInteger();

      var second = start();
      harness(
          second,
          script,
          config ->
              config
                  .history(
                      past -> {
                        askedAfterwards.incrementAndGet();
                        return List.of();
                      },
                      past -> {
                        askedAfterwards.incrementAndGet();
                        return List.of();
                      })
                  .tool(Harnesses.echo("pay"), askingAPerson));
      second
          .replies()
          .approve(type, agent, inbox.getFirst().idempotencyKey(), ApprovalResult.approvedBy("d"));
      turns.atLeast(4);

      var calls = List.copyOf(script.shown).subList(3, 5);
      assertThat(calls.getFirst().summaries()).containsExactly(talked);
      assertThat(inputs(calls.getFirst())).containsExactly("two", "three");
      assertThat(calls.getLast().summaries()).isEqualTo(calls.getFirst().summaries());
      assertThat(calls.getLast().history()).isEqualTo(calls.getFirst().history());
      assertThat(askedAfterwards).hasValue(0);
    }

    @Test
    void stays_the_same_when_its_first_call_fails_and_is_made_again() {
      var failed = new AtomicBoolean();
      var model =
          new ScriptedModel(context ->
              inputOf(context.activeTurn()).equals("two") && !failed.getAndSet(true)
                  ? Samples.failure(Kind.TRANSIENT)
                  : Samples.answer("done"));
      var asked = new AtomicInteger();
      var harness =
          harness(
              model,
              config ->
                  config.history(past -> {
                    asked.incrementAndGet();
                    return past.turns();
                  }));
      say(harness, "one");

      say(harness, "two");

      assertThat(asked).hasValue(2);
      assertThat(model.shown).hasSize(3);
      assertThat(model.shown.get(2).history()).isEqualTo(model.shown.get(1).history());
    }

    @Test
    void is_chosen_by_both_contributors_against_one_view_of_the_database() {
      var other = JdbcClient.create(Harnesses.anotherDataSource());
      other.sql("CREATE TABLE IF NOT EXISTS long_conversation_probe (agent uuid)").update();
      var ours = JdbcClient.create(Harnesses.dataSource());
      Function<AgentId, Integer> count =
          id ->
              ours.sql("SELECT count(*) FROM long_conversation_probe WHERE agent = ?")
                  .param(id.value())
                  .query(Integer.class)
                  .single();
      var seen = new CopyOnWriteArrayList<Integer>();
      var model = new ScriptedModel(context -> Samples.answer("done"));
      var harness =
          harness(
              model,
              config ->
                  config.history(
                      past -> {
                        seen.add(count.apply(past.agentId()));
                        other
                            .sql("INSERT INTO long_conversation_probe VALUES (?)")
                            .param(past.agentId().value())
                            .update();
                        return past.turns();
                      },
                      past -> {
                        seen.add(count.apply(past.agentId()));
                        return List.of();
                      }));

      say(harness, "one");

      assertThat(seen).containsExactly(0, 0);
      assertThat(count.apply(agent)).isEqualTo(1);
    }
  }

  @Nested
  class The_contributors {

    @Test
    void are_asked_in_a_read_only_repeatable_read_transaction_that_is_over_when_the_model_is() {
      var ours = JdbcClient.create(Harnesses.dataSource());
      var seen = new CopyOnWriteArrayList<String>();
      var inTransaction = new CopyOnWriteArrayList<Boolean>();
      Runnable look =
          () ->
              seen.add(
                  ours.sql(
                          """
                          SELECT current_setting('transaction_isolation') || ', read only '
                              || current_setting('transaction_read_only')
                          """)
                      .query(String.class)
                      .single());
      var model =
          new ScriptedModel(context -> {
            inTransaction.add(TransactionSynchronizationManager.isActualTransactionActive());
            return Samples.answer("done");
          });
      var harness =
          harness(
              model,
              config ->
                  config.history(
                      past -> {
                        look.run();
                        return past.turns();
                      },
                      past -> {
                        look.run();
                        return List.of();
                      }));

      say(harness, "one");

      assertThat(seen)
          .containsExactly("repeatable read, read only on", "repeatable read, read only on");
      assertThat(inTransaction).containsExactly(false);
    }

    @Test
    void have_the_turns_they_choose_read_with_one_query() {
      var harness = harness(new ScriptedModel(context -> Samples.answer("done")), config -> {});
      for (int turn = 1; turn <= 5; turn++) {
        say(harness, "turn " + turn);
      }
      var all = TurnEvents.split(harness.events(agent));
      var jdbc = new Harnesses.CountingJdbcTemplate();
      var contents = new Contents(jdbc, Codecs.plain(type), Harnesses.transactions());
      var transcript = new Transcript(contents);
      var past =
          new Past(
              type,
              PastTurns::turns,
              Optional.empty(),
              transcript,
              new CallRecords(contents, transcript, Harnesses.transactions()),
              new DataSourceTransactionManager(Harnesses.dataSource()));

      var shown = past.of(agent, TurnId.of(1_000), all);

      assertThat(shown.history()).hasSize(5);
      assertThat(jdbc.statements).hasValue(1);
    }
  }

  @Nested
  class The_line_that_says_turns_are_missing {

    @Test
    void is_there_only_once_turns_are_left_out() {
      var model = answering();
      var harness = harness(model, config -> config.history(HistoryContributor.capped(600)));

      for (int turn = 1; turn <= 8; turn++) {
        say(harness, padded("turn " + turn, 100));
      }

      var shown = List.copyOf(model.shown);
      var whole =
          IntStream.range(0, shown.size())
              .filter(i -> shown.get(i).history().size() == i)
              .mapToObj(shown::get)
              .toList();
      var cut = shown.stream().filter(context -> !whole.contains(context)).toList();
      assertThat(whole).isNotEmpty().allSatisfy(it -> assertThat(it.summaries()).isEmpty());
      assertThat(cut)
          .isNotEmpty()
          .allSatisfy(it -> assertThat(it.summaries()).containsExactly(ShownPast.NOTE));
    }

    @Test
    void is_there_for_a_gap_in_the_middle() {
      var model = new ScriptedModel(context -> Samples.answer("done"));
      var harness =
          harness(
              model,
              config ->
                  config.history(past ->
                      past.turns().size() < 3
                          ? past.turns()
                          : List.of(past.turns().getFirst(), past.turns().getLast())));
      say(harness, "one");
      say(harness, "two");
      say(harness, "three");

      say(harness, "four");

      assertThat(inputs(model.shown.getLast())).containsExactly("one", "three");
      assertThat(model.shown.getLast().summaries()).containsExactly(ShownPast.NOTE);
    }

    @Test
    void is_not_there_when_only_a_refused_turn_is_missing() {
      var model =
          new ScriptedModel(context ->
              inputOf(context.activeTurn()).equals("two")
                  ? Samples.refusal()
                  : Samples.answer("done"));
      var harness = harness(model, config -> {});
      say(harness, "one");
      say(harness, "two");

      say(harness, "three");

      assertThat(inputs(model.shown.getLast())).containsExactly("one");
      assertThat(model.shown.getLast().summaries()).isEmpty();
    }

    @Test
    void is_not_added_where_there_is_a_summaries_contributor() {
      var model = new ScriptedModel(context -> Samples.answer("done"));
      var harness =
          harness(model, config -> config.history(past -> past.last(1), past -> List.of()));
      say(harness, "one");
      say(harness, "two");

      say(harness, "three");

      assertThat(inputs(model.shown.getLast())).containsExactly("two");
      assertThat(model.shown.getLast().summaries()).isEmpty();
    }
  }

  @Nested
  class A_contributor_that {

    private final ScriptedModel model = new ScriptedModel(context -> Samples.answer("done"));
    private final AtomicInteger asked = new AtomicInteger();

    private void listen() {
      logged.start();
      pastLog.addAppender(logged);
    }

    private List<String> errors() {
      return List.copyOf(logged.list).stream()
          .filter(event -> event.getLevel() == Level.ERROR)
          .map(ILoggingEvent::getFormattedMessage)
          .toList();
    }

    /** Behaves until there are two turns of past, and then as told. */
    private HistoryContributor wrongly(Function<List<PastTurn>, List<PastTurn>> wrong) {
      return past -> {
        if (past.turns().size() < 2) {
          return past.turns();
        }
        asked.incrementAndGet();
        return wrong.apply(past.turns());
      };
    }

    private void failsTheTurn(TellHarness<String> harness, String broken) {
      listen();
      say(harness, "SECRET-one");
      say(harness, "SECRET-two");

      var turn = say(harness, "SECRET-three");

      assertThat(turn.result()).contains(new Turn.Result.Failed());
      assertThat(asked).hasValue(3);
      assertThat(model.shown).hasSize(2);
      assertThat(errors())
          .hasSize(3)
          .allSatisfy(line ->
              assertThat(line)
                  .contains(type.value(), agent.value().toString(), "contributor", broken)
                  .doesNotContain("SECRET"));
    }

    private void failsTheTurn(Function<List<PastTurn>, List<PastTurn>> wrong, String broken) {
      failsTheTurn(harness(model, config -> config.history(wrongly(wrong))), broken);
    }

    @Test
    void throws_fails_the_attempt_and_then_the_turn() {
      var harness =
          harness(
              model,
              config ->
                  config.history(past -> {
                    asked.incrementAndGet();
                    throw new IllegalStateException("no");
                  }));

      var turn = say(harness, "one");

      assertThat(turn.result()).contains(new Turn.Result.Failed());
      assertThat(asked).hasValue(3);
      assertThat(model.shown).isEmpty();
    }

    @Test
    void returns_turns_out_of_order_is_refused() {
      failsTheTurn(turnsOf -> turnsOf.reversed(), "out of order");
    }

    @Test
    void returns_a_turn_twice_is_refused() {
      failsTheTurn(turnsOf -> List.of(turnsOf.getFirst(), turnsOf.getFirst()), "twice");
    }

    @Test
    void returns_nothing_at_all_is_refused() {
      failsTheTurn(turnsOf -> null, "null");
    }

    @Test
    void returns_a_null_turn_is_refused() {
      failsTheTurn(turnsOf -> Arrays.asList(turnsOf.getFirst(), null), "null");
    }

    @Test
    void returns_a_turn_of_another_agent_is_refused() {
      var theirs = new AtomicReference<PastTurn>();
      var other = AgentId.random();
      var harness =
          harness(
              model,
              config ->
                  config.history(past -> {
                    if (past.agentId().equals(other)) {
                      past.turns().stream().findFirst().ifPresent(theirs::set);
                      return past.turns();
                    }
                    if (past.turns().size() < 2) {
                      return past.turns();
                    }
                    asked.incrementAndGet();
                    return List.of(theirs.get());
                  }));
      say(harness, other, "SECRET-theirs");
      say(harness, other, "SECRET-theirs again");
      listen();
      say(harness, "one");
      say(harness, "two");

      var turn = say(harness, "three");

      assertThat(turn.result()).contains(new Turn.Result.Failed());
      assertThat(asked).hasValue(3);
      assertThat(errors())
          .hasSize(3)
          .allSatisfy(line ->
              assertThat(line)
                  .contains(agent.value().toString(), "not handed to it")
                  .doesNotContain("SECRET"));
    }

    @Test
    void returns_a_turn_it_kept_from_an_earlier_call_is_refused() {
      var kept = new AtomicReference<PastTurn>();

      failsTheTurn(
          harness(
              model,
              config ->
                  config.history(past -> {
                    if (past.turns().size() < 2) {
                      past.turns().stream().findFirst().ifPresent(kept::set);
                      return past.turns();
                    }
                    asked.incrementAndGet();
                    return List.of(kept.get());
                  })),
          "not handed to it");
    }

    @Test
    void gives_no_summaries_at_all_is_refused() {
      var harness =
          harness(
              model,
              config ->
                  config.history(
                      PastTurns::turns,
                      past -> {
                        if (past.turns().size() < 2) {
                          return List.of();
                        }
                        asked.incrementAndGet();
                        return null;
                      }));

      failsTheTurn(harness, "null");
    }

    @Test
    void gives_a_null_summary_is_refused() {
      var harness =
          harness(
              model,
              config ->
                  config.history(
                      PastTurns::turns,
                      past -> {
                        if (past.turns().size() < 2) {
                          return List.of();
                        }
                        asked.incrementAndGet();
                        return Arrays.asList((Section) null);
                      }));

      failsTheTurn(harness, "null");
    }
  }

  @Nested
  class Only_what_is_shown {

    @Test
    void is_read() {
      var model =
          new ScriptedModel(
              context -> Samples.answer("answer to " + inputOf(context.activeTurn())));
      var harness = harness(model, config -> config.history(past -> past.last(1)));
      for (int turn = 1; turn <= 50; turn++) {
        say(harness, "turn " + turn);
      }
      // Gone, so that a call which read any of it would fail.
      var older =
          TurnEvents.split(harness.events(agent)).subList(0, 49).stream()
              .flatMap(turn -> turn.events().stream())
              .flatMap(event ->
                  switch (event) {
                    case AgentEvent.TurnStarted started -> Stream.of(started.input());
                    case AgentEvent.InferenceAnswered answered -> Stream.of(answered.answer());
                    default -> Stream.<PayloadRef>empty();
                  })
              .map(ref -> HexFormat.of().parseHex(ref.value()))
              .toList();
      assertThat(older).hasSize(98);
      JdbcClient.create(Harnesses.dataSource())
          .sql("DELETE FROM nessy_content WHERE agent_id = :agent AND hash IN (:hashes)")
          .param("agent", agent.value())
          .param("hashes", older)
          .update();

      harness.tell(agent, "turn 51");
      await()
          .atMost(LIMIT)
          .until(() -> {
            var turns = TurnEvents.split(harness.events(agent));
            return turns.size() == 51 && turns.getLast().over();
          });

      // Only this turn is read, as what the others said is gone.
      var contents =
          new Contents(
              new JdbcTemplate(Harnesses.dataSource()),
              Codecs.plain(type),
              Harnesses.transactions());
      var last = TurnEvents.split(harness.events(agent)).subList(50, 51);
      var turn = new Transcript(contents).read(agent, last).values().iterator().next();
      assertThat(turn.result()).get().isInstanceOf(Turn.Result.Answered.class);
      assertThat(inputs(model.shown.getLast())).containsExactly("turn 50");
    }
  }

  @Nested
  class A_tool_called_only_in_turns_left_out {

    private final AtomicBoolean offered = new AtomicBoolean(true);
    private final ScriptedModel model =
        new ScriptedModel(context ->
            inputOf(context.activeTurn()).equals("look")
                    && context.activeTurn().exchanges().isEmpty()
                ? Samples.calls(call("a", "look"))
                : Samples.answer("done"));

    private RunningTellHarness<String> looking(HistoryContributor history) {
      return harness(
          model,
          config ->
              config
                  .history(history)
                  .tool(
                      Harnesses.echo("look"),
                      Approver.allow(),
                      tools -> tools.offerWhen((tool, context) -> offered.get())));
    }

    private List<String> offeredLast() {
      return model.shown.getLast().tools().stream().map(ToolDescriptor::name).toList();
    }

    @Test
    void is_offered_by_the_usual_rules() {
      var harness = looking(past -> past.last(1));
      say(harness, "look");
      offered.set(false);

      say(harness, "two");
      assertThat(offeredLast()).containsExactly("look");

      say(harness, "three");
      assertThat(offeredLast()).isEmpty();
    }

    @Test
    void is_so_when_a_turn_is_shown_without_the_call() {
      var brief =
          Turn.of("looked").ended(new Turn.Result.Answered(List.of(new Block.Text("done"))));
      var harness =
          looking(past -> past.turns().stream().map(turn -> turn.showing(brief)).toList());
      say(harness, "look");
      offered.set(false);

      say(harness, "two");

      assertThat(model.shown.getLast().history()).containsExactly(brief);
      assertThat(offeredLast()).isEmpty();
    }
  }

  @Nested
  class A_refuted_fact {

    private static final Section NO_LONGER =
        new Section("knowledge", "No longer true:\n" + new OrderConfirmed("A-1"));

    private final ScriptedModel model = new ScriptedModel(context -> Samples.answer("done"));

    private TellHarness<String> returning(
        Customizer<HarnessBuilder.Settings<String, ReturnFact>> history) {
      var factory = start();
      var settings =
          factory
              .harness(type.value())
              .input(String.class)
              .facts(
                  ReturnFact.class,
                  facts ->
                      facts
                          .shownAs(KnowledgeRenderer.eachFact(Object::toString))
                          .fromInput((input, context) -> {
                            if (input.equals("confirm")) {
                              context.establish(new OrderConfirmed("A-1"));
                            } else if (input.equals("cancel")) {
                              context.refute(new OrderConfirmed("A-1"));
                            }
                          }))
              .instructions("You take returns.")
              .inference(model, OPTIONS)
              .listener(turns.of(factory, type));
      history.customize(settings);
      return settings.build();
    }

    private List<Section> stateOfTheThirdTurn(
        Customizer<HarnessBuilder.Settings<String, ReturnFact>> history) {
      var harness = returning(history);
      say(harness, "confirm");
      say(harness, "cancel");
      say(harness, "and now");
      return model.shown.getLast().state();
    }

    @Test
    void is_told_of_while_the_turn_that_saw_it_is_shown() {
      assertThat(stateOfTheThirdTurn(config -> config.history(past -> past.turns())))
          .containsExactly(NO_LONGER);
    }

    @Test
    void is_told_of_while_any_turn_that_read_it_is_shown() {
      var harness = returning(config -> config.history(past -> past.last(1)));
      say(harness, "confirm");
      say(harness, "is it confirmed");
      assertThat(model.shown.getLast().state())
          .containsExactly(new Section("knowledge", new OrderConfirmed("A-1").toString()));

      say(harness, "cancel");

      assertThat(inputs(model.shown.getLast())).containsExactly("is it confirmed");
      assertThat(model.shown.getLast().state()).containsExactly(NO_LONGER);
    }

    @Test
    void is_not_told_of_once_that_turn_is_left_out() {
      assertThat(stateOfTheThirdTurn(config -> config.history(past -> past.last(1)))).isEmpty();
    }

    @Test
    void is_told_of_for_every_turn_where_there_are_summaries() {
      assertThat(
              stateOfTheThirdTurn(config ->
                  config.history(
                      past -> past.last(1),
                      past -> List.of(new Section("summary", "An order was confirmed.")))))
          .containsExactly(NO_LONGER);
    }
  }

  /** Notes an order, a new one each time. */
  public static final class Noting {
    private final AtomicInteger orders = new AtomicInteger();

    @ToolMethod("Notes an order")
    public String note(ToolContext<ReturnFact> context) {
      context.establish(new OrderConfirmed("A-" + orders.incrementAndGet()));
      return "noted";
    }
  }

  @Nested
  class A_record {

    @Test
    void is_enough_to_rebuild_what_the_model_was_shown() {
      var model =
          new ScriptedModel(context -> {
            if (!inputOf(context.activeTurn()).startsWith("work")) {
              return answered(context);
            }
            return switch (context.activeTurn().exchanges().size()) {
              case 0 -> calling(context, "note");
              case 1 -> calling(context, "look");
              default -> answered(context);
            };
          });
      var brief =
          Turn.of("in short").ended(new Turn.Result.Answered(List.of(new Block.Text("done"))));
      HistoryContributor capped = HistoryContributor.capped(1000);
      HistoryContributor shortening =
          past -> {
            var shown = new ArrayList<>(capped.history(past));
            if (shown.size() > 1) {
              shown.set(0, shown.getFirst().showing(brief));
            }
            return shown;
          };
      var factory = start();
      var harness =
          running(
              factory
                  .harness(type.value())
                  .input(String.class)
                  .facts(
                      ReturnFact.class,
                      facts -> facts.shownAs(KnowledgeRenderer.eachFact(Object::toString)))
                  .instructions("You take returns.")
                  .inference(model, OPTIONS)
                  .listener(turns.of(factory, type))
                  .history(shortening)
                  .toolMethods(new Noting(), Approver.allow())
                  .tool(Harnesses.echo("look"), Approver.allow())
                  .build());
      for (int turn = 1; turn <= 14; turn++) {
        say(harness, padded((turn % 3 == 0 ? "work " : "turn ") + turn, 100));
      }

      var rebuilt = rebuilt(harness.events(agent));

      var shown = List.copyOf(model.shown);
      assertThat(shown).anySatisfy(it -> assertThat(it.summaries()).isNotEmpty());
      assertThat(shown).anySatisfy(it -> assertThat(it.history()).contains(brief));
      assertThat(shown)
          .anySatisfy(it ->
              assertThat(it.activeTurn().exchanges())
                  .anySatisfy(round -> assertThat(round.ambient()).isNotEmpty()));
      assertThat(rebuilt).containsExactlyElementsOf(shown);
    }

    @Test
    void is_written_before_the_model_is_asked() {
      var stored = new CopyOnWriteArrayList<Integer>();
      var model =
          new ScriptedModel(context -> {
            stored.add(
                JdbcClient.create(Harnesses.anotherDataSource())
                    .sql("SELECT count(*) FROM nessy_content WHERE agent_id = ?")
                    .param(agent.value())
                    .query(Integer.class)
                    .single());
            return Samples.answer("done");
          });
      var harness = harness(model, config -> {});

      say(harness, "one");

      // The input, and then the record's instructions, tools and options.
      assertThat(stored).containsExactly(4);
    }

    @Test
    void is_kept_with_every_outcome_of_a_call() {
      var tried = new AtomicBoolean();
      var model =
          new ScriptedModel(context ->
              switch (inputOf(context.activeTurn())) {
                case "refuse" -> Samples.refusal();
                case "fail" -> Samples.failure(Kind.PERMANENT);
                case "retry" ->
                    tried.getAndSet(true)
                        ? Samples.answer("done")
                        : Samples.failure(Kind.TRANSIENT);
                default -> Harnesses.callingThenAnswering(call("a", "look")).apply(context);
              });
      var harness = harness(model, config -> config.tool(Harnesses.echo("look"), Approver.allow()));

      say(harness, "look");
      say(harness, "refuse");
      say(harness, "fail");
      say(harness, "retry");

      var recorded =
          TurnEvents.split(harness.events(agent)).stream()
              .mapToInt(turn -> turn.calls().size())
              .sum();
      assertThat(model.shown).hasSize(6);
      assertThat(recorded).isEqualTo(6);
    }

    @Test
    void is_kept_with_an_answer_cut_off_and_with_calls_that_share_an_id() {
      var model =
          new ScriptedModel(context ->
              inputOf(context.activeTurn()).equals("cut")
                  ? new InferenceResult.Truncated(List.of(new Block.Text("so f")), Samples.USAGE)
                  : Samples.calls(call("a", "look"), call("a", "look")));
      var harness = harness(model, config -> config.tool(Harnesses.echo("look"), Approver.allow()));

      say(harness, "cut");
      say(harness, "same id");

      assertThat(TurnEvents.split(harness.events(agent)))
          .extracting(turn -> turn.calls().size())
          .containsExactly(1, 3);
      assertThat(model.shown).hasSize(4);
    }

    /** Every call again, from the records, the events and the stored content alone. */
    private List<InferenceContext> rebuilt(List<AgentEvent> events) {
      var contents =
          new Contents(
              new JdbcTemplate(Harnesses.dataSource()),
              Codecs.plain(type),
              Harnesses.transactions());
      var transcript = new Transcript(contents);
      var records = new CallRecords(contents, transcript, Harnesses.transactions());
      var all = TurnEvents.split(events);
      List<InferenceContext> rebuilt = new ArrayList<>();
      for (TurnEvents turn : all) {
        var calls = turn.calls();
        int made = 0;
        for (int i = 0; i < turn.events().size(); i++) {
          if (new TurnEvents(turn.id(), List.of(turn.events().get(i))).calls().isEmpty()) {
            continue;
          }
          var manifest = calls.get(made).manifest();
          var before = new TurnEvents(turn.id(), turn.events().subList(0, i));
          var active = transcript.read(agent, List.of(before)).get(turn.id());
          var exchanges = new ArrayList<>(active.exchanges());
          for (int round = 0; round < exchanges.size(); round++) {
            var exchange = exchanges.get(round);
            exchanges.set(
                round,
                new Exchange(
                    exchange.request(),
                    exchange.results(),
                    sections(contents, calls.get(round + 1).manifest().ambient())));
          }
          var past = records.past(agent, manifest, all);
          rebuilt.add(
              new InferenceContext(
                  text(contents, manifest.instructions()),
                  tools(contents, manifest),
                  past.summaries(),
                  past.history(),
                  sections(contents, manifest.state()),
                  sections(contents, manifest.memory()),
                  new Turn(active.input(), active.ambient(), exchanges, active.result())));
          made++;
        }
      }
      return rebuilt;
    }

    private String text(Contents contents, PayloadRef ref) {
      return ((Block.Text) contents.get(agent, List.of(ref)).get(ref).getFirst()).text();
    }

    private List<Section> sections(
        Contents contents, List<InferenceRequestManifest.Section> sections) {
      return sections.stream()
          .map(section -> new Section(section.kind(), text(contents, section.content())))
          .toList();
    }

    private List<ToolDescriptor> tools(Contents contents, InferenceRequestManifest manifest) {
      var document = contents.getDocuments(agent, List.of(manifest.tools())).get(manifest.tools());
      return document
          .get("offers")
          .valueStream()
          .map(offer ->
              new ToolDescriptor(
                  offer.get("name").asString(),
                  offer.get("description").asString(),
                  new Schema(offer.get("arguments").toString()),
                  Optional.ofNullable(offer.get("output"))
                      .map(output -> new Schema(output.toString()))))
          .toList();
    }
  }
}
