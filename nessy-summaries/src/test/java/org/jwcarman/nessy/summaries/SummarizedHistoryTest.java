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
import static org.awaitility.Awaitility.await;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.InvalidPayloadException;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.harness.HarnessBuilder;
import org.jwcarman.nessy.harness.HarnessFactory;
import org.jwcarman.nessy.harness.PastTurn;
import org.jwcarman.nessy.harness.TellHarness;
import org.jwcarman.nessy.harness.TurnListener;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.Turn;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class SummarizedHistoryTest {

  private static final Duration LIMIT = Duration.ofSeconds(60);
  private static final InferenceOptions OPTIONS = InferenceOptions.of("script");
  private static final Pattern NAMED = Pattern.compile("^\\[([0-9 ]*)]");
  private static final Pattern SAID = Pattern.compile("turn (\\d+)");

  private final AgentType type = new AgentType("agent-" + UUID.randomUUID());
  private final AgentId agent = AgentId.random();
  private final SizedModel model = new SizedModel();
  private final Notes notes = new Notes();
  private final List<Turn> heard = new CopyOnWriteArrayList<>();
  private final List<HarnessFactory> started = new ArrayList<>();
  private final Logger log = (Logger) LoggerFactory.getLogger(SummarizedHistory.class);
  private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

  private int said;

  @BeforeEach
  void listen() {
    logged.start();
    log.addAppender(logged);
    log.setLevel(Level.INFO);
  }

  @AfterEach
  void close() {
    log.detachAppender(logged);
    log.setLevel(null);
    started.forEach(HarnessFactory::close);
  }

  private static PlatformTransactionManager transactions() {
    return Database.transactions().getTransactionManager();
  }

  private SummarizedHistory history() {
    return SummarizedHistory.with(Database.dataSource(), transactions(), model, OPTIONS)
        .summarizer(notes);
  }

  private Timeline stored(AgentType of, AgentId agentId) {
    return new SummaryStore(Database.jdbc(), Database.transactions())
        .read(of, agentId, Pasts.AS_WRITTEN);
  }

  private Timeline stored(Pasts past) {
    return stored(past.agentType(), past.agentId());
  }

  private static void afterTurn(SummarizedHistory history, Pasts past) {
    history.summaries().afterTurn(past);
  }

  private List<String> logged(Level level) {
    return logged.list.stream()
        .filter(event -> event.getLevel() == level)
        .map(ILoggingEvent::getFormattedMessage)
        .toList();
  }

  /** The message of each thing thrown that was logged beside a line. */
  private List<String> thrown() {
    return logged.list.stream()
        .map(ILoggingEvent::getThrowableProxy)
        .filter(Objects::nonNull)
        .map(IThrowableProxy::getMessage)
        .toList();
  }

  /** A summarizer whose summaries say which turns they are of, and which can be made to fail. */
  private static final class Notes implements Summarizer {

    /** Which turns each call was given. */
    final List<List<Integer>> given = new CopyOnWriteArrayList<>();

    final List<List<String>> folded = new CopyOnWriteArrayList<>();
    final AtomicBoolean failing = new AtomicBoolean();
    Runnable before = () -> {};
    Function<List<Integer>, String> summary = turns -> named(turns) + " " + "x".repeat(400);
    Function<List<String>, String> fold = older -> named(numbersIn(older));

    @Override
    public String summarize(List<PastTurn> turns) {
      before.run();
      if (failing.get()) {
        throw new IllegalStateException("could not say: the-secret");
      }
      var numbers = turns.stream().map(turn -> number(turn.turn())).toList();
      given.add(numbers);
      return summary.apply(numbers);
    }

    @Override
    public String fold(List<String> older) {
      folded.add(older);
      return fold.apply(older);
    }

    static String named(List<Integer> turns) {
      return "[" + String.join(" ", turns.stream().map(String::valueOf).toList()) + "]";
    }

    List<Integer> everyTurnGiven() {
      return given.stream().flatMap(List::stream).toList();
    }
  }

  private static int number(Turn turn) {
    var found = SAID.matcher(SizedModel.words(turn));
    assertThat(found.find()).isTrue();
    return Integer.parseInt(found.group(1));
  }

  private static List<Integer> numbersIn(List<String> summaries) {
    var numbers = new ArrayList<Integer>();
    for (String summary : summaries) {
      var found = NAMED.matcher(summary);
      assertThat(found.find()).isTrue();
      for (String number : found.group(1).split(" ")) {
        numbers.add(Integer.parseInt(number));
      }
    }
    return numbers;
  }

  private static List<Integer> upTo(int last) {
    return IntStream.rangeClosed(1, last).boxed().toList();
  }

  private static List<Integer> summarized(InferenceContext call) {
    return numbersIn(
        call.summaries().stream()
            .filter(section -> section.kind().equals("summary"))
            .map(Section::text)
            .toList());
  }

  /** The turns a call names: those summarized, those shown whole, and the one under way. */
  private static List<Integer> covered(InferenceContext call) {
    var turns = new ArrayList<>(summarized(call));
    call.history().forEach(turn -> turns.add(number(turn)));
    turns.add(number(call.activeTurn()));
    return turns;
  }

  private static boolean leftOut(InferenceContext call) {
    return call.summaries().stream().anyMatch(section -> section.kind().equals("earlier-turns"));
  }

  private static void covers_every_turn_exactly_once(InferenceContext call) {
    assertThat(leftOut(call)).isFalse();
    assertThat(covered(call)).isEqualTo(upTo(number(call.activeTurn())));
  }

  private TellHarness<String> harness(SummarizedHistory history) {
    return harness(config -> config.history(history.history(), history.summaries()));
  }

  private TellHarness<String> harness(Customizer<HarnessBuilder.Settings<String, Void>> more) {
    var factory = HarnessFactory.of(Database.dataSource(), transactions());
    factory.start();
    started.add(factory);
    var settings =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You take notes.")
            .inference(model, OPTIONS)
            .listener(heardAtItsEnd(factory));
    more.customize(settings);
    return settings.build();
  }

  /** Keeps each turn whose end is heard, read from what is saved. */
  private TurnListener heardAtItsEnd(HarnessFactory factory) {
    return TurnListener.of(
        l -> l.onTurnEnded((id, event) -> heard.add(factory.turns(type, id).get(event.turnId()))));
  }

  /** Tells the agent the next turn, about 100 tokens of it, and waits until it is over. */
  private void say(TellHarness<String> harness) {
    int turn = ++said;
    harness.tell(agent, ("turn " + turn + " " + "y".repeat(400)).substring(0, 400));
    await().atMost(LIMIT).pollInterval(Duration.ofMillis(5)).until(() -> heard.size() >= turn);
  }

  /** Waits until nothing is left to do for the agent, the work after its turns included. */
  private void settle() {
    await().atMost(LIMIT).pollInterval(Duration.ofMillis(5)).until(() -> openTasks() == 0);
  }

  private int openTasks() {
    return JdbcClient.create(Database.dataSource())
        .sql("SELECT count(*) FROM pawl_task WHERE instance_id = ?")
        .param(agent.value().toString())
        .query(Integer.class)
        .single();
  }

  @Nested
  class A_long_life {

    @Test
    void over_a_long_life_every_turn_is_covered_exactly_once_in_every_call() {
      var harness = harness(history().limit(1000));

      for (int turn = 1; turn <= 300; turn++) {
        say(harness);
        settle();
      }

      assertThat(notes.folded).hasSizeGreaterThanOrEqualTo(3);
      assertThat(model.shown).hasSize(300).allSatisfy(call -> covers_every_turn_exactly_once(call));
      assertThat(notes.everyTurnGiven()).doesNotHaveDuplicates();
    }

    @Test
    void a_turn_that_starts_while_summaries_are_written_causes_no_second_round() {
      var writing = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      notes.before =
          () -> {
            writing.countDown();
            awaited(release);
          };
      var harness = harness(history().limit(1000));
      do {
        say(harness);
        await()
            .atMost(LIMIT)
            .pollInterval(Duration.ofMillis(5))
            .until(() -> writing.getCount() == 0 || openTasks() == 0);
        assertThat(said).isLessThan(60);
      } while (writing.getCount() > 0);
      var before = model.shown.size();

      // Two, so that the first of them has a size by the turn that followed it.
      say(harness);
      say(harness);
      release.countDown();
      settle();

      assertThat(model.shown).hasSize(before + 2);
      assertThat(summarized(model.shown.getLast())).isEmpty();
      // One round saved, and no turn given twice.
      assertThat(stored(type, agent).version()).isEqualTo(1);
      assertThat(notes.everyTurnGiven()).isNotEmpty().doesNotHaveDuplicates();
    }

    @Test
    void two_servers_that_finish_turns_of_one_agent_at_once_summarize_no_turn_twice() {
      var history = history().limit(1000);
      var one = harness(history);
      var other = harness(history);

      for (int turn = 1; turn <= 100; turn++) {
        say(turn % 2 == 0 ? one : other);
      }
      settle();

      var kept = numbersIn(stored(type, agent).summaries().stream().map(Written::text).toList());
      assertThat(kept).isNotEmpty().isEqualTo(upTo(kept.size()));
      assertThat(notes.everyTurnGiven()).isNotEmpty().doesNotHaveDuplicates();
      assertThat(model.shown).hasSize(100).allSatisfy(call -> covers_every_turn_exactly_once(call));
    }

    @Test
    void
        while_summaries_fail_turns_are_left_out_at_twice_the_limit_and_a_later_success_fills_the_gap() {
      var harness = harness(history().limit(1000));
      notes.failing.set(true);
      while (model.shown.isEmpty() || !leftOut(model.shown.getLast())) {
        say(harness);
        settle();
        assertThat(said).isLessThan(60);
      }
      var during = model.shown.getLast();
      assertThat(during.summaries()).allMatch(section -> section.kind().equals("earlier-turns"));
      assertThat(during.history()).isNotEmpty();
      assertThat(model.shown.get(said - 10))
          .satisfies(call -> covers_every_turn_exactly_once(call));

      notes.failing.set(false);
      say(harness);
      settle();
      say(harness);
      settle();

      covers_every_turn_exactly_once(model.shown.getLast());
    }

    @Test
    void a_vendor_that_stops_reporting_sizes_leaves_the_agent_covered() {
      var harness = harness(history().limit(1000));
      for (int turn = 1; turn <= 30; turn++) {
        say(harness);
        settle();
      }
      var before = stored(type, agent).through().orElseThrow();
      model.reporting = false;

      for (int turn = 1; turn <= 100; turn++) {
        say(harness);
        settle();
      }

      assertThat(stored(type, agent).through())
          .hasValueSatisfying(through -> assertThat(through).isGreaterThan(before));
      assertThat(model.shown)
          .allSatisfy(call -> assertThat(call.history()).hasSizeLessThanOrEqualTo(40));
      // A call that cuts by counting says so, until its turn is over and they are summarized.
      assertThat(model.shown.stream().filter(call -> leftOut(call)).count()).isBetween(1L, 10L);
      assertThat(model.shown)
          .filteredOn(call -> !leftOut(call))
          .isNotEmpty()
          .allSatisfy(call -> assertThat(covered(call)).isEqualTo(upTo(number(call.activeTurn()))));
    }

    @Test
    void an_old_agent_is_caught_up_with_a_piece_at_a_time() {
      var plain = harness(config -> config.history(past -> past.turns()));
      for (int turn = 1; turn <= 200; turn++) {
        say(plain);
      }
      settle();
      started.removeLast().close();
      var clock = new AtomicLong();
      notes.before = () -> clock.addAndGet(Duration.ofMinutes(2).toNanos());
      var history =
          new SummarizedHistory(
                  Database.dataSource(),
                  transactions(),
                  model,
                  OPTIONS,
                  Duration.ofMinutes(5),
                  clock::get)
              .summarizer(notes)
              .limit(4000);
      var harness = harness(history);

      say(harness);
      settle();

      // Runs are started at 0, 2 and 4 minutes, and none at 6.
      assertThat(notes.given).hasSize(3);
      assertThat(stored(type, agent).summaries()).hasSize(3);

      do {
        say(harness);
        settle();
        assertThat(said).isLessThan(240);
      } while (leftOut(model.shown.getLast()));

      covers_every_turn_exactly_once(model.shown.getLast());
      assertThat(notes.everyTurnGiven()).doesNotHaveDuplicates();
    }

    @Test
    void an_agent_that_was_shown_only_its_newest_turns_is_caught_up_with_in_one_round() {
      var plain = harness(config -> config.history(past -> past.last(3)));
      for (int turn = 1; turn <= 20; turn++) {
        say(plain);
      }
      settle();
      started.removeLast().close();
      var harness = harness(history().limit(4000));

      say(harness);
      settle();
      for (int turn = 1; turn <= 5; turn++) {
        say(harness);
        settle();
      }

      assertThat(stored(type, agent).version()).isEqualTo(1);
      assertThat(model.shown.subList(21, 26))
          .allSatisfy(call -> covers_every_turn_exactly_once(call));
    }

    @Test
    void a_run_is_no_longer_than_a_quarter_of_the_limit_where_the_past_moved_every_turn() {
      var plain = harness(config -> config.history(past -> past.last(3)));
      for (int turn = 1; turn <= 160; turn++) {
        say(plain);
      }
      settle();
      started.removeLast().close();
      var harness = harness(history().limit(800));

      say(harness);
      settle();

      // A turn is about 100 tokens of text, and a quarter of the limit is 200.
      assertThat(notes.given).isNotEmpty().allSatisfy(run -> assertThat(run).hasSizeLessThan(4));
    }

    @Test
    void an_agent_that_was_shown_its_first_turn_and_its_newest_is_not_shown_all_of_them_at_once() {
      var plain =
          harness(config ->
              config.history(past ->
                  past.turns().size() < 4
                      ? past.turns()
                      : Stream.concat(past.turns().stream().limit(1), past.last(3).stream())
                          .toList()));
      for (int turn = 1; turn <= 60; turn++) {
        say(plain);
      }
      settle();
      started.removeLast().close();
      var harness = harness(history().limit(1000));

      say(harness);

      // A turn is about 100 tokens, and the model need only read a little more than 2,000.
      assertThat(model.shown.getLast().history()).hasSizeBetween(1, 21);
    }

    private void awaited(CountDownLatch latch) {
      try {
        assertThat(latch.await(LIMIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }
  }

  /** With a limit of 1,000, these are four runs of two turns, and 9 and 10 stay whole. */
  private static Pasts tenTurns() {
    return Pasts.of(10, 100).called(1, 1001);
  }

  @Nested
  class Writing_that_fails {

    private final SummarizedHistory history = history().limit(1000);
    private final Pasts past = tenTurns();

    @Test
    void summaries_written_before_the_one_that_failed_are_saved() {
      var fail = new AtomicBoolean(true);
      notes.summary =
          turns -> {
            if (turns.contains(5) && fail.getAndSet(false)) {
              throw new IllegalStateException("could not say: the-secret");
            }
            return Notes.named(turns);
          };

      afterTurn(history, past);

      assertThat(stored(past).summaries())
          .extracting(Written::text)
          .containsExactly("[1 2]", "[3 4]");
      assertThat(notes.folded).isEmpty();
      assertThat(logged(Level.WARN))
          .singleElement()
          .asString()
          .contains("java.lang.IllegalStateException")
          .doesNotContain("the-secret");
      assertThat(thrown()).containsExactly("could not say: the-secret");

      var next = new ArrayList<>(past.turns());
      next.add(Pasts.turn(11, 100));
      notes.given.clear();
      afterTurn(history, past.with(next).called(5, 1001));

      assertThat(notes.given.getFirst()).containsExactly(5, 6);
      // Turns 10 and 11 are now the newest quarter, so 9 is due too.
      assertThat(stored(past).through()).contains(TurnId.of(9));
    }

    @Test
    void a_blank_summary_is_a_failure() {
      notes.summary = turns -> " \n ";

      afterTurn(history, past);

      nothing_was_saved_and_one_warning_was_logged();
    }

    @Test
    void a_summary_that_is_null_is_a_failure() {
      notes.summary = turns -> null;

      afterTurn(history, past);

      nothing_was_saved_and_one_warning_was_logged();
    }

    @Test
    void a_long_ago_of_more_than_2000_tokens_is_a_failure() {
      notes.fold = older -> "x".repeat(8001);

      afterTurn(history, past);

      assertThat(notes.folded).hasSize(1);
      assertThat(stored(past).summaries()).hasSize(4).noneMatch(it -> it.text().startsWith("x"));
      assertThat(logged(Level.WARN))
          .singleElement()
          .asString()
          .contains("java.lang.IllegalStateException");
    }

    @Test
    void a_long_ago_of_2000_tokens_is_saved_in_place_of_the_oldest_with_its_usage_not_reported() {
      notes.fold = older -> "x".repeat(8000);

      afterTurn(history, past);

      var summaries = stored(past).summaries();
      assertThat(summaries).hasSize(3);
      assertThat(summaries.getFirst())
          .isEqualTo(new Written(TurnId.of(1), TurnId.of(4), "x".repeat(8000), Usage.unreported()));
      assertThat(logged(Level.WARN)).isEmpty();
    }

    @Test
    void an_interrupted_thread_stays_interrupted_and_what_was_written_is_saved() {
      notes.summary =
          turns -> {
            if (turns.contains(3)) {
              Thread.currentThread().interrupt();
            }
            return Notes.named(turns);
          };

      afterTurn(history, past);

      assertThat(Thread.interrupted()).isTrue();
      assertThat(notes.given).hasSize(2);
      assertThat(stored(past).through()).contains(TurnId.of(4));
    }

    @Test
    void an_error_is_passed_on_and_what_was_written_is_saved() {
      notes.summary =
          turns -> {
            if (turns.contains(3)) {
              throw new AssertionError("broken");
            }
            return Notes.named(turns);
          };
      var contributor = history.summaries();

      assertThatThrownBy(() -> contributor.afterTurn(past)).isInstanceOf(AssertionError.class);

      assertThat(stored(past).through()).contains(TurnId.of(2));
    }

    @Test
    void a_turn_that_cannot_be_read_ends_the_round_and_what_was_written_is_saved() {
      var turns = new ArrayList<>(past.turns());
      turns.set(
          4,
          new Pasts.Watched(
              turns.get(4),
              () -> {
                throw new InvalidPayloadException(
                    "Unable to decode JSON", new IllegalStateException("the-secret"));
              }));

      afterTurn(history, past.with(turns));

      assertThat(stored(past).through()).contains(TurnId.of(2));
      assertThat(logged(Level.WARN))
          .singleElement()
          .asString()
          .contains("a summary could not be written")
          .doesNotContain("the-secret");
      assertThat(thrown()).isEmpty();
    }

    @Test
    void what_a_codec_says_of_a_turn_it_cannot_read_is_logged_without_its_causes() {
      var turns = new ArrayList<>(past.turns());
      turns.set(
          4,
          new Pasts.Watched(
              turns.get(4),
              () -> {
                throw new IllegalStateException(
                    "wrapped: the-secret",
                    new InvalidPayloadException(
                        "the key of kms-7 is gone", new IllegalStateException("the-secret")));
              }));

      afterTurn(history, past.with(turns));

      assertThat(logged(Level.WARN))
          .singleElement()
          .asString()
          .contains("the key of kms-7 is gone")
          .doesNotContain("the-secret");
      assertThat(thrown()).isEmpty();
    }

    @Test
    void a_fold_that_fails_is_warned_of_as_the_fold() {
      notes.fold =
          older -> {
            throw new IllegalStateException("could not fold: the-secret");
          };

      afterTurn(history, past);

      assertThat(stored(past).summaries()).hasSize(4);
      assertThat(logged(Level.WARN))
          .singleElement()
          .asString()
          .contains("could not be folded")
          .doesNotContain("a summary could not be written");
      assertThat(thrown()).containsExactly("could not fold: the-secret");
    }

    private void nothing_was_saved_and_one_warning_was_logged() {
      assertThat(stored(past).version()).isZero();
      assertThat(logged(Level.WARN)).hasSize(1);
    }
  }

  @Nested
  class Reading_turns {

    private final List<Long> read = new CopyOnWriteArrayList<>();

    private Pasts watched(Pasts past) {
      return past.with(
          past.turns().stream()
              .<PastTurn>map(turn -> new Pasts.Watched(turn, () -> read.add(turn.id().value())))
              .toList());
    }

    @Test
    void is_not_done_while_a_context_is_built() {
      var history = history().limit(1000);
      var past = watched(tenTurns());

      history.history().history(past);
      history.summaries().summaries(past);

      assertThat(read).isEmpty();
    }

    @Test
    void goes_no_further_than_the_round_had_time_for() {
      var clock = new AtomicLong();
      notes.before = () -> clock.addAndGet(Duration.ofMinutes(3).toNanos());
      var history =
          new SummarizedHistory(
                  Database.dataSource(),
                  transactions(),
                  model,
                  OPTIONS,
                  Duration.ofMinutes(5),
                  clock::get)
              .summarizer(notes)
              .limit(1000);

      afterTurn(history, watched(Pasts.of(100, 100).called(1, 1001)));

      assertThat(notes.given).hasSize(2);
      assertThat(read).isNotEmpty().allMatch(turn -> turn <= 7 || turn >= 98);
    }
  }

  @Nested
  class A_save_that_somebody_else_made_first {

    @Test
    void drops_what_was_written_and_says_so() {
      var past = tenTurns();
      var other = history().limit(1000);
      var once = new AtomicBoolean();
      notes.before =
          () -> {
            if (!once.getAndSet(true)) {
              afterTurn(other, past);
            }
          };

      afterTurn(history().limit(1000), past);

      assertThat(stored(past).version()).isEqualTo(1);
      assertThat(numbersIn(stored(past).summaries().stream().map(Written::text).toList()))
          .isEqualTo(upTo(8));
      assertThat(logged(Level.INFO)).filteredOn(line -> line.contains("somebody else")).hasSize(1);
    }
  }

  @Nested
  class The_two_contributors {

    @Test
    void read_what_their_callers_transaction_sees() {
      var history = history().limit(1000);
      var past = tenTurns();
      var turns = history.history();
      var summaries = history.summaries();
      var view = new TransactionTemplate(transactions());
      view.setReadOnly(true);
      view.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);

      view.executeWithoutResult(status -> {
        assertThat(turns.history(past)).hasSize(10);
        savedElsewhere(history, past);
        assertThat(summaries.summaries(past)).isEmpty();
        assertThat(turns.history(past)).hasSize(10);
      });

      assertThat(turns.history(past)).hasSize(2);
      assertThat(summaries.summaries(past)).isNotEmpty();
    }

    private void savedElsewhere(SummarizedHistory history, Pasts past) {
      var writer = new Thread(() -> afterTurn(history, past));
      writer.start();
      try {
        assertThat(writer.join(LIMIT)).isTrue();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }

    @Test
    void the_limit_is_logged_at_startup() {
      history().limit(4321).history();

      assertThat(logged(Level.INFO)).singleElement().asString().contains("4321");
    }
  }
}
