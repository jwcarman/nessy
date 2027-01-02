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
import static org.jwcarman.nessy.harness.Harnesses.callingThenAnswering;
import static org.jwcarman.nessy.harness.Harnesses.running;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.CallFailure;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TellOutcome;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.backend.event.ActionRequest;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.nessy.harness.ReturnFact.CustomerVerified;
import org.jwcarman.nessy.harness.ReturnFact.OrderConfirmed;
import org.jwcarman.nessy.harness.ReturnFact.ReasonGiven;
import org.jwcarman.pawl.TaskPolicy;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.tool.ToolSource;
import org.jwcarman.varve.tool.annotation.AnnotatedTools;
import org.jwcarman.varve.tool.annotation.ToolMethod;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Tools that say what they have learned, on a real database. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class KnowledgeTest {

  private static final String NOT_RUN = "The tool could not be run. Nothing was done.";

  private static final ReturnFact ORDER = new OrderConfirmed("A-1");
  private static final ReturnFact VERIFIED = new CustomerVerified();

  private static final Block.ToolCall ACT = call("a", "act");

  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final Turns turns = new Turns();
  private final HarnessFactory factory = Harnesses.factory();
  private final ScriptedModel model = new ScriptedModel(callingThenAnswering(ACT));

  @AfterEach
  void close() {
    factory.close();
  }

  /** A family of facts that this harness does not have. */
  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface OtherFact {
    @JsonTypeName("noted")
    record Noted() implements OtherFact {}
  }

  /** A fact that is not equal to itself once it has been written and read. */
  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface ScanFact {
    @JsonTypeName("scanned")
    record Scanned(int[] pages) implements ScanFact {}
  }

  public static final class Act {
    private final Function<ToolContext<ReturnFact>, String> work;

    Act(Function<ToolContext<ReturnFact>, String> work) {
      this.work = work;
    }

    @ToolMethod("Does it")
    public String act(ToolContext<ReturnFact> context) {
      return work.apply(context);
    }
  }

  public static final class Failing {
    @ToolMethod("Does it")
    public ToolResult act(ToolContext<ReturnFact> context) {
      context.establish(ORDER);
      return new ToolResult("a", List.of(new Block.Text("no such order")), true);
    }
  }

  public static final class Two {
    private final CyclicBarrier both = new CyclicBarrier(2);

    @ToolMethod("Does the first")
    public String first(ToolContext<ReturnFact> context) {
      meet(both);
      context.establish(ORDER);
      return "done";
    }

    @ToolMethod("Does the second")
    public String second(ToolContext<ReturnFact> context) {
      meet(both);
      context.establish(VERIFIED);
      return "done";
    }
  }

  public static final class AsksForOthers {
    private final AtomicInteger ran = new AtomicInteger();

    @ToolMethod("Does it")
    public String act(ToolContext<OtherFact> context) {
      ran.incrementAndGet();
      return "done";
    }
  }

  public static final class Scanning {
    private final AtomicReference<RuntimeException> refused = new AtomicReference<>();

    @ToolMethod("Does it")
    public String act(ToolContext<ScanFact> context) {
      try {
        context.establish(new ScanFact.Scanned(new int[] {1}));
      } catch (IllegalArgumentException e) {
        refused.set(e);
      }
      return "done";
    }
  }

  public static final class Unscanning {
    private final AtomicReference<RuntimeException> refused = new AtomicReference<>();

    @ToolMethod("Does it")
    public String act(ToolContext<ScanFact> context) {
      try {
        context.refute(new ScanFact.Scanned(new int[] {1}));
      } catch (IllegalArgumentException e) {
        refused.set(e);
      }
      return "done";
    }
  }

  @Test
  void a_fact_that_does_not_read_back_is_refused_when_it_is_refuted() {
    var tool = new Unscanning();
    var harness = harness(ScanFact.class, tool);

    turn(harness);

    assertThat(tool.refused.get()).hasMessageContaining("Scanned");
    assertThat(events(harness, AgentEvent.ToolSucceeded.class)).hasSize(1);
  }

  public static final class Looking {
    private final AtomicReference<ToolContext<?>> seen = new AtomicReference<>();

    @ToolMethod("Does it")
    public String act(ToolContext<?> context) {
      seen.set(context);
      return "done";
    }
  }

  private static void meet(CyclicBarrier barrier) {
    try {
      barrier.await(20, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    } catch (BrokenBarrierException | TimeoutException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void hold(CountDownLatch latch) {
    try {
      if (!latch.await(20, TimeUnit.SECONDS)) {
        throw new IllegalStateException("never released");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static void join(Thread thread) {
    try {
      assertThat(thread.join(LIMIT)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static ToolSource annotated(Object tools) {
    return AnnotatedTools.of(
        tools, config -> config.resolver(ToolContexts.resolver((executable, family) -> {})));
  }

  private <F> TellHarness<String> harness(Class<F> facts, Object tools) {
    return factory
        .harness(type.value())
        .input(String.class)
        .facts(facts, Customizer.withDefaults())
        .instructions("You take returns.")
        .inference(model, OPTIONS)
        .listener(turns.of(factory, type))
        .toolMethods(tools, Approver.allow())
        .build();
  }

  private TellHarness<String> harness(Object tools) {
    return harness(ReturnFact.class, tools);
  }

  private TellHarness<String> harnessOfSource(ToolSource source) {
    return factory
        .harness(type.value())
        .input(String.class)
        .facts(ReturnFact.class, Customizer.withDefaults())
        .instructions("You take returns.")
        .inference(model, OPTIONS)
        .listener(turns.of(factory, type))
        .toolSource(source, Approver.allow())
        .build();
  }

  private TellHarness<String> harness(Object tools, TaskPolicy policy) {
    return factory
        .harness(type.value())
        .input(String.class)
        .facts(ReturnFact.class, Customizer.withDefaults())
        .instructions("You take returns.")
        .inference(model, OPTIONS)
        .listener(turns.of(factory, type))
        .toolMethods(tools, Approver.allow(), settings -> settings.taskPolicy(policy))
        .build();
  }

  /** Tells the agent, and waits for the turn to be over. */
  private void turn(TellHarness<String> harness) {
    int before = turns.heard.size();
    harness.tell(agent, "one");
    turns.atLeast(before + 1);
  }

  private List<ReturnFact> known() {
    return factory.knowledge(type, agent, ReturnFact.class).all();
  }

  private List<AgentEvent> events(TellHarness<String> harness) {
    return running(harness).events(agent);
  }

  private <E extends AgentEvent> List<E> events(TellHarness<String> harness, Class<E> kind) {
    return events(harness).stream().filter(kind::isInstance).map(kind::cast).toList();
  }

  private JdbcClient database() {
    return JdbcClient.create(Harnesses.dataSource());
  }

  private int rows() {
    return database()
        .sql("SELECT count(*) FROM nessy_fact WHERE agent_id = ?")
        .param(agent.value())
        .query(Integer.class)
        .single();
  }

  private List<Long> savedAt() {
    return database()
        .sql("SELECT established_at FROM nessy_fact WHERE agent_id = ? ORDER BY established_at")
        .param(agent.value())
        .query(Long.class)
        .list();
  }

  private List<ToolResult> resultsTheModelWasShown() {
    return model.shown.getLast().activeTurn().exchanges().getLast().results();
  }

  @Nested
  class A_tool {

    @Test
    void establishes_a_fact() {
      var harness =
          harness(
              new Act(context -> {
                context.establish(ORDER);
                return "done";
              }));

      turn(harness);

      assertThat(known()).containsExactly(ORDER);
      var succeeded = events(harness, AgentEvent.ToolSucceeded.class);
      assertThat(succeeded).hasSize(1);
      assertThat(savedAt()).containsExactly(succeeded.getFirst().seq().value());
    }

    @Test
    void sees_its_own_changes_at_once() {
      var afterEstablishing = new AtomicReference<List<ReturnFact>>();
      var afterRefuting = new AtomicReference<List<ReturnFact>>();
      var harness =
          harness(
              new Act(context -> {
                context.establish(ORDER);
                afterEstablishing.set(context.knowledge().all());
                context.refute(ORDER);
                afterRefuting.set(context.knowledge().all());
                context.establish(VERIFIED);
                return "done";
              }));

      turn(harness);

      assertThat(afterEstablishing.get()).containsExactly(ORDER);
      assertThat(afterRefuting.get()).isEmpty();
      assertThat(known()).containsExactly(VERIFIED);
    }

    @Test
    void knows_what_earlier_calls_established() {
      var seen = new AtomicReference<List<ReturnFact>>();
      var harness =
          harness(
              new Act(context -> {
                seen.set(context.knowledge().all());
                context.establish(ORDER);
                return "done";
              }));

      turn(harness);
      turn(harness);

      assertThat(seen.get()).containsExactly(ORDER);
    }

    @Test
    void that_throws_changes_nothing() {
      var harness =
          harness(
              new Act(context -> {
                context.establish(ORDER);
                throw new IllegalStateException("boom");
              }));

      turn(harness);

      assertThat(events(harness, AgentEvent.ToolFailed.class)).hasSize(1);
      assertThat(rows()).isZero();
    }

    @Test
    void that_returns_a_failure_changes_nothing() {
      var harness = harness(new Failing());

      turn(harness);

      assertThat(events(harness, AgentEvent.ToolFailed.class)).hasSize(1);
      assertThat(rows()).isZero();
    }
  }

  @Test
  void a_result_whose_facts_cannot_be_saved_is_not_recorded_either() {
    var calls = new AtomicInteger();
    var harness =
        harness(
            new Act(context -> {
              if (calls.incrementAndGet() == 1) {
                context.establish(ORDER);
              } else {
                // What is known can no longer be read, so nothing can be added to it.
                database()
                    .sql(
                        "UPDATE nessy_fact SET body = convert_to('{\"type\":\"gone\"}', 'UTF8') WHERE agent_id = ?")
                    .param(agent.value())
                    .update();
                context.establish(VERIFIED);
              }
              return "done";
            }));
    turn(harness);

    turn(harness);

    assertThat(calls).hasValue(2);
    assertThat(events(harness, AgentEvent.ToolSucceeded.class)).hasSize(1);
    assertThat(events(harness, AgentEvent.ToolFailed.class)).hasSize(1);
    assertThat(rows()).isEqualTo(1);
  }

  @Test
  void two_tools_side_by_side_both_establish_theirs() {
    var both = new ScriptedModel(callingThenAnswering(call("a", "first"), call("b", "second")));
    var harness =
        factory
            .harness(type.value())
            .input(String.class)
            .facts(ReturnFact.class, Customizer.withDefaults())
            .instructions("You take returns.")
            .inference(both, OPTIONS)
            .listener(turns.of(factory, type))
            .toolMethods(new Two(), Approver.allow())
            .build();

    turn(harness);

    assertThat(known()).containsExactlyInAnyOrder(ORDER, VERIFIED);
    var succeeded = events(harness, AgentEvent.ToolSucceeded.class);
    assertThat(succeeded).hasSize(2);
    assertThat(savedAt())
        .containsExactlyElementsOf(succeeded.stream().map(event -> event.seq().value()).toList());
  }

  @Nested
  class An_attempt_that_was_given_up_on {

    @Test
    void changes_nothing_however_late_it_is() {
      var release = new CountDownLatch(1);
      var thread = new AtomicReference<Thread>();
      var established = new AtomicInteger();
      var harness =
          harness(
              new Act(context -> {
                thread.set(Thread.currentThread());
                hold(release);
                context.establish(ORDER);
                established.incrementAndGet();
                return "done";
              }),
              TaskPolicy.once(Duration.ofSeconds(1)));

      harness.tell(agent, "one");
      await().atMost(LIMIT).until(() -> !events(harness, AgentEvent.ToolFailed.class).isEmpty());
      release.countDown();
      join(thread.get());
      factory.close();

      assertThat(established).hasValue(1);
      assertThat(events(harness, AgentEvent.ToolFailed.class))
          .extracting(AgentEvent.ToolFailed::kind)
          .containsExactly(CallFailure.PAST_DEADLINE);
      assertThat(events(harness, AgentEvent.ToolSucceeded.class)).isEmpty();
      assertThat(rows()).isZero();
    }

    @Test
    void leaves_only_the_facts_of_the_one_whose_result_was_saved() {
      var release = new CountDownLatch(1);
      var first = new AtomicReference<Thread>();
      var attempts = new AtomicInteger();
      var harness =
          harness(
              new Act(context -> {
                if (attempts.incrementAndGet() == 1) {
                  first.set(Thread.currentThread());
                  hold(release);
                  context.establish(new ReasonGiven("first"));
                } else {
                  context.establish(new ReasonGiven("second"));
                }
                return "done";
              }),
              TaskPolicy.retrying(2).attemptTimeout(Duration.ofSeconds(1)));

      harness.tell(agent, "one");
      await().atMost(LIMIT).until(() -> !events(harness, AgentEvent.ToolSucceeded.class).isEmpty());
      release.countDown();
      join(first.get());
      turns.atLeast(1);

      assertThat(attempts).hasValue(2);
      assertThat(known()).containsExactly(new ReasonGiven("second"));
      assertThat(rows()).isEqualTo(1);
    }
  }

  @Nested
  class A_tool_that_cannot_be_given_its_facts {

    private final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    private List<String> errors() {
      return List.copyOf(logged.list).stream()
          .filter(event -> event.getLevel().equals(Level.ERROR))
          .map(ILoggingEvent::getFormattedMessage)
          .toList();
    }

    private void listen() {
      logged.start();
      root.addAppender(logged);
    }

    @AfterEach
    void stopListening() {
      root.detachAppender(logged);
    }

    @Test
    void is_not_run_when_its_method_asks_for_other_facts() {
      listen();
      var tool = new AsksForOthers();
      // Its build would be refused as tool methods, so it comes as a source, to be caught when run.
      var harness = harnessOfSource(annotated(tool));

      turn(harness);

      assertThat(tool.ran).hasValue(0);
      assertThat(resultsTheModelWasShown()).containsExactly(ToolResult.failed(ACT, NOT_RUN));
      assertThat(events(harness, AgentEvent.ToolFailed.class))
          .extracting(AgentEvent.ToolFailed::kind)
          .containsExactly(CallFailure.FAILED);
      assertThat(errors())
          .hasSize(1)
          .allMatch(line ->
              line.contains(agent.value().toString())
                  && line.contains("act")
                  && line.contains("OtherFact"));
    }

    @Test
    void is_not_run_when_a_fact_cannot_be_read() {
      var ran = new AtomicInteger();
      var harness =
          harness(
              new Act(context -> {
                ran.incrementAndGet();
                return "done";
              }));
      var changes = new Changes<ReturnFact>(RecordFamily.facts(ReturnFact.class));
      changes.establish(ORDER);
      var facts =
          new Facts<>(
              new JdbcTemplate(Harnesses.dataSource()),
              Codecs.plain(type),
              RecordFamily.facts(ReturnFact.class));
      Harnesses.transactions()
          .executeWithoutResult(status ->
              facts.save(agent, Seq.of(1), TurnId.of(1), Optional.of(CallId.of("z")), changes));
      database()
          .sql(
              "UPDATE nessy_fact SET body = convert_to('{\"type\":\"gone\"}', 'UTF8') WHERE agent_id = ?")
          .param(agent.value())
          .update();
      listen();

      turn(harness);

      assertThat(ran).hasValue(0);
      assertThat(resultsTheModelWasShown()).containsExactly(ToolResult.failed(ACT, NOT_RUN));
      assertThat(errors())
          .hasSize(1)
          .allMatch(line ->
              line.contains(agent.value().toString())
                  && line.contains("act")
                  && line.contains("ReturnFact"));
    }
  }

  @Test
  void a_tool_that_an_earlier_attempt_ran_is_not_said_to_have_done_nothing() {
    var ran = new AtomicInteger();
    var harness =
        harness(
            new Act(context -> {
              if (ran.incrementAndGet() == 1) {
                context.establish(ORDER);
                return "done";
              }
              // Its work is done, and then the attempt fails and what is known cannot be read.
              database()
                  .sql(
                      "UPDATE nessy_fact SET body = convert_to('{\"type\":\"gone\"}', 'UTF8') WHERE agent_id = ?")
                  .param(agent.value())
                  .update();
              throw new IllegalStateException("boom");
            }),
            TaskPolicy.retrying(2));
    turn(harness);

    turn(harness);

    assertThat(ran).hasValue(2);
    assertThat(resultsTheModelWasShown())
        .containsExactly(
            ToolResult.failed(
                ACT,
                "Nobody knows whether this was done. It may have been. Check before trying it"
                    + " again."));
  }

  public static final class Wrapping {
    private final AtomicInteger worked = new AtomicInteger();

    @ToolMethod("Does it")
    public ToolResult act(ToolContext<ReturnFact> context) {
      worked.incrementAndGet();
      return annotated(new AsksForOthers()).tools().getFirst().call(ACT);
    }
  }

  @Test
  void
      a_tool_that_worked_and_then_called_one_asking_for_other_facts_is_not_said_to_have_done_nothing() {
    var tool = new Wrapping();
    var harness = harness(tool);

    turn(harness);

    assertThat(tool.worked).hasValue(1);
    assertThat(resultsTheModelWasShown())
        .isNotEmpty()
        .doesNotContain(ToolResult.failed(ACT, NOT_RUN));
  }

  @Test
  void a_result_waits_for_whoever_holds_the_backlog() {
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var harness =
        harness(
            new Act(context -> {
              started.countDown();
              hold(release);
              context.establish(ORDER);
              return "done";
            }));
    harness.tell(agent, "one");
    hold(started);

    Harnesses.transactions()
        .executeWithoutResult(status -> {
          new Backlog(new JdbcTemplate(Harnesses.dataSource()), Codecs.plain(type)).lock(agent);
          int holder = database().sql("SELECT pg_backend_pid()").query(Integer.class).single();
          release.countDown();
          await().atMost(LIMIT).until(() -> waitingFor(holder) > 0);
          assertThat(events(harness, AgentEvent.ToolSucceeded.class)).isEmpty();
        });

    turns.atLeast(1);
    assertThat(known()).containsExactly(ORDER);
  }

  /** How many connections wait for a lock that this one holds. */
  private static int waitingFor(int holder) {
    return JdbcClient.create(Harnesses.anotherDataSource())
        .sql("SELECT count(*) FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))")
        .param(holder)
        .query(Integer.class)
        .single();
  }

  @Test
  void a_harness_without_knowledge_still_gives_a_tool_its_agent_turn_and_key() {
    var tool = new Looking();
    var harness =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You take returns.")
            .inference(model, OPTIONS)
            .listener(turns.of(factory, type))
            .toolMethods(tool, Approver.allow())
            .build();

    turn(harness);

    var context = tool.seen.get();
    var requested = events(harness, AgentEvent.ActionsRequested.class).getFirst();
    var key = ((ActionRequest.ToolCall) requested.actions().getFirst()).idempotencyKey();
    var turn = events(harness, AgentEvent.ToolSucceeded.class).getFirst().turn();
    assertThat(context.agentId()).isEqualTo(agent);
    assertThat(context.turn()).isEqualTo(turn);
    assertThat(context.idempotencyKey()).isEqualTo(key);
    assertThat(context.knowledge().all()).isEmpty();
    assertThat(rows()).isZero();
  }

  @Test
  void a_fact_that_reads_back_differently_is_refused() {
    var tool = new Scanning();
    var harness = harness(ScanFact.class, tool);

    turn(harness);

    assertThat(tool.refused.get()).hasMessageContaining("Scanned");
    assertThat(events(harness, AgentEvent.ToolSucceeded.class)).hasSize(1);
    assertThat(rows()).isZero();
  }

  /** A fact with a component that whoever made it can still change. */
  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface PartsFact {
    @JsonTypeName("parts-found")
    record PartsFound(List<String> parts) implements PartsFact {}
  }

  public static final class Gathering {
    @ToolMethod("Does it")
    public String act(ToolContext<PartsFact> context) {
      var parts = new ArrayList<>(List.of("axle"));
      context.establish(new PartsFact.PartsFound(parts));
      parts.add("wheel");
      return "done";
    }
  }

  @Test
  void a_fact_is_saved_as_it_was_when_it_was_established() {
    var harness = harness(PartsFact.class, new Gathering());

    turn(harness);

    assertThat(events(harness, AgentEvent.ToolSucceeded.class)).hasSize(1);
    assertThat(factory.knowledge(type, agent, PartsFact.class).all())
        .containsExactly(new PartsFact.PartsFound(List.of("axle")));
  }

  public static final class Retracting {
    private final AtomicInteger calls = new AtomicInteger();

    @ToolMethod("Does it")
    public String act(ToolContext<PartsFact> context) {
      if (calls.incrementAndGet() == 1) {
        context.establish(new PartsFact.PartsFound(List.of("axle")));
      } else {
        var parts = new ArrayList<>(List.of("axle"));
        context.refute(new PartsFact.PartsFound(parts));
        parts.add("wheel");
      }
      return "done";
    }
  }

  @Test
  void a_fact_is_refuted_as_it_was_when_it_was_refuted() {
    var harness = harness(PartsFact.class, new Retracting());

    turn(harness);
    turn(harness);

    assertThat(events(harness, AgentEvent.ToolSucceeded.class)).hasSize(2);
    assertThat(factory.knowledge(type, agent, PartsFact.class).all()).isEmpty();
  }

  private TellHarness<String> partsFromInput(
      BiConsumer<String, InputContext<PartsFact>> fromInput) {
    return factory
        .harness(type.value())
        .input(String.class)
        .facts(PartsFact.class, facts -> facts.fromInput(fromInput))
        .instructions("You take returns.")
        .inference(new ScriptedModel(context -> Samples.answer("done")), OPTIONS)
        .listener(turns.of(factory, type))
        .build();
  }

  @Test
  void a_fact_from_input_is_saved_as_it_was_when_it_was_established() {
    var harness =
        partsFromInput((input, context) -> {
          var parts = new ArrayList<>(List.of("axle"));
          context.establish(new PartsFact.PartsFound(parts));
          parts.add("wheel");
        });

    turn(harness);

    assertThat(factory.knowledge(type, agent, PartsFact.class).all())
        .containsExactly(new PartsFact.PartsFound(List.of("axle")));
  }

  @Test
  void a_fact_from_input_is_refuted_as_it_was_when_it_was_refuted() {
    var calls = new AtomicInteger();
    var harness =
        partsFromInput((input, context) -> {
          if (calls.incrementAndGet() == 1) {
            context.establish(new PartsFact.PartsFound(List.of("axle")));
          } else {
            var parts = new ArrayList<>(List.of("axle"));
            context.refute(new PartsFact.PartsFound(parts));
            parts.add("wheel");
          }
        });

    turn(harness);
    turn(harness);

    assertThat(calls).hasValue(2);
    assertThat(factory.knowledge(type, agent, PartsFact.class).all()).isEmpty();
  }

  /** Changes the list of every fact that its context says is known. */
  private static void addAWheel(Knowledge<PartsFact> knowledge) {
    knowledge.all().forEach(fact -> ((PartsFact.PartsFound) fact).parts().add("wheel"));
  }

  public static final class Meddling {
    @ToolMethod("Does it")
    public String act(ToolContext<PartsFact> context) {
      context.establish(new PartsFact.PartsFound(List.of("axle")));
      addAWheel(context.knowledge());
      return "done";
    }
  }

  @Test
  void a_fact_handed_back_by_knowledge_and_changed_is_saved_as_it_was_established() {
    var harness = harness(PartsFact.class, new Meddling());

    turn(harness);

    assertThat(events(harness, AgentEvent.ToolSucceeded.class)).hasSize(1);
    assertThat(factory.knowledge(type, agent, PartsFact.class).all())
        .containsExactly(new PartsFact.PartsFound(List.of("axle")));
  }

  public static final class MeddlingWithWhatWasKnown {
    private final AtomicInteger calls = new AtomicInteger();

    @ToolMethod("Does it")
    public String act(ToolContext<PartsFact> context) {
      if (calls.incrementAndGet() == 1) {
        context.establish(new PartsFact.PartsFound(List.of("axle")));
      } else {
        addAWheel(context.knowledge());
        context.refute(new PartsFact.PartsFound(List.of("axle")));
      }
      return "done";
    }
  }

  @Test
  void a_known_fact_that_a_tool_changed_is_still_refuted_as_it_was_saved() {
    var harness = harness(PartsFact.class, new MeddlingWithWhatWasKnown());

    turn(harness);
    turn(harness);

    assertThat(events(harness, AgentEvent.ToolSucceeded.class)).hasSize(2);
    assertThat(factory.knowledge(type, agent, PartsFact.class).all()).isEmpty();
  }

  public static final class Finding {
    @ToolMethod("Finds the order")
    public String find(ToolContext<ReturnFact> context) {
      context.establish(ORDER);
      return "found";
    }
  }

  public static final class Returning {
    @ToolMethod("Sends it back")
    public String sendBack() {
      return "sent";
    }
  }

  @Nested
  class What_the_model_is_shown {

    private final Block.ToolCall find = call("f", "find");
    private final Block.ToolCall verify = call("v", "verify");

    private TellHarness<String> harness(
        HarnessFactory on,
        ScriptedModel scripted,
        Customizer<FactsConfig<String, ReturnFact>> knowledge,
        Customizer<ToolsConfig<ReturnFact>> offering,
        Object... tools) {
      var settings =
          on.harness(type.value())
              .input(String.class)
              .facts(ReturnFact.class, knowledge)
              .instructions("You take returns.")
              .inference(scripted, OPTIONS)
              .listener(turns.of(on, type));
      for (Object tool : tools) {
        settings.toolMethods(tool, Approver.allow(), offering);
      }
      return settings.build();
    }

    private Customizer<FactsConfig<String, ReturnFact>> byName() {
      return facts -> facts.shownAs(KnowledgeRenderer.eachFact(Object::toString));
    }

    private Customizer<ToolsConfig<ReturnFact>> sendingBackConfirmedOrders() {
      return tools ->
          tools.offerWhen((tool, context) ->
              !tool.name().equals("sendBack") || context.knowledge().has(OrderConfirmed.class));
    }

    /** Calls what it has been given, one round at a time, and then answers. */
    private ScriptedModel inRounds(Block.ToolCall... calls) {
      return new ScriptedModel(context -> {
        int done = context.activeTurn().exchanges().size();
        return done < calls.length ? Samples.calls(calls[done]) : Samples.answer("done");
      });
    }

    private static List<String> offered(InferenceContext context) {
      return context.tools().stream().map(ToolDescriptor::name).toList();
    }

    private static Section knows(ReturnFact... facts) {
      return new Section(
          "knowledge", String.join("\n", Arrays.stream(facts).map(ReturnFact::toString).toList()));
    }

    private void say(TellHarness<String> harness) {
      int before = turns.heard.size();
      harness.tell(agent, "one");
      turns.atLeast(before + 1);
    }

    @Test
    void includes_what_a_tool_established_and_offers_the_tool_that_needs_it() {
      var scripted = inRounds(find);
      var harness =
          harness(
              factory,
              scripted,
              byName(),
              sendingBackConfirmedOrders(),
              new Finding(),
              new Returning());

      say(harness);

      assertThat(scripted.shown).hasSize(2);
      var first = scripted.shown.getFirst();
      var second = scripted.shown.getLast();
      assertThat(offered(first)).containsExactly("find");
      assertThat(first.state()).isEmpty();
      assertThat(offered(second)).containsExactly("find", "sendBack");
      assertThat(second.state()).isEmpty();
      assertThat(second.activeTurn().exchanges().getFirst().ambient())
          .containsExactly(knows(ORDER));
    }

    @Test
    void begins_each_request_of_a_turn_as_the_one_before_it_did() {
      var calls = List.of(find, verify, call("f2", "find"));
      var scripted =
          new ScriptedModel(context -> {
            int done = context.activeTurn().exchanges().size();
            return context.history().isEmpty() || done == calls.size()
                ? Samples.answer("done")
                : Samples.calls(calls.get(done));
          });
      var harness =
          harness(
              factory,
              scripted,
              byName(),
              Customizer.withDefaults(),
              new Finding(),
              new Verifying());
      say(harness);
      scripted.shown.clear();

      say(harness);

      assertThat(scripted.shown).hasSize(4);
      assertThat(scripted.shown.getFirst().history()).hasSize(1);
      for (int i = 1; i < 4; i++) {
        var earlier = scripted.shown.get(i - 1);
        var later = scripted.shown.get(i);
        assertThat(later.withActiveTurn(earlier.activeTurn())).isEqualTo(earlier);
        assertThat(later.activeTurn().input()).isEqualTo(earlier.activeTurn().input());
        assertThat(later.activeTurn().exchanges()).hasSize(i);
        assertThat(later.activeTurn().exchanges().subList(0, i - 1))
            .isEqualTo(earlier.activeTurn().exchanges());
      }
      assertThat(scripted.shown.getLast().activeTurn().exchanges())
          .extracting(Exchange::ambient)
          .containsExactly(List.of(knows(ORDER)), List.of(knows(ORDER, VERIFIED)), List.of());
    }

    @Test
    void still_offers_a_tool_that_was_called_though_it_is_no_longer_said_yes_to() {
      var scripted =
          new ScriptedModel(context ->
              context.history().isEmpty() && context.activeTurn().exchanges().isEmpty()
                  ? Samples.calls(find)
                  : Samples.answer("done"));
      var no = new AtomicBoolean();
      var harness =
          harness(
              factory,
              scripted,
              facts ->
                  facts.fromInput((input, context) -> {
                    if (no.get()) {
                      context.clearKnowledge();
                    }
                  }),
              tools -> tools.offerWhen((tool, context) -> !no.get()),
              new Finding(),
              new Returning());
      say(harness);
      no.set(true);
      scripted.shown.clear();

      say(harness);

      assertThat(known()).isEmpty();
      assertThat(scripted.shown).isNotEmpty();
      assertThat(offered(scripted.shown.getFirst())).containsExactly("find");
    }

    @Test
    void offers_a_stand_in_for_a_tool_that_is_gone_and_a_call_to_it_fails() {
      var scripted = inRounds(find);
      say(harness(factory, scripted, byName(), sendingBackConfirmedOrders(), new Finding()));
      factory.close();

      try (var again = Harnesses.factory()) {
        var scriptedAgain = inRounds(find);
        var harness =
            harness(again, scriptedAgain, byName(), sendingBackConfirmedOrders(), new Returning());
        say(harness);

        var first = scriptedAgain.shown.getFirst();
        assertThat(offered(first)).containsExactly("sendBack", "find");
        assertThat(first.tools().getLast().description()).isEqualTo("No longer available");
        assertThat(events(harness, AgentEvent.ToolFailed.class))
            .extracting(AgentEvent.ToolFailed::message)
            .containsExactly("there is no tool named 'find'");
      }
    }

    @Test
    void is_asked_for_again_when_choosing_the_tools_throws_once() {
      var asked = new AtomicInteger();
      var scripted = new ScriptedModel(context -> Samples.answer("done"));
      var harness =
          harness(
              factory,
              scripted,
              Customizer.withDefaults(),
              tools ->
                  tools.offerWhen((tool, context) -> {
                    if (asked.incrementAndGet() == 1) {
                      throw new IllegalStateException("not yet");
                    }
                    return true;
                  }),
              new Finding());

      say(harness);

      assertThat(asked).hasValue(2);
      assertThat(events(harness, AgentEvent.InferenceAnswered.class)).hasSize(1);
      assertThat(scripted.shown).hasSize(1);
    }

    @Test
    void is_not_asked_for_at_all_after_choosing_the_tools_throws_three_times() {
      var asked = new AtomicInteger();
      var scripted = new ScriptedModel(context -> Samples.answer("done"));
      var harness =
          harness(
              factory,
              scripted,
              Customizer.withDefaults(),
              tools ->
                  tools.offerWhen((tool, context) -> {
                    asked.incrementAndGet();
                    throw new IllegalStateException("never");
                  }),
              new Finding());

      say(harness);

      assertThat(asked).hasValue(3);
      assertThat(events(harness, AgentEvent.InferenceFailed.class)).hasSize(1);
      assertThat(scripted.shown).isEmpty();
    }
  }

  public static final class Verifying {
    @ToolMethod("Verifies the customer")
    public String verify(ToolContext<ReturnFact> context) {
      context.establish(VERIFIED);
      return "verified";
    }
  }

  @Nested
  class Facts_from_input {

    private final List<InputContext<ReturnFact>> made = new CopyOnWriteArrayList<>();
    private final List<TurnId> turnsThen = new CopyOnWriteArrayList<>();
    private final List<List<ReturnFact>> knownThen = new CopyOnWriteArrayList<>();

    /** Holds the model, so that the agent stays busy. */
    private final CountDownLatch go = new CountDownLatch(1);

    private final ScriptedModel held =
        new ScriptedModel(context -> {
          hold(go);
          return Samples.answer("done");
        });

    @AfterEach
    void letGo() {
      go.countDown();
    }

    private TellHarness<String> harness(
        ScriptedModel scripted, BiConsumer<String, InputContext<ReturnFact>> fromInput) {
      return factory
          .harness(type.value())
          .input(String.class)
          .facts(ReturnFact.class, facts -> facts.fromInput(fromInput))
          .instructions("You take returns.")
          .inference(scripted, OPTIONS)
          .listener(turns.of(factory, type))
          .build();
    }

    private TellHarness<String> harness(BiConsumer<String, InputContext<ReturnFact>> fromInput) {
      return harness(new ScriptedModel(context -> Samples.answer("done")), fromInput);
    }

    private void recording(String input, InputContext<ReturnFact> context) {
      made.add(context);
      turnsThen.add(context.turn());
      knownThen.add(context.knowledge().all());
      if (input.startsWith("bad")) {
        throw new IllegalStateException("no facts in this");
      }
      context.establish(new ReasonGiven(input));
    }

    private void say(TellHarness<String> harness, String input) {
      int before = turns.heard.size();
      harness.tell(agent, input);
      turns.atLeast(before + 1);
    }

    /** A fact that is known, stored under a name that the family no longer has. */
    private void storeOneThatCannotBeRead() {
      var changes = new Changes<ReturnFact>(RecordFamily.facts(ReturnFact.class));
      changes.establish(ORDER);
      var facts =
          new Facts<>(
              new JdbcTemplate(Harnesses.dataSource()),
              Codecs.plain(type),
              RecordFamily.facts(ReturnFact.class));
      Harnesses.transactions()
          .executeWithoutResult(status ->
              facts.save(agent, Seq.of(1), TurnId.of(1), Optional.of(CallId.of("z")), changes));
      database()
          .sql(
              "UPDATE nessy_fact SET body = convert_to('{\"type\":\"gone\"}', 'UTF8') WHERE agent_id = ?")
          .param(agent.value())
          .update();
    }

    @Test
    void are_saved_with_the_event_that_starts_the_turn() {
      var harness = harness(this::recording);

      say(harness, "one");
      say(harness, "two");

      var started = events(harness, AgentEvent.TurnStarted.class);
      assertThat(started).hasSize(2);
      assertThat(turnsThen)
          .containsExactlyElementsOf(started.stream().map(AgentEvent.TurnStarted::turn).toList());
      assertThat(savedAt())
          .containsExactlyElementsOf(started.stream().map(event -> event.seq().value()).toList());
      assertThat(knownThen).containsExactly(List.of(), List.of(new ReasonGiven("one")));
      assertThat(known()).containsExactly(new ReasonGiven("one"), new ReasonGiven("two"));
      assertThat(
              database()
                  .sql(
                      "SELECT count(*) FROM nessy_fact WHERE agent_id = ? AND call_id IS NULL"
                          + " AND turn = established_at")
                  .param(agent.value())
                  .query(Integer.class)
                  .single())
          .isEqualTo(2);
    }

    @Test
    void are_not_made_while_the_agent_is_busy() {
      var harness = harness(held, this::recording);

      harness.tell(agent, "one");
      harness.tell(agent, "two");

      assertThat(made).hasSize(1);
      assertThat(known()).containsExactly(new ReasonGiven("one"));
      go.countDown();
      turns.atLeast(2);
      assertThat(made).hasSize(2);
      assertThat(known()).containsExactly(new ReasonGiven("one"), new ReasonGiven("two"));
    }

    @Test
    void can_clear_the_knowledge() {
      var afterClearing = new AtomicReference<List<ReturnFact>>();
      var harness =
          harness((input, context) -> {
            if (input.equals("one")) {
              context.establish(ORDER);
              context.establish(VERIFIED);
              context.refute(VERIFIED);
            } else {
              context.clearKnowledge();
              afterClearing.set(context.knowledge().all());
            }
          });

      say(harness, "one");
      assertThat(known()).containsExactly(ORDER);
      say(harness, "two");

      assertThat(afterClearing.get()).isEmpty();
      assertThat(known()).isEmpty();
    }

    @Test
    void can_clear_what_can_no_longer_be_read() {
      storeOneThatCannotBeRead();
      var harness =
          harness((input, context) -> {
            context.clearKnowledge();
            context.establish(VERIFIED);
          });

      say(harness, "one");

      assertThat(known()).containsExactly(VERIFIED);
    }

    @Test
    void are_refused_to_the_teller_when_what_is_known_cannot_be_read() {
      storeOneThatCannotBeRead();
      var harness = harness((input, context) -> context.establish(VERIFIED));

      assertThatThrownBy(() -> harness.tell(agent, "one"))
          .isInstanceOf(RecordFamily.UnreadableRecord.class);
      assertThat(events(harness)).isEmpty();
      assertThat(Harnesses.rowsWaiting(agent)).isZero();
      assertThat(rows()).isEqualTo(1);
    }

    @Test
    void are_neither_read_nor_saved_without_a_way_to_make_them() {
      storeOneThatCannotBeRead();
      var harness =
          factory
              .harness(type.value())
              .input(String.class)
              .facts(ReturnFact.class, Customizer.withDefaults())
              .instructions("You take returns.")
              .inference(new ScriptedModel(context -> Samples.answer("done")), OPTIONS)
              .listener(turns.of(factory, type))
              .build();

      say(harness, "one");

      assertThat(rows()).isEqualTo(1);
    }

    @Test
    void see_their_own_changes_while_they_are_made() {
      var seen = new CopyOnWriteArrayList<List<ReturnFact>>();
      var harness =
          harness((input, context) -> {
            if (input.equals("one")) {
              context.establish(ORDER);
              seen.add(context.knowledge().all());
            } else {
              context.refute(ORDER);
              seen.add(context.knowledge().all());
              context.establish(VERIFIED);
              seen.add(context.knowledge().all());
            }
          });

      say(harness, "one");
      say(harness, "two");

      assertThat(seen).containsExactly(List.of(ORDER), List.of(), List.of(VERIFIED));
      assertThat(known()).containsExactly(VERIFIED);
    }

    @Test
    void a_turn_whose_facts_cannot_be_saved_is_not_started() {
      var harness = harness((input, context) -> context.establish(VERIFIED));
      var constraint = "refuse_" + agent.value().toString().replace("-", "");
      database()
          .sql(
              "ALTER TABLE nessy_fact ADD CONSTRAINT "
                  + constraint
                  + " CHECK (agent_id <> '"
                  + agent.value()
                  + "') NOT VALID")
          .update();
      try {
        assertThatThrownBy(() -> harness.tell(agent, "one")).hasMessageContaining(constraint);
        assertThat(events(harness)).isEmpty();
        assertThat(Harnesses.rowsWaiting(agent)).isZero();
      } finally {
        database().sql("ALTER TABLE nessy_fact DROP CONSTRAINT " + constraint).update();
      }
    }

    @Test
    void a_database_error_behind_a_stuck_input_does_not_accept_what_was_not_saved() {
      var jdbc = new JdbcTemplate(Harnesses.dataSource());
      var harness =
          harness(
              held,
              (input, context) -> {
                if (input.equals("bad")) {
                  jdbc.execute("SELECT * FROM no_such_table");
                }
              });
      harness.tell(agent, "one");
      harness.tell(agent, "bad");
      go.countDown();
      turns.atLeast(1);
      await().atMost(LIMIT).until(() -> running(harness).state(agent) instanceof AgentState.Idle);
      int before = Harnesses.rowsWaiting(agent);

      assertThat(harness.tell(agent, "three")).isEqualTo(new TellOutcome.Accepted());

      assertThat(Harnesses.rowsWaiting(agent)).isEqualTo(before + 1);
    }

    @Test
    void take_no_more_changes_once_made() {
      var harness = harness(this::recording);
      say(harness, "one");
      var context = made.getFirst();

      assertThatThrownBy(() -> context.establish(VERIFIED))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> context.refute(VERIFIED)).isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(context::clearKnowledge).isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> context.establish(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void an_input_whose_facts_cannot_be_made_does_not_lose_the_one_told_behind_it() {
      var harness = harness(held, this::recording);

      assertThatThrownBy(() -> harness.tell(agent, "bad at once"))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("no facts in this");
      assertThat(events(harness)).isEmpty();
      assertThat(Harnesses.rowsWaiting(agent)).isZero();

      harness.tell(agent, "one");
      harness.tell(agent, "bad later");
      harness.tell(agent, "two");
      go.countDown();
      turns.atLeast(1);
      await().atMost(LIMIT).until(() -> made.size() >= 3);

      assertThat(Harnesses.rowsWaiting(agent)).isEqualTo(2);
      assertThat(harness.tell(agent, "three")).isEqualTo(new TellOutcome.Accepted());
      assertThat(Harnesses.rowsWaiting(agent)).isEqualTo(3);
      assertThat(known()).containsExactly(new ReasonGiven("one"));
    }
  }

  @Test
  void reading_the_knowledge_of_an_unknown_type_or_of_other_facts_is_refused() {
    harness(new Act(context -> "done"));
    var plain = Harnesses.freshType();
    factory
        .harness(plain.value())
        .input(String.class)
        .instructions("Hi.")
        .inference(model, OPTIONS)
        .build();
    var unknown = new AgentType("nobody-" + UUID.randomUUID());

    assertThatThrownBy(() -> factory.knowledge(unknown, agent, ReturnFact.class))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> factory.knowledge(type, agent, OtherFact.class))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> factory.knowledge(plain, agent, ReturnFact.class))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
