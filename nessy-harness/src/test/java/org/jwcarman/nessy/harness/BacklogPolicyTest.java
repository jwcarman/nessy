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
import static org.jwcarman.nessy.harness.Harnesses.rowsWaiting;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentStatus.Activity;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.BacklogItem;
import org.jwcarman.nessy.api.BacklogPolicy;
import org.jwcarman.nessy.api.TellOutcome;
import org.jwcarman.nessy.harness.Harnesses.Note;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class BacklogPolicyTest {

  /** The facts of an agent whose inputs are looked at for them. */
  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface Noted {
    @JsonTypeName("word")
    record Word(String word) implements Noted {}
  }

  /** An input that a merge function can change, as it is not a value. */
  record Bag(List<String> items) {}

  private final HarnessFactory factory = Harnesses.factory();
  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();

  /** Lets go of the first turn, which is held so that what comes later waits. */
  private final CountDownLatch go = new CountDownLatch(1);

  private final ScriptedModel model =
      new ScriptedModel(context -> {
        waitFor(go);
        return Samples.answer("done");
      });

  @AfterEach
  void close() {
    go.countDown();
    factory.close();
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

  private static Note note(String author, String body) {
    return new Note(author, body);
  }

  private static Note ann(String body) {
    return note("ann", body);
  }

  private static Note bob(String body) {
    return note("bob", body);
  }

  private static BacklogPolicy<Note> mergingByAuthor(String between) {
    return BacklogPolicy.mergeBy(
        Note::author, (a, b) -> note(a.author(), a.body() + between + b.body()));
  }

  private HarnessBuilder.Facts<Note> building(InputRenderer<Note> renderer) {
    return factory.harness(type.value()).input(Note.class, renderer);
  }

  private TellHarness<Note> harness(BacklogPolicy<Note> policy, InputRenderer<Note> renderer) {
    return building(renderer)
        .instructions("You take notes.")
        .inference(model, OPTIONS)
        .backlogPolicy(policy)
        .build();
  }

  private TellHarness<Note> harness(BacklogPolicy<Note> policy) {
    return harness(policy, RENDERER);
  }

  /** Gives the agent a first input, whose turn is held. */
  private TellHarness<Note> busy(TellHarness<Note> harness) {
    harness.tell(agent, ann("start"));
    await().atMost(LIMIT).until(() -> model.shown.size() == 1);
    return harness;
  }

  private TellHarness<Note> busy(BacklogPolicy<Note> policy) {
    return busy(harness(policy));
  }

  private static String textOf(InferenceContext context) {
    return ((Block.Text) context.activeTurn().input().getFirst()).text();
  }

  /** What the model was shown, turn by turn, once every turn is over. */
  private List<String> shown() {
    go.countDown();
    await()
        .atMost(LIMIT)
        .until(() -> factory.work().status(type, agent).activity() == Activity.IDLE);
    return model.shown.stream().map(BacklogPolicyTest::textOf).toList();
  }

  private List<String> shownAfter(BacklogPolicy<Note> policy, Note... waiting) {
    var harness = busy(policy);
    for (Note one : waiting) {
      harness.tell(agent, one);
    }
    return shown();
  }

  /** As if everything waiting had arrived an hour before it did. */
  private void ageWhatWaits() {
    JdbcClient.create(Harnesses.dataSource())
        .sql(
            "UPDATE nessy_backlog SET arrived_at = arrived_at - INTERVAL '1 hour'"
                + " WHERE agent_id = ?")
        .param(agent.value())
        .update();
  }

  private static String everyMessageOf(Throwable thrown) {
    return Stream.iterate(thrown, cause -> cause != null, Throwable::getCause)
        .map(String::valueOf)
        .reduce("", String::concat);
  }

  private static String everythingIn(ILoggingEvent event) {
    var causes =
        Stream.iterate(event.getThrowableProxy(), cause -> cause != null, IThrowableProxy::getCause)
            .map(IThrowableProxy::getMessage);
    return Stream.concat(Stream.of(event.getFormattedMessage()), causes)
        .map(String::valueOf)
        .reduce("", String::concat);
  }

  @Nested
  class A_ready_made_policy {

    @Test
    void that_keeps_all_keeps_every_input_in_order() {
      assertThat(shownAfter(BacklogPolicy.keepAll(), ann("1"), bob("2"), ann("3")))
          .containsExactly("ann: start", "ann: 1", "bob: 2", "ann: 3");
    }

    @Test
    void that_keeps_the_latest_keeps_one() {
      assertThat(shownAfter(BacklogPolicy.keepLatest(), ann("1"), bob("2"), ann("3")))
          .containsExactly("ann: start", "ann: 3");
    }

    @Test
    void that_is_bounded_drops_the_oldest() {
      assertThat(shownAfter(BacklogPolicy.bounded(2), ann("1"), bob("2"), ann("3")))
          .containsExactly("ann: start", "bob: 2", "ann: 3");
    }

    @Test
    void that_replaces_by_key_keeps_the_newest_in_the_place_of_the_first() {
      assertThat(shownAfter(BacklogPolicy.replaceBy(Note::author), ann("1"), bob("2"), ann("3")))
          .containsExactly("ann: start", "ann: 3", "bob: 2");
    }

    @Test
    void that_drops_repeats_keeps_the_first_of_each_key() {
      assertThat(shownAfter(BacklogPolicy.dropRepeats(Note::author), ann("1"), bob("2"), ann("3")))
          .containsExactly("ann: start", "ann: 1", "bob: 2");
    }

    @Test
    void that_merges_by_key_combines_in_the_place_of_the_first() {
      assertThat(shownAfter(mergingByAuthor(" and "), ann("1"), bob("2"), ann("3")))
          .containsExactly("ann: start", "ann: 1 and 3", "bob: 2");
    }

    @Test
    void that_expires_forgets_what_was_saved_longer_ago_than_that() {
      var harness = busy(BacklogPolicy.<Note>keepAll().expiring(Duration.ofMinutes(1)));
      harness.tell(agent, ann("1"));
      ageWhatWaits();

      harness.tell(agent, bob("2"));
      harness.tell(agent, ann("3"));

      assertThat(shown()).containsExactly("ann: start", "bob: 2", "ann: 3");
    }

    @Test
    void that_is_capped_keeps_the_newest() {
      assertThat(shownAfter(BacklogPolicy.<Note>keepAll().capped(2), ann("1"), bob("2"), ann("3")))
          .containsExactly("ann: start", "bob: 2", "ann: 3");
    }
  }

  @Nested
  class A_policy_of_the_applications_own {

    private final BacklogPolicy<Note> bossFirst =
        (backlog, incoming) -> {
          if (incoming.input().author().equals("boss")) {
            backlog.prepend(incoming);
          } else {
            backlog.append(incoming);
          }
        };

    @Test
    void can_put_an_input_ahead_of_everything_that_waits() {
      assertThat(
              shownAfter(
                  bossFirst, ann("1"), note("boss", "2"), bob("3"), note("boss", "4"), ann("5")))
          .containsExactly("ann: start", "boss: 4", "boss: 2", "ann: 1", "bob: 3", "ann: 5");
    }

    /** What an application writes to order by importance: keep the input, then sort what waits. */
    @Test
    void that_reads_back_the_input_it_kept_still_has_tell_refuse_one_that_cannot_be_started_on() {
      BacklogPolicy<Note> sorting =
          (backlog, incoming) -> {
            backlog.append(incoming);
            backlog.rewrite(
                backlog.all().stream()
                    .sorted(Comparator.comparing(item -> item.input().author()))
                    .toList());
          };
      var harness =
          building(RENDERER)
              .facts(
                  Noted.class,
                  facts ->
                      facts.fromInput((input, context) -> {
                        throw new IllegalStateException("too loud");
                      }))
              .instructions("You take notes.")
              .inference(model, OPTIONS)
              .backlogPolicy(sorting)
              .build();
      var one = ann("1");

      assertThatThrownBy(() -> harness.tell(agent, one)).hasMessage("too loud");

      assertThat(rowsWaiting(agent)).isZero();
    }

    @Test
    void leaves_the_row_of_an_input_that_it_does_not_change() {
      var harness = busy(BacklogPolicy.replaceBy(Note::author));
      harness.tell(agent, ann("1"));
      harness.tell(agent, bob("2"));
      harness.tell(agent, note("cat", "3"));
      var before = rows();

      harness.tell(agent, bob("4"));

      var after = rows();
      assertThat(after).hasSize(3);
      assertThat(after.getFirst()).isEqualTo(before.getFirst());
      assertThat(after.getLast()).isEqualTo(before.getLast());
    }

    private List<UUID> rows() {
      return JdbcClient.create(Harnesses.dataSource())
          .sql("SELECT id FROM nessy_backlog WHERE agent_id = ? ORDER BY place, id")
          .param(agent.value())
          .query(UUID.class)
          .list();
    }

    @Test
    void does_not_take_the_recipient_from_an_input_it_leaves_unchanged() {
      var harness = busy(BacklogPolicy.replaceBy(Note::author));
      harness.tell(agent, ann("1"));
      harness.tell(agent, bob("2"));
      // As an asked server of a rolling deploy leaves it.
      var jdbc = JdbcClient.create(Harnesses.dataSource());
      jdbc.sql(
              "UPDATE nessy_backlog SET recipient_kind = 'application', recipient = ?"
                  + " WHERE id = ?")
          .params("{}".getBytes(StandardCharsets.UTF_8), rows().getFirst())
          .update();

      harness.tell(agent, bob("3"));

      assertThat(
              jdbc.sql(
                      "SELECT count(*) FROM nessy_backlog"
                          + " WHERE agent_id = ? AND recipient_kind IS NOT NULL")
                  .param(agent.value())
                  .query(Integer.class)
                  .single())
          .isEqualTo(1);
    }

    @Test
    void loses_and_doubles_nothing_while_turns_come_and_go() throws Exception {
      go.countDown();
      var harness = harness(mergingByAuthor(" "));
      var told = IntStream.range(0, 300).mapToObj(Integer::toString).toList();

      // Not closed, which would wait for a tell that never returns.
      var threads = Executors.newFixedThreadPool(12);
      try {
        var tells = new ArrayList<Future<TellOutcome>>();
        for (String one : told) {
          tells.add(threads.submit(() -> harness.tell(agent, ann(one))));
        }
        for (Future<TellOutcome> tell : tells) {
          assertThat(tell).succeedsWithin(LIMIT);
        }
      } finally {
        threads.shutdownNow();
      }

      await().atMost(LIMIT).untilAsserted(() -> assertThat(rowsWaiting(agent)).isZero());
      var heard =
          shown().stream()
              .flatMap(text -> Arrays.stream(text.substring("ann: ".length()).split(" ")))
              .toList();
      assertThat(heard).containsExactlyInAnyOrderElementsOf(told);
    }

    /** Each item is checked by its input and its time, after each of many changes. */
    @Test
    void keeps_the_order_it_gave_through_any_run_of_changes() {
      var random = new Random(42);
      var wrong = new CopyOnWriteArrayList<String>();
      BacklogPolicy<Note> changing =
          (backlog, incoming) -> {
            if (incoming.input().body().equals("start")) {
              backlog.append(incoming);
              return;
            }
            var base = Instant.parse("2026-01-01T00:00:00Z");
            var expected = new ArrayList<BacklogItem<Note>>();
            for (int step = 0; step < 400; step++) {
              // Few inputs and two times, so that equal ones meet.
              var item =
                  new BacklogItem<>(
                      ann("" + random.nextInt(4)), base.plusSeconds(random.nextInt(2)));
              switch (random.nextInt(5)) {
                case 0 -> {
                  backlog.append(item);
                  expected.add(item);
                }
                case 1 -> {
                  backlog.prepend(item);
                  expected.addFirst(item);
                }
                case 2 -> {
                  backlog.dropOldest(1);
                  if (!expected.isEmpty()) {
                    expected.removeFirst();
                  }
                }
                default -> {
                  var next = new ArrayList<>(backlog.all());
                  Collections.shuffle(next, random);
                  if (next.size() > 3) {
                    next.subList(0, random.nextInt(3)).clear();
                  }
                  next.add(random.nextInt(next.size() + 1), item);
                  if (random.nextBoolean()) {
                    next.add(next.getFirst());
                  }
                  backlog.rewrite(next);
                  expected = next;
                }
              }
              if (!backlog.all().equals(expected) || backlog.size() != expected.size()) {
                wrong.add("step " + step);
              }
            }
            backlog.replaceAll(incoming);
          };
      var harness = busy(changing);

      harness.tell(agent, ann("1"));

      assertThat(wrong).isEmpty();
      assertThat(shown()).containsExactly("ann: start", "ann: 1");
    }

    @Test
    void writes_only_what_it_changes_when_the_front_has_been_taken() {
      var harness = busy(BacklogPolicy.replaceBy(Note::author));
      harness.tell(agent, ann("1"));
      harness.tell(agent, bob("2"));
      harness.tell(agent, note("cat", "3"));
      harness.tell(agent, note("dan", "4"));
      var jdbc = JdbcClient.create(Harnesses.dataSource());
      // As its turn leaves it.
      jdbc.sql("DELETE FROM nessy_backlog WHERE id = ?").param(rows().getFirst()).update();
      var before = versions();

      harness.tell(agent, note("dan", "5"));

      assertThat(versions()).startsWith(before.get(0), before.get(1));
    }

    /** Changes for each row that is written, even as it was. */
    private List<String> versions() {
      return JdbcClient.create(Harnesses.dataSource())
          .sql(
              "SELECT xmin::text || '/' || id FROM nessy_backlog WHERE agent_id = ? ORDER BY place, id")
          .param(agent.value())
          .query(String.class)
          .list();
    }

    @Test
    void sees_each_change_it_has_made() {
      var sizes = new CopyOnWriteArrayList<Integer>();
      BacklogPolicy<Note> watching =
          (backlog, incoming) -> {
            if (incoming.input().body().equals("start")) {
              backlog.append(incoming);
              return;
            }
            backlog.append(incoming);
            sizes.add(backlog.size());
            backlog.dropOldest(1);
            sizes.add(backlog.all().size());
            backlog.append(incoming);
            backlog.replaceAll(incoming);
            sizes.add(backlog.size());
            backlog.rewrite(List.of(incoming, incoming));
            sizes.add(backlog.size());
          };
      var harness = busy(watching);

      harness.tell(agent, ann("1"));

      assertThat(sizes).containsExactly(1, 0, 1, 2);
      assertThat(shown()).containsExactly("ann: start", "ann: 1", "ann: 1");
    }

    @Test
    void does_not_have_what_it_leaves_unchanged_rendered_again() {
      var rendered = new CopyOnWriteArrayList<String>();
      InputRenderer<Note> counting =
          input -> {
            rendered.add(input.body());
            return RENDERER.render(input);
          };
      BacklogPolicy<Note> rewriting =
          (backlog, incoming) -> {
            backlog.rewrite(backlog.all());
            backlog.append(incoming);
          };
      var harness = busy(harness(rewriting, counting));
      harness.tell(agent, ann("1"));
      rendered.clear();

      harness.tell(agent, bob("2"));

      assertThat(rendered).containsExactly("2");
    }

    @Test
    void keeps_what_a_merge_function_adds_to_the_input_that_waits() {
      BacklogPolicy<Bag> merging =
          BacklogPolicy.mergeBy(
              bag -> "one",
              (waiting, arriving) -> {
                waiting.items().addAll(arriving.items());
                return waiting;
              });
      var harness =
          factory
              .harness(type.value())
              .input(Bag.class, InputRenderer.text(bag -> String.join(",", bag.items())))
              .instructions("You take bags.")
              .inference(model, OPTIONS)
              .backlogPolicy(merging)
              .build();
      harness.tell(agent, new Bag(new ArrayList<>(List.of("start"))));
      await().atMost(LIMIT).until(() -> model.shown.size() == 1);

      harness.tell(agent, new Bag(new ArrayList<>(List.of("a"))));
      harness.tell(agent, new Bag(new ArrayList<>(List.of("b"))));

      assertThat(shown()).containsExactly("start", "a,b");
    }
  }

  @Nested
  class Under_a_policy {

    /** An input whose kind can turn against it after it was saved, as a new version may. */
    record Strict(String word) {
      static final AtomicBoolean BROKEN = new AtomicBoolean();

      Strict {
        if (BROKEN.get() && word.startsWith("SECRET")) {
          throw new AssertionError("never " + word);
        }
      }
    }

    @Test
    void a_waiting_input_that_meets_an_error_when_read_is_not_quoted_to_another_sender() {
      var harness =
          factory
              .harness(type.value())
              .input(Strict.class, InputRenderer.text(Strict::word))
              .instructions("You take words.")
              .inference(model, OPTIONS)
              .backlogPolicy(BacklogPolicy.dropRepeats(Strict::word))
              .build();
      harness.tell(agent, new Strict("start"));
      await().atMost(LIMIT).until(() -> model.shown.size() == 1);
      harness.tell(agent, new Strict("SECRET-1"));
      var second = new Strict("2");

      Strict.BROKEN.set(true);
      try {
        assertThatThrownBy(() -> harness.tell(agent, second))
            .satisfies(thrown -> assertThat(everyMessageOf(thrown)).doesNotContain("SECRET"));
      } finally {
        Strict.BROKEN.set(false);
      }
    }

    @Test
    void a_failed_statement_that_a_policy_hides_is_not_logged_and_saves_nothing() {
      var jdbc = JdbcClient.create(Harnesses.dataSource());
      var harness =
          busy((backlog, incoming) -> {
            backlog.append(incoming);
            if (!incoming.input().body().equals("start")) {
              try {
                jdbc.sql("SELECT CAST(? AS INTEGER)")
                    .param("SECRET-" + incoming.input().body())
                    .query(Integer.class)
                    .single();
              } catch (RuntimeException _) {
                // Hidden.
              }
            }
          });
      var word = ann("word");
      var root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
      var tx = (Logger) LoggerFactory.getLogger("org.springframework");
      var before = tx.getLevel();
      var heard = new ListAppender<ILoggingEvent>();
      heard.start();
      root.addAppender(heard);
      tx.setLevel(Level.DEBUG);
      try {
        assertThatThrownBy(() -> harness.tell(agent, word)).isInstanceOf(RuntimeException.class);
      } finally {
        tx.setLevel(before);
        root.detachAppender(heard);
      }

      assertThat(rowsWaiting(agent)).isZero();
      assertThat(List.copyOf(heard.list))
          .isNotEmpty()
          .extracting(BacklogPolicyTest::everythingIn)
          .noneMatch(line -> line.contains("SECRET"));
    }

    @Test
    void an_agent_that_is_idle_starts_on_what_it_is_told() {
      harness(BacklogPolicy.keepLatest()).tell(agent, ann("1"));

      assertThat(shown()).containsExactly("ann: 1");
    }

    @Test
    void a_running_turn_is_never_touched() {
      assertThat(shownAfter(BacklogPolicy.keepLatest(), ann("1"), ann("2")))
          .containsExactly("ann: start", "ann: 2");
    }

    @Test
    void what_waits_is_counted_after_merging_and_dropping() {
      var harness = busy(mergingByAuthor("+").capped(2));

      harness.tell(agent, ann("1"));
      harness.tell(agent, ann("2"));
      harness.tell(agent, bob("3"));
      harness.tell(agent, note("cat", "4"));

      assertThat(factory.work().status(type, agent).queued()).isEqualTo(2);
    }

    @Test
    void a_dropped_input_is_still_accepted() {
      var harness = busy(BacklogPolicy.dropRepeats(Note::author));
      harness.tell(agent, ann("1"));

      assertThat(harness.tell(agent, ann("2"))).isEqualTo(new TellOutcome.Accepted());
      assertThat(shown()).containsExactly("ann: start", "ann: 1");
    }

    @Test
    void a_policy_that_throws_saves_nothing_and_leaves_what_waited() {
      var thrown = new IllegalStateException("not today");
      var harness =
          busy((backlog, incoming) -> {
            if (incoming.input().body().equals("boom")) {
              backlog.replaceAll(incoming);
              throw thrown;
            }
            backlog.append(incoming);
          });
      harness.tell(agent, ann("1"));
      var boom = ann("boom");

      assertThatThrownBy(() -> harness.tell(agent, boom)).isSameAs(thrown);

      assertThat(shown()).containsExactly("ann: start", "ann: 1");
    }

    @Test
    void an_error_from_a_policy_saves_nothing() {
      var thrown = new AssertionError("broken");
      var harness =
          busy((backlog, incoming) -> {
            backlog.append(incoming);
            if (incoming.input().body().equals("boom")) {
              throw thrown;
            }
          });
      var boom = ann("boom");

      assertThatThrownBy(() -> harness.tell(agent, boom)).isSameAs(thrown);

      assertThat(rowsWaiting(agent)).isZero();
    }

    @Test
    void what_a_policy_throws_is_not_logged() {
      var harness =
          busy((backlog, incoming) -> {
            if (!incoming.input().body().equals("start")) {
              throw new IllegalStateException("SECRET-" + incoming.input().body());
            }
            backlog.append(incoming);
          });
      var word = ann("word");
      var root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
      var spring = (Logger) LoggerFactory.getLogger("org.springframework");
      var before = spring.getLevel();
      var heard = new ListAppender<ILoggingEvent>();
      heard.start();
      root.addAppender(heard);
      spring.setLevel(Level.DEBUG);
      try {
        assertThatThrownBy(() -> harness.tell(agent, word)).hasMessage("SECRET-word");
      } finally {
        spring.setLevel(before);
        root.detachAppender(heard);
      }

      assertThat(List.copyOf(heard.list))
          .isNotEmpty()
          .extracting(BacklogPolicyTest::everythingIn)
          .noneMatch(line -> line.contains("SECRET"));
    }

    @Test
    void a_merged_input_that_cannot_be_rendered_is_refused_by_tell() {
      InputRenderer<Note> renderer =
          input -> {
            if (input.body().contains("+")) {
              throw new IllegalStateException("cannot show a sum");
            }
            return RENDERER.render(input);
          };
      var harness = busy(harness(mergingByAuthor("+"), renderer));
      harness.tell(agent, ann("1"));
      var second = ann("2");

      assertThatThrownBy(() -> harness.tell(agent, second)).hasMessage("cannot show a sum");

      assertThat(shown()).containsExactly("ann: start", "ann: 1");
    }

    @Test
    void an_input_the_policy_made_that_cannot_be_started_on_is_refused_by_tell() {
      var harness =
          building(RENDERER)
              .facts(
                  Noted.class,
                  facts ->
                      facts.fromInput((input, context) -> {
                        if (input.body().endsWith("!")) {
                          throw new IllegalStateException("too loud");
                        }
                      }))
              .instructions("You take notes.")
              .inference(model, OPTIONS)
              .backlogPolicy((backlog, incoming) ->
                  backlog.append(
                      new BacklogItem<>(
                          note(incoming.input().author(), incoming.input().body() + "!"),
                          incoming.arrivedAt())))
              .build();
      var one = ann("1");

      assertThatThrownBy(() -> harness.tell(agent, one)).hasMessage("too loud");

      assertThat(rowsWaiting(agent)).isZero();
    }

    @Test
    void a_waiting_input_that_can_no_longer_be_read_stops_the_policy_without_being_quoted() {
      var harness = busy(BacklogPolicy.replaceBy(Note::author));
      harness.tell(agent, ann("1"));
      JdbcClient.create(Harnesses.dataSource())
          .sql("UPDATE nessy_backlog SET input = ? WHERE agent_id = ?")
          .params("{\"SECRET\":1".getBytes(StandardCharsets.UTF_8), agent.value())
          .update();
      var second = bob("2");

      assertThatThrownBy(() -> harness.tell(agent, second))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("cannot be read")
          .hasMessageNotContaining("SECRET")
          .hasNoCause();

      assertThat(rowsWaiting(agent)).isEqualTo(1);
    }

    @Test
    void a_tell_that_is_rolled_back_leaves_the_backlog_as_it_was() {
      var harness = busy(BacklogPolicy.keepLatest());
      harness.tell(agent, ann("1"));
      var second = ann("2");

      Harnesses.transactions()
          .executeWithoutResult(status -> {
            harness.tell(agent, second);
            status.setRollbackOnly();
          });

      assertThat(shown()).containsExactly("ann: start", "ann: 1");
    }

    @Test
    void many_tells_at_once_with_a_policy_that_merges_lose_nothing() throws Exception {
      var harness = busy(mergingByAuthor(" "));
      var told = IntStream.range(0, 50).mapToObj(Integer::toString).toList();

      try (var threads = Executors.newFixedThreadPool(told.size())) {
        var tells = new ArrayList<Future<TellOutcome>>();
        for (String one : told) {
          tells.add(threads.submit(() -> harness.tell(agent, ann(one))));
        }
        for (Future<TellOutcome> tell : tells) {
          tell.get(LIMIT.toSeconds(), TimeUnit.SECONDS);
        }
      }

      assertThat(rowsWaiting(agent)).isEqualTo(1);
      var merged = shown().getLast().substring("ann: ".length());
      assertThat(Arrays.asList(merged.split(" "))).containsExactlyInAnyOrderElementsOf(told);
    }
  }
}
