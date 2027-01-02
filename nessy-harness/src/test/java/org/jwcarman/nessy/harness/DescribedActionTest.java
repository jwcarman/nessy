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
import static org.jwcarman.nessy.harness.Harnesses.QUICK;
import static org.jwcarman.nessy.harness.Harnesses.callingThenAnswering;
import static org.jwcarman.nessy.harness.Harnesses.echo;
import static org.jwcarman.nessy.harness.Harnesses.running;
import static org.jwcarman.nessy.harness.Harnesses.tool;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.CallFailure;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.api.tool.ReplyOutcome;
import org.jwcarman.nessy.api.tool.ToolConfig;
import org.jwcarman.nessy.backend.event.ActionRequest;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.harness.Harnesses.Server;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.ToolResult;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/** The line a person reads before approving a call. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class DescribedActionTest {

  private static final Block.ToolCall PAY = pay("{\"to\":\"SECRET-payee\"}");

  private static final BiFunction<ToolDescriptor, JsonNode, String> SENDING =
      (tool, arguments) -> "Send money to " + arguments.get("to").asString();

  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final Turns turns = new Turns();
  private final List<Server> servers = new ArrayList<>();
  private final List<ApprovalRequest> inbox = new CopyOnWriteArrayList<>();
  private final List<TurnEvent> events = new CopyOnWriteArrayList<>();
  private final AtomicInteger paid = new AtomicInteger();
  private final CountDownLatch release = new CountDownLatch(1);
  private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
  private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

  /** Puts the request where a person will see it. */
  private final Approver person =
      request -> {
        inbox.add(request);
        return Awaited.deferred();
      };

  private ScriptedModel model;

  @AfterEach
  void close() {
    release.countDown();
    servers.forEach(Server::close);
    root.detachAppender(logged);
  }

  private static Block.ToolCall pay(String arguments) {
    return new Block.ToolCall("a", "pay", arguments);
  }

  private Server start(Timing timing) {
    var server = Harnesses.server(timing);
    servers.add(server);
    return server;
  }

  private Server start() {
    return start(QUICK);
  }

  private void stop(Server server) {
    servers.remove(server);
    server.close();
  }

  private TellHarness<String> bills(
      Server server,
      Block.ToolCall call,
      Approver approver,
      Customizer<ToolsConfig<Void>> settings) {
    model = new ScriptedModel(callingThenAnswering(call));
    var pay =
        tool(
            "pay",
            it -> {
              paid.incrementAndGet();
              return ToolResult.of(it, "paid");
            });
    return server
        .factory
        .harness(type.value())
        .input(String.class)
        .instructions("You pay bills.")
        .inference(model, OPTIONS)
        .tool(pay, approver, settings::customize)
        .listener((_, event) -> events.add(event))
        .whenTurnEnds(turns)
        .build();
  }

  private ApprovalRequest theRequest() {
    await().atMost(LIMIT).until(() -> !inbox.isEmpty());
    return inbox.getFirst();
  }

  /** The line given to the approver of a call that this describes. */
  private String lineOf(
      Block.ToolCall call, BiFunction<ToolDescriptor, JsonNode, String> description) {
    var harness = bills(start(), call, person, t -> t.describeAction(description));
    harness.tell(agent, "pay it");
    return theRequest().action();
  }

  private List<String> savedLines(TellHarness<String> harness) {
    return running(harness).events(agent).stream()
        .filter(AgentEvent.ActionsRequested.class::isInstance)
        .flatMap(event -> ((AgentEvent.ActionsRequested) event).actions().stream())
        .map(action -> ((ActionRequest.ToolCall) action).action())
        .toList();
  }

  private void listenToTheLog() {
    logged.start();
    root.addAppender(logged);
  }

  private static String everythingIn(ILoggingEvent event) {
    var causes =
        Stream.iterate(event.getThrowableProxy(), Objects::nonNull, IThrowableProxy::getCause)
            .map(IThrowableProxy::getMessage);
    return Stream.concat(Stream.of(event.getFormattedMessage()), causes)
        .map(String::valueOf)
        .reduce("", String::concat);
  }

  /** What every refused call looks like, to the model, the listeners and the approver. */
  private void assertRefused(Block.ToolCall call) {
    var results = turns.atLeast(1).getFirst().exchanges().getLast().results();
    assertThat(results).containsExactly(ToolResult.failed(call, "Nobody approved it."));
    assertThat(inbox).isEmpty();
    assertThat(paid).hasValue(0);
    assertThat(model.shown).hasSize(2);
    await()
        .atMost(LIMIT)
        .until(() -> events.stream().anyMatch(TurnEvent.TurnEnded.class::isInstance));
    assertThat(events).filteredOn(TurnEvent.ToolCallRequested.class::isInstance).hasSize(1);
    assertThat(events)
        .filteredOn(TurnEvent.ToolCallCompleted.class::isInstance)
        .singleElement()
        .satisfies(event -> assertThat(((TurnEvent.ToolCallCompleted) event).failed()).isTrue());
    assertThat(events).noneMatch(TurnEvent.ApprovalRequested.class::isInstance);
  }

  private void refusedWhenDescribedBy(
      Block.ToolCall call, BiFunction<ToolDescriptor, JsonNode, String> description) {
    var harness = bills(start(), call, person, t -> t.describeAction(description));

    harness.tell(agent, "pay it");

    assertRefused(call);
    assertThat(running(harness).events(agent))
        .filteredOn(AgentEvent.ToolFailed.class::isInstance)
        .extracting(event -> ((AgentEvent.ToolFailed) event).kind())
        .containsExactly(CallFailure.NOT_AUTHORISED);
    assertThat(savedLines(harness)).containsExactly("\nwhat this call would do could not be said");
  }

  @Test
  void an_approver_is_given_the_described_action() {
    assertThat(lineOf(PAY, SENDING)).isEqualTo("Send money to SECRET-payee");
  }

  @Test
  void work_lists_it_and_after_a_restart_too() {
    var server = start();
    var harness = bills(server, PAY, person, t -> t.describeAction(SENDING));

    harness.tell(agent, "pay it");
    theRequest();
    await().atMost(LIMIT).until(() -> !server.factory.work().waitingApprovals(type).isEmpty());

    assertThat(server.factory.work().waitingApprovals(type))
        .extracting(ApprovalRequest::action)
        .containsExactly("Send money to SECRET-payee");
    stop(server);
    var again = start();
    bills(again, PAY, person, t -> t.describeAction(SENDING));
    assertThat(again.factory.work().waitingApprovals(type))
        .extracting(ApprovalRequest::action)
        .containsExactly("Send money to SECRET-payee");
  }

  @Test
  void it_is_saved_when_the_call_is_asked_for_and_not_made_again() {
    var first = start();
    var described = new AtomicInteger();
    var harness =
        bills(
            first,
            PAY,
            person,
            t -> t.describeAction((_, _) -> "first " + described.incrementAndGet()));

    harness.tell(agent, "pay it");
    var request = theRequest();
    await().atMost(LIMIT).until(() -> !first.factory.work().waitingApprovals(type).isEmpty());
    stop(first);
    var second = start();
    var again = bills(second, PAY, person, t -> t.describeAction((_, _) -> "second"));

    assertThat(second.factory.work().waitingApprovals(type))
        .extracting(ApprovalRequest::action)
        .containsExactly("first 1");
    assertThat(
            second
                .factory
                .replies()
                .approve(type, agent, request.idempotencyKey(), ApprovalResult.approved()))
        .isEqualTo(new ReplyOutcome.Applied());
    turns.atLeast(1);
    assertThat(savedLines(again)).containsExactly("first 1");
    assertThat(described).hasValue(1);
  }

  @Test
  void without_one_it_is_the_tool_and_its_arguments() {
    var harness = bills(start(), pay("not\njson"), person, _ -> {});

    harness.tell(agent, "pay it");

    assertThat(theRequest().action()).isEqualTo("pay(not\njson)");
  }

  @Test
  void one_that_throws_refuses_the_call_and_asks_nobody() {
    listenToTheLog();

    refusedWhenDescribedBy(
        PAY,
        (_, arguments) -> {
          throw new IllegalStateException("cannot say " + arguments);
        });

    var said =
        List.copyOf(logged.list).stream()
            .filter(event -> event.getLevel().isGreaterOrEqual(Level.INFO))
            .map(DescribedActionTest::everythingIn)
            .toList();
    assertThat(said).isNotEmpty();
    assertThat(said).noneMatch(line -> line.contains("SECRET"));
    assertThat(said).anyMatch(line -> line.contains(IllegalStateException.class.getName()));
  }

  @Test
  void one_that_throws_an_error_refuses_the_call_too() {
    refusedWhenDescribedBy(
        PAY,
        (_, _) -> {
          throw new StackOverflowError();
        });
  }

  @Test
  void arguments_that_are_not_json_refuse_a_call_that_has_one() {
    refusedWhenDescribedBy(pay("{\"to\":"), (_, _) -> "Send money");
  }

  @Test
  void arguments_that_are_not_an_object_refuse_a_call_that_has_one() {
    refusedWhenDescribedBy(pay("[\"sam\"]"), (_, _) -> "Send money");
  }

  @Test
  void one_that_is_too_slow_refuses_the_call_and_the_model_is_not_asked_again() {
    var short_attempts =
        new Timing(
            Duration.ofSeconds(4),
            QUICK.approvalPatience(),
            QUICK.retryPauses(),
            QUICK.pollEvery());
    var harness =
        bills(
            start(short_attempts),
            PAY,
            person,
            t ->
                t.describeAction((_, _) -> {
                  pass(release);
                  return "too late";
                }));

    harness.tell(agent, "pay it");

    assertRefused(PAY);
  }

  private static void pass(CountDownLatch gate) {
    try {
      gate.await(LIMIT.toSeconds(), TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Test
  void one_that_gives_nothing_is_the_tools_name() {
    assertThat(lineOf(PAY, (_, _) -> null)).isEqualTo("pay");
  }

  @Test
  void one_that_gives_only_space_is_the_tools_name() {
    assertThat(lineOf(PAY, (_, _) -> " \n\u00a0\t")).isEqualTo("pay");
  }

  @Test
  void one_with_half_a_character_is_still_saved() {
    assertThat(lineOf(PAY, (_, _) -> "half \ud83d")).startsWith("half ");
    assertThat(model.shown).hasSize(1);
  }

  @Test
  void it_is_one_line_and_cut() {
    var line = lineOf(PAY, (_, _) -> "Send\r\n\n   money " + "x".repeat(2000));

    assertThat(line).startsWith("Send money xxx").hasSize(ToolConfig.LINE_CAP);
  }

  @Test
  void a_description_for_a_source_is_told_which_tool() {
    var server = start();
    var calls =
        new ScriptedModel(
            callingThenAnswering(
                new Block.ToolCall("a", "read", "{}"), new Block.ToolCall("b", "write", "{}")));
    var harness =
        server
            .factory
            .harness(type.value())
            .input(String.class)
            .instructions("You keep files.")
            .inference(calls, OPTIONS)
            .toolSource(
                () -> List.of(echo("read"), echo("write")),
                person,
                t -> t.describeAction((tool, _) -> "Use " + tool.description()))
            .build();

    harness.tell(agent, "go");

    await().atMost(LIMIT).until(() -> inbox.size() == 2);
    assertThat(inbox)
        .extracting(ApprovalRequest::action)
        .containsExactlyInAnyOrder("Use Does read", "Use Does write");
  }

  record Question(String order) {}

  @Test
  void a_call_to_a_subagent_can_be_described() {
    var server = start();
    var child =
        server
            .factory
            .harness(Harnesses.freshType().value())
            .input(Question.class)
            .instructions("You check for fraud.")
            .inference(new ScriptedModel(_ -> Samples.answer("fine")), OPTIONS)
            .answer(String.class)
            .subagent("check_fraud", "Checks.")
            .build();
    var harness =
        server
            .factory
            .harness(type.value())
            .input(String.class)
            .instructions("You handle returns.")
            .inference(
                new ScriptedModel(
                    callingThenAnswering(
                        new Block.ToolCall("f", "check_fraud", "{\"order\":\"A1\"}"))),
                OPTIONS)
            .tool(
                child,
                person,
                t ->
                    t.describeAction((tool, arguments) ->
                        tool.name() + " on order " + arguments.get("order").asString()))
            .build();

    harness.tell(agent, "go");

    assertThat(theRequest().action()).isEqualTo("check_fraud on order A1");
  }
}
