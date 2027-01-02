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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.call;
import static org.jwcarman.nessy.harness.Harnesses.running;
import static org.jwcarman.nessy.harness.Harnesses.tool;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.harness.Harnesses.Server;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.InferenceResult.Failure.Kind;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.tool.annotation.ToolMethod;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class LoggingTest {

  private final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
  private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
  private final HarnessFactory factory = Harnesses.factory();
  private final Turns turns = new Turns();

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface HeldFact {
    @JsonTypeName("said")
    record Said(String word) implements HeldFact {}

    @JsonTypeName("scanned")
    record Scanned(String word, int[] pages) implements HeldFact {}
  }

  /** Keeps a secret word the first time, and then one that cannot be kept. */
  public static final class Keeping {
    private final AtomicInteger calls = new AtomicInteger();

    @ToolMethod("Keeps it")
    public String act(ToolContext<HeldFact> context) {
      context.establish(
          calls.incrementAndGet() == 1
              ? new HeldFact.Said("SECRET-fact")
              : new HeldFact.Scanned("SECRET-fact", new int[] {1}));
      return "done";
    }
  }

  @BeforeEach
  void listen() {
    logged.start();
    root.addAppender(logged);
  }

  @AfterEach
  void close() {
    root.detachAppender(logged);
    factory.close();
  }

  private static String everythingIn(ILoggingEvent event) {
    var causes =
        Stream.iterate(event.getThrowableProxy(), cause -> cause != null, IThrowableProxy::getCause)
            .map(IThrowableProxy::getMessage);
    return Stream.concat(Stream.of(event.getFormattedMessage()), causes)
        .map(String::valueOf)
        .reduce("", String::concat);
  }

  @Test
  void holds_no_reason_argument_content_or_result_at_info_or_above() {
    var asked = new AtomicBoolean();
    var model =
        new ScriptedModel(context -> {
          var input = context.activeTurn().input().toString();
          if (input.contains("refuse")) {
            return new InferenceResult.Refusal("SECRET-refusal", Samples.USAGE);
          }
          if (input.contains("fail")) {
            return new InferenceResult.Failure(Kind.PERMANENT, "SECRET-failure", Samples.USAGE);
          }
          if (context.activeTurn().exchanges().isEmpty()) {
            asked.set(true);
            return Samples.calls(
                new Block.ToolCall("a", "pay", "{\"n\":\"SECRET-argument\"}"),
                call("b", "read"),
                call("c", "look"));
          }
          return Samples.answer("SECRET-answer");
        });
    var listened = Harnesses.freshType();
    var harness =
        factory
            .harness(listened.value())
            .input(String.class)
            .instructions("You pay bills.")
            .inference(model, OPTIONS)
            .listener(turns.of(factory, listened))
            .tool(
                tool("pay", it -> ToolResult.of(it, "SECRET-result")),
                request -> Awaited.ready(ApprovalResult.denied("SECRET-reason")))
            .tool(
                tool("read", it -> ToolResult.failed(it, "SECRET-said-failed")),
                request -> Awaited.ready(ApprovalResult.approved()))
            .tool(
                tool(
                    "look",
                    it -> {
                      throw new IllegalStateException("SECRET-thrown");
                    }),
                request -> Awaited.ready(ApprovalResult.approved()))
            .build();
    var agent = AgentId.random();

    harness.tell(agent, "SECRET-input");
    harness.tell(agent, "refuse SECRET-input");
    harness.tell(agent, "fail SECRET-input");
    turns.atLeast(3);
    await().atMost(LIMIT).until(() -> running(harness).waiting(agent).isEmpty());

    assertThat(asked).isTrue();
    List<ILoggingEvent> loud =
        List.copyOf(logged.list).stream()
            .filter(event -> event.getLevel().isGreaterOrEqual(Level.INFO))
            .toList();
    assertThat(loud).isNotEmpty();
    assertThat(loud)
        .extracting(LoggingTest::everythingIn)
        .noneMatch(line -> line.contains("SECRET"));
  }

  /** Pawl's log is written of what Nessy hands it, so it is listened to as well. */
  private List<String> saidAnywhereWhile(Runnable work) {
    var heard = new ListAppender<ILoggingEvent>();
    heard.start();
    root.addAppender(heard);
    try {
      work.run();
    } finally {
      root.detachAppender(heard);
    }
    return List.copyOf(heard.list).stream()
        .filter(event -> event.getLevel().isGreaterOrEqual(Level.INFO))
        .map(LoggingTest::everythingIn)
        .toList();
  }

  @Test
  void does_not_quote_what_a_tool_or_an_approver_threw() {
    var model =
        new ScriptedModel(context ->
            context.activeTurn().exchanges().isEmpty()
                ? Samples.calls(call("a", "look"), call("b", "pay"))
                : Samples.answer("done"));
    var listened = Harnesses.freshType();
    var harness =
        factory
            .harness(listened.value())
            .input(String.class)
            .instructions("You pay bills.")
            .inference(model, OPTIONS)
            .listener(turns.of(factory, listened))
            .tool(
                tool(
                    "look",
                    it -> {
                      throw new IllegalStateException("SECRET-argument");
                    }),
                request -> Awaited.ready(ApprovalResult.approved()))
            .tool(
                tool("pay", it -> ToolResult.of(it, "paid")),
                request -> {
                  throw new IllegalStateException("SECRET-argument");
                })
            .build();

    var said =
        saidAnywhereWhile(() -> {
          harness.tell(AgentId.random(), "pay it");
          turns.atLeast(1);
        });

    assertThat(said).isNotEmpty();
    assertThat(said).noneMatch(line -> line.contains("SECRET"));
  }

  @Test
  void says_at_debug_why_a_tool_and_an_approver_failed() {
    var level = root.getLevel();
    root.setLevel(Level.DEBUG);
    try {
      var model =
          new ScriptedModel(context ->
              context.activeTurn().exchanges().isEmpty()
                  ? Samples.calls(call("a", "look"), call("b", "pay"))
                  : Samples.answer("done"));
      var listened = Harnesses.freshType();
      var harness =
          factory
              .harness(listened.value())
              .input(String.class)
              .instructions("You pay bills.")
              .inference(model, OPTIONS)
              .listener(turns.of(factory, listened))
              .tool(
                  tool(
                      "look",
                      it -> {
                        throw new IllegalStateException("the disk is full");
                      }),
                  request -> Awaited.ready(ApprovalResult.approved()))
              .tool(
                  tool("pay", it -> ToolResult.of(it, "paid")),
                  request -> {
                    throw new IllegalStateException("the policy is gone");
                  })
              .build();

      harness.tell(AgentId.random(), "pay it");
      turns.atLeast(1);

      assertThat(List.copyOf(logged.list))
          .filteredOn(event -> event.getFormattedMessage().endsWith("an attempt failed"))
          .extracting(LoggingTest::everythingIn)
          .anyMatch(line -> line.contains("the disk is full"))
          .anyMatch(line -> line.contains("the policy is gone"));
    } finally {
      root.setLevel(level);
    }
  }

  @Test
  void does_not_quote_an_input_that_cannot_be_rendered() {
    var broken = new AtomicBoolean();
    var go = new CountDownLatch(1);
    var model =
        new ScriptedModel(context -> {
          try {
            go.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return Samples.answer("done");
        });
    var refused = new AtomicInteger();
    var listened = Harnesses.freshType();
    var harness =
        factory
            .harness(listened.value())
            .input(
                String.class,
                input -> {
                  if (broken.get()) {
                    refused.incrementAndGet();
                    throw new IllegalStateException("cannot render " + input);
                  }
                  return List.of(new Block.Text(input));
                })
            .instructions("You pay bills.")
            .inference(model, OPTIONS)
            .listener(turns.of(factory, listened))
            .build();
    var agent = AgentId.random();

    var said =
        saidAnywhereWhile(() -> {
          harness.tell(agent, "one");
          harness.tell(agent, "SECRET-input");
          broken.set(true);
          go.countDown();
          await().atMost(LIMIT).until(() -> refused.get() >= 2);
        });

    assertThat(said).isNotEmpty();
    assertThat(said).noneMatch(line -> line.contains("SECRET"));
  }

  @Test
  void does_not_quote_a_fact() {
    var tool = new Keeping();
    var model = new ScriptedModel(Harnesses.callingThenAnswering(call("a", "act")));
    var listened = Harnesses.freshType();
    var harness =
        factory
            .harness(listened.value())
            .input(String.class)
            .facts(HeldFact.class, Customizer.withDefaults())
            .instructions("You keep things.")
            .inference(model, OPTIONS)
            .listener(turns.of(factory, listened))
            .toolMethods(tool, Approver.allow())
            .build();
    var agent = AgentId.random();
    var database = JdbcClient.create(Harnesses.dataSource());

    var said =
        saidAnywhereWhile(() -> {
          harness.tell(agent, "established");
          turns.atLeast(1);
          harness.tell(agent, "refused");
          turns.atLeast(2);
          var changed =
              database
                  .sql("UPDATE nessy_fact SET body = ? WHERE agent_id = ?")
                  .params(
                      "{\"word\":\"SECRET-fact\",\"SECRET-more\":1}".getBytes(UTF_8), agent.value())
                  .update();
          assertThat(changed).isEqualTo(1);
          harness.tell(agent, "unreadable");
          turns.atLeast(3);
        });

    assertThat(tool.calls).hasValue(2);
    assertThat(said).anyMatch(line -> line.contains("was not run"));
    assertThat(said).noneMatch(line -> line.contains("SECRET"));
  }

  /** A fact that is known, stored under a name that the family no longer has. */
  private static void storeOneThatCannotBeRead(AgentType type, AgentId agent) {
    JdbcClient.create(Harnesses.dataSource())
        .sql(
            """
            INSERT INTO nessy_fact (id, agent_type, agent_id, body, turn, established_at)
            VALUES (?, ?, ?, ?, 1, 1)
            """)
        .params(
            Ids.next(),
            type.value(),
            agent.value(),
            "{\"type\":\"gone\",\"word\":\"SECRET-fact\"}".getBytes(UTF_8))
        .update();
  }

  @Test
  void names_the_fact_that_cannot_be_read_when_it_gives_up_on_the_model() {
    var type = Harnesses.freshType();
    var agent = AgentId.random();
    var harness =
        factory
            .harness(type.value())
            .input(String.class)
            .facts(
                HeldFact.class,
                facts -> facts.shownAs(KnowledgeRenderer.eachFact(Object::toString)))
            .instructions("You keep things.")
            .inference(new ScriptedModel(context -> Samples.answer("done")), OPTIONS)
            .listener(turns.of(factory, type))
            .build();
    storeOneThatCannotBeRead(type, agent);

    var said =
        saidAnywhereWhile(() -> {
          harness.tell(agent, "one");
          turns.atLeast(1);
        });

    assertThat(said)
        .anyMatch(line ->
            line.contains("The model gave no answer.")
                && line.contains("a stored HeldFact could not be read"));
    assertThat(said).noneMatch(line -> line.contains("SECRET"));
  }

  @Test
  void names_the_fact_that_cannot_be_read_when_it_gives_up_on_an_approval() {
    var type = Harnesses.freshType();
    var agent = AgentId.random();
    var harness =
        factory
            .harness(type.value())
            .input(String.class)
            .facts(HeldFact.class, Customizer.withDefaults())
            .instructions("You pay bills.")
            .inference(new ScriptedModel(Harnesses.callingThenAnswering(call("a", "pay"))), OPTIONS)
            .listener(turns.of(factory, type))
            .enricher((request, context) -> {})
            .tool(tool("pay", it -> ToolResult.of(it, "paid")), Approver.allow())
            .build();
    storeOneThatCannotBeRead(type, agent);

    var said =
        saidAnywhereWhile(() -> {
          harness.tell(agent, "pay it");
          turns.atLeast(1);
        });

    assertThat(said)
        .anyMatch(line ->
            line.contains("gave up asking about a call to pay")
                && line.contains("a stored HeldFact could not be read"));
    assertThat(said).noneMatch(line -> line.contains("SECRET"));
  }

  @Test
  void names_only_the_kind_of_failure_when_it_gives_up_on_an_approval_for_another_cause() {
    var listened = Harnesses.freshType();
    var harness =
        factory
            .harness(listened.value())
            .input(String.class)
            .instructions("You pay bills.")
            .inference(new ScriptedModel(Harnesses.callingThenAnswering(call("a", "pay"))), OPTIONS)
            .listener(turns.of(factory, listened))
            .tool(
                tool("pay", it -> ToolResult.of(it, "paid")),
                request -> {
                  throw new IllegalStateException("SECRET-argument");
                })
            .build();

    var said =
        saidAnywhereWhile(() -> {
          harness.tell(AgentId.random(), "pay it");
          turns.atLeast(1);
        });

    assertThat(said)
        .anyMatch(line ->
            line.contains("gave up asking about a call to pay")
                && line.contains(IllegalStateException.class.getName()));
    assertThat(said).noneMatch(line -> line.contains("SECRET"));
  }

  record Order(String number) {}

  /** The warnings about an outcome that is still to be delivered. */
  private static List<String> warningsAboutOutcomes(ListAppender<ILoggingEvent> heard) {
    return List.copyOf(heard.list).stream()
        .filter(event -> event.getLevel() == Level.WARN)
        .filter(event -> event.getLoggerName().endsWith("OutcomeDelivery"))
        .map(LoggingTest::everythingIn)
        .toList();
  }

  private static Subagent checker(Server server, AgentType type, ScriptedModel model) {
    return server
        .factory
        .harness(type.value())
        .input(Order.class)
        .instructions("You check.")
        .inference(model, OPTIONS)
        .answer(String.class)
        .subagent("check", "Checks.")
        .build();
  }

  private static void delegating(Server server, AgentType type, Subagent child, AgentId agent) {
    server
        .factory
        .harness(type.value())
        .input(String.class)
        .instructions("You delegate.")
        .inference(
            new ScriptedModel(
                Harnesses.callingThenAnswering(
                    new Block.ToolCall("a", "check", "{\"number\":\"SECRET\"}"))),
            OPTIONS)
        .tool(child, Approver.allow())
        .build()
        .tell(agent, "SECRET-input");
  }

  private static int openCalls(AgentType parent) {
    return JdbcClient.create(Harnesses.anotherDataSource())
        .sql("SELECT count(*) FROM nessy_subagent_call WHERE agent_type = ?")
        .param(parent.value())
        .query(Integer.class)
        .single();
  }

  @Test
  void says_that_an_outcome_waits_for_a_server_that_has_the_parent() {
    var childType = Harnesses.freshType();
    var parentType = Harnesses.freshType();
    var agent = AgentId.random();
    var go = new CountDownLatch(1);
    var slow =
        new ScriptedModel(context -> {
          pass(go);
          return Samples.answer("SECRET-answer");
        });
    try (var first = Harnesses.server()) {
      delegating(first, parentType, checker(first, childType, slow), agent);
      await().atMost(LIMIT).until(() -> openCalls(parentType) == 1);
      go.countDown();
    }
    // Nothing is delivered by a closed factory, so the second server finds the outcome owed.
    try (var second = Harnesses.server()) {
      checker(second, childType, new ScriptedModel(context -> Samples.answer("SECRET-answer")));

      await().atMost(LIMIT).until(() -> !warningsAboutOutcomes(logged).isEmpty());
    }

    assertThat(warningsAboutOutcomes(logged))
        .isNotEmpty()
        .allMatch(line ->
            line.contains("this server does not have the parent")
                && line.contains(childType.value())
                && line.contains(parentType.value())
                && !line.contains(agent.value().toString())
                && !line.contains("SECRET"));
  }

  @Test
  void says_that_an_outcome_was_not_taken() {
    var childType = Harnesses.freshType();
    var parentType = Harnesses.freshType();
    var agent = AgentId.random();
    var go = new CountDownLatch(1);
    var slow =
        new ScriptedModel(context -> {
          pass(go);
          return Samples.answer("SECRET-answer");
        });
    try (var server = Harnesses.server()) {
      delegating(server, parentType, checker(server, childType, slow), agent);
      await().atMost(LIMIT).until(() -> openCalls(parentType) == 1);
      // The call now names a task that nobody has, so the parent cannot be given its outcome.
      var changed =
          JdbcClient.create(Harnesses.anotherDataSource())
              .sql("UPDATE nessy_subagent_call SET task_id = ? WHERE agent_type = ?")
              .params(UUID.randomUUID(), parentType.value())
              .update();
      assertThat(changed).isEqualTo(1);

      go.countDown();

      await().atMost(LIMIT).until(() -> !warningsAboutOutcomes(logged).isEmpty());
    }

    assertThat(warningsAboutOutcomes(logged))
        .isNotEmpty()
        .allMatch(line ->
            line.contains("the outcome was not taken")
                && line.contains(childType.value())
                && line.contains(parentType.value())
                && !line.contains(agent.value().toString())
                && !line.contains("SECRET"));
  }

  /** Harnesses never make one without the subagent, so this one is made by hand. */
  @Test
  void says_that_an_outcome_waits_for_a_server_that_has_the_subagent() {
    var childType = Harnesses.freshType();
    var parentType = Harnesses.freshType();
    var agent = AgentId.random();
    var turn = new TurnId(1);
    var database = new JdbcTemplate(Harnesses.dataSource());
    var owed = new Owed(database, Codecs.plain(childType));
    owed.add(
        agent, turn, Ids.next(), new CallRecipient(parentType.value(), UUID.randomUUID()).stored());
    var delivery =
        new OutcomeDelivery(
            childType,
            owed,
            new Contents(database, Codecs.plain(childType), Harnesses.transactions()),
            id -> List.of(),
            OutcomeDelivery.nowhere(childType));

    assertThatThrownBy(() -> delivery.accept(agent, turn))
        .isInstanceOf(IllegalStateException.class);

    assertThat(warningsAboutOutcomes(logged))
        .singleElement()
        .asString()
        .contains("this server does not have the subagent", childType.value(), parentType.value())
        .doesNotContain(agent.value().toString());
    assertThat(owed.find(agent, turn)).isPresent();
  }

  private static void pass(CountDownLatch gate) {
    try {
      gate.await(LIMIT.toSeconds(), TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
