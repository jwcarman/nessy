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
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import java.util.concurrent.CountDownLatch;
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
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.InferenceResult.Failure.Kind;
import org.jwcarman.varve.ToolResult;
import org.slf4j.LoggerFactory;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class LoggingTest {

  private final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
  private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
  private final TellHarnessFactory factory = Harnesses.factory();
  private final Turns turns = new Turns();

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
    var harness =
        factory.create(
            Harnesses.freshType(),
            String.class,
            config ->
                config
                    .instructions("You pay bills.")
                    .inference(model, OPTIONS)
                    .whenTurnEnds(turns)
                    .tools(
                        tool("pay", it -> ToolResult.of(it, "SECRET-result")),
                        request -> Awaited.ready(ApprovalResult.denied("SECRET-reason")))
                    .tools(
                        tool("read", it -> ToolResult.failed(it, "SECRET-said-failed")),
                        request -> Awaited.ready(ApprovalResult.approved()))
                    .tools(
                        tool(
                            "look",
                            it -> {
                              throw new IllegalStateException("SECRET-thrown");
                            }),
                        request -> Awaited.ready(ApprovalResult.approved())));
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
    var harness =
        factory.create(
            Harnesses.freshType(),
            String.class,
            config ->
                config
                    .instructions("You pay bills.")
                    .inference(model, OPTIONS)
                    .whenTurnEnds(turns)
                    .tools(
                        tool(
                            "look",
                            it -> {
                              throw new IllegalStateException("SECRET-argument");
                            }),
                        request -> Awaited.ready(ApprovalResult.approved()))
                    .tools(
                        tool("pay", it -> ToolResult.of(it, "paid")),
                        request -> {
                          throw new IllegalStateException("SECRET-argument");
                        }));

    var said =
        saidAnywhereWhile(() -> {
          harness.tell(AgentId.random(), "pay it");
          turns.atLeast(1);
        });

    assertThat(said).isNotEmpty();
    assertThat(said).noneMatch(line -> line.contains("SECRET"));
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
    var harness =
        factory.create(
            Harnesses.freshType(),
            String.class,
            config ->
                config
                    .instructions("You pay bills.")
                    .inference(model, OPTIONS)
                    .whenTurnEnds(turns)
                    .inputRenderer(input -> {
                      if (broken.get()) {
                        refused.incrementAndGet();
                        throw new IllegalStateException("cannot render " + input);
                      }
                      return List.of(new Block.Text(input));
                    }));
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
}
