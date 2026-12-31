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
import static org.jwcarman.nessy.harness.Harnesses.QUICK;
import static org.jwcarman.nessy.harness.Harnesses.tool;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.backend.effect.AgentEffect;
import org.jwcarman.nessy.backend.event.ActionRequest;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.harness.Harnesses.Server;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.InferenceResult.Failure.Kind;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

/** An agent used as a tool of another agent. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class SubagentTest {

  record Check(String order) {}

  record Verdict(boolean fraud, String why) {}

  private static final Approver YES = _ -> Awaited.ready(ApprovalResult.approvedBy("rules"));
  private static final String VERDICT = "{\"fraud\":true,\"why\":\"stolen card\"}";
  private static final Block.ToolCall ASK_A1 =
      new Block.ToolCall("f", "check_fraud", "{\"order\":\"A1\"}");

  private final AgentType childType = Harnesses.freshType();
  private final AgentType parentType = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final List<Server> servers = new ArrayList<>();
  private final List<CountDownLatch> gates = new ArrayList<>();
  private final AtomicInteger lookups = new AtomicInteger();
  private final AtomicInteger childCalls = new AtomicInteger();
  private final List<ApprovalRequest> inbox = new CopyOnWriteArrayList<>();
  private final Turns childTurns = new Turns();

  private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
  private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

  @AfterEach
  void close() {
    gates.forEach(CountDownLatch::countDown);
    servers.forEach(Server::close);
    root.detachAppender(logged);
  }

  private Server start() {
    return start(QUICK);
  }

  private Server start(Timing timing) {
    var server = Harnesses.server(timing);
    servers.add(server);
    return server;
  }

  private void stop(Server server) {
    servers.remove(server);
    server.close();
  }

  private void listenToTheLog() {
    logged.start();
    root.addAppender(logged);
  }

  private List<String> loggedAt(Level level) {
    return List.copyOf(logged.list).stream()
        .filter(event -> event.getLevel().isGreaterOrEqual(level))
        .map(ILoggingEvent::getFormattedMessage)
        .toList();
  }

  private CountDownLatch gate() {
    var gate = new CountDownLatch(1);
    gates.add(gate);
    return gate;
  }

  private static void pass(CountDownLatch gate) {
    try {
      gate.await(LIMIT.toSeconds(), TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** A subagent that looks something up once a person says it may, and then gives a verdict. */
  private static InferenceResult lookingUp(InferenceContext context) {
    return context.activeTurn().exchanges().isEmpty()
        ? Samples.calls(new Block.ToolCall("l", "look_up", "{}"))
        : Samples.answer(VERDICT);
  }

  private AskHarness<Check, Verdict> fraud(
      Server server, Function<InferenceContext, InferenceResult> script) {
    var lookUp =
        tool(
            "look_up",
            call -> {
              lookups.incrementAndGet();
              return ToolResult.of(call, "card reported stolen");
            });
    Approver person =
        request -> {
          inbox.add(request);
          return Awaited.deferred();
        };
    return server.factory.createAsk(
        childType,
        Check.class,
        Verdict.class,
        config ->
            config
                .instructions("You check for fraud.")
                .inference(
                    new ScriptedModel(context -> {
                      childCalls.incrementAndGet();
                      return script.apply(context);
                    }),
                    OPTIONS)
                .tools(lookUp, person)
                .whenTurnEnds(childTurns));
  }

  /** Calls its tools and then says what the first of them said. */
  private static ScriptedModel relaying(Block.ToolCall... calls) {
    return new ScriptedModel(context ->
        context.activeTurn().exchanges().isEmpty()
            ? Samples.calls(calls)
            : Samples.answer(
                context.activeTurn().exchanges().getLast().results().getFirst().text()));
  }

  private AskHarness<String, String> parent(
      Server server, ScriptedModel model, AskHarness<?, ?> child, Approver approver) {
    return server.factory.createAsk(
        parentType,
        String.class,
        String.class,
        config ->
            config
                .instructions("You handle returns.")
                .inference(model, OPTIONS)
                .subagent("check_fraud", "Checks an order for fraud.", child, approver));
  }

  private AskHarness<String, String> parent(
      Server server, ScriptedModel model, AskHarness<?, ?> child) {
    return parent(server, model, child, YES);
  }

  private static List<ToolResult> resultsShown(ScriptedModel model) {
    assertThat(model.shown).hasSize(2);
    return model.shown.get(1).activeTurn().exchanges().getLast().results();
  }

  private static <O> AskOutcome<O> outcomeOf(PendingAnswer<O> pending) {
    try {
      return pending.await(LIMIT).orElseThrow();
    } catch (InterruptedException e) {
      throw new AssertionError(e);
    }
  }

  private static <O> O answerOf(PendingAnswer<O> pending) {
    return ((AskOutcome.Answered<O>) outcomeOf(pending)).value();
  }

  private void approveLookUp(Server server) {
    await().atMost(LIMIT).until(() -> !inbox.isEmpty());
    var request = inbox.getFirst();
    server
        .factory
        .replies()
        .approve(
            childType,
            request.agentId(),
            request.idempotencyKey(),
            ApprovalResult.approvedBy("dana"));
  }

  private int openCalls() {
    return JdbcClient.create(Harnesses.anotherDataSource())
        .sql("SELECT count(*) FROM nessy_subagent_call WHERE agent_type = ?")
        .param(parentType.value())
        .query(Integer.class)
        .single();
  }

  private String answerId() {
    return JdbcClient.create(Harnesses.anotherDataSource())
        .sql("SELECT answer_id FROM nessy_subagent_call WHERE agent_type = ?")
        .param(parentType.value())
        .query(String.class)
        .single();
  }

  private static RunningTellHarness<String> running(AskHarness<String, String> harness) {
    return ((RunningAskHarness<String, String>) harness).agents();
  }

  private List<AgentEvent> history(AskHarness<String, String> harness) {
    return running(harness).events(agent);
  }

  @Test
  void the_answer_of_another_agent_is_the_result_of_the_call() {
    var server = start();
    var model = relaying(ASK_A1);
    var harness = parent(server, model, fraud(server, SubagentTest::lookingUp));

    var pending = harness.ask(agent, "A1");
    approveLookUp(server);

    assertThat(answerOf(pending)).isEqualTo(VERDICT);
    assertThat(resultsShown(model)).containsExactly(ToolResult.of(ASK_A1, VERDICT));
    assertThat(lookups).hasValue(1);
    await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);
    assertThat(openCalls()).isZero();
  }

  @Test
  void a_told_agent_can_have_one_too() {
    var server = start();
    var turns = new Turns();
    var child = fraud(server, _ -> Samples.answer(VERDICT));
    var model = relaying(ASK_A1);
    var harness =
        server.factory.create(
            parentType,
            String.class,
            config ->
                config
                    .instructions("You handle returns.")
                    .inference(model, OPTIONS)
                    .subagent("check_fraud", "Checks an order for fraud.", child, YES)
                    .whenTurnEnds(turns));

    harness.tell(agent, "A1");
    var turn = turns.atLeast(1).getFirst();

    assertThat(turn.exchanges().getLast().results())
        .containsExactly(ToolResult.of(ASK_A1, VERDICT));
    assertThat(turn.result()).contains(new Turn.Result.Answered(Samples.answer(VERDICT).content()));
    assertThat(openCalls()).isZero();
  }

  @Test
  void the_model_is_shown_the_input_of_the_subagent() {
    var server = start();
    var model = relaying(ASK_A1);
    var harness = parent(server, model, fraud(server, _ -> Samples.answer(VERDICT)));

    answerOf(harness.ask(agent, "A1"));

    var descriptor = model.shown.getFirst().tools().getFirst();
    assertThat(descriptor.name()).isEqualTo("check_fraud");
    assertThat(descriptor.description()).isEqualTo("Checks an order for fraud.");
    assertThat(descriptor.arguments()).isEqualTo(JsonShape.of(Check.class).schema());
    assertThat(descriptor.arguments().toString()).contains("order");
  }

  @Test
  void an_agent_asked_with_text_can_be_one() {
    var server = start();
    var childModel = new ScriptedModel(_ -> Samples.answer("looks fine"));
    var child =
        server.factory.createAsk(
            childType,
            String.class,
            String.class,
            config -> config.instructions("You check.").inference(childModel, OPTIONS));
    var call = new Block.ToolCall("f", "check_fraud", "{\"value\":\"A1\"}");
    var model = relaying(call);
    var harness = parent(server, model, child);

    assertThat(answerOf(harness.ask(agent, "go"))).isEqualTo("looks fine");
    assertThat(childModel.shown).hasSize(1);
    assertThat(childModel.shown.getFirst().activeTurn().input())
        .containsExactly(new Block.Text("A1"));
  }

  @Test
  void everything_restarts_while_the_subagent_waits_for_a_person() {
    var first = start();
    var model = relaying(ASK_A1);
    var id = parent(first, model, fraud(first, SubagentTest::lookingUp)).ask(agent, "A1").id();
    await().atMost(LIMIT).until(() -> !inbox.isEmpty() && openCalls() == 1);
    stop(first);

    var second = start();
    var harness = parent(second, model, fraud(second, SubagentTest::lookingUp));
    approveLookUp(second);

    assertThat(answerOf(harness.answer(id))).isEqualTo(VERDICT);
    assertThat(lookups).hasValue(1);
    assertThat(childCalls).hasValue(2);
    assertThat(model.shown).hasSize(2);
    assertThat(openCalls()).isZero();
  }

  @Test
  void a_call_that_is_tried_again_asks_once() {
    var server = start();
    var secondAttempt = gate();
    var child =
        fraud(
            server,
            _ -> {
              pass(secondAttempt);
              return Samples.answer(VERDICT);
            });
    var model = relaying(ASK_A1);
    var harness = parent(server, model, child);
    var attempts = new AtomicInteger();
    running(harness).subagentCalls().afterBegin =
        () -> {
          if (attempts.incrementAndGet() == 1) {
            throw new IllegalStateException("the server went away");
          }
          secondAttempt.countDown();
        };

    var pending = harness.ask(agent, "A1");

    assertThat(answerOf(pending)).isEqualTo(VERDICT);
    assertThat(attempts).hasValue(2);
    await().atMost(LIMIT).until(() -> !childTurns.heard.isEmpty());
    assertThat(childCalls).hasValue(1);
  }

  @Test
  void an_answer_that_is_there_before_the_call_is_put_aside_still_finishes_it() {
    var server = start();
    var model = relaying(ASK_A1);
    var harness = parent(server, model, fraud(server, _ -> Samples.answer(VERDICT)));
    running(harness).subagentCalls().afterBegin =
        () -> await().atMost(LIMIT).until(() -> openCalls() == 0);

    var pending = harness.ask(agent, "A1");

    assertThat(answerOf(pending)).isEqualTo(VERDICT);
    await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);
    assertThat(history(harness)).noneMatch(AgentEvent.ToolDeferred.class::isInstance);
  }

  @Test
  void an_attempt_that_comes_after_the_call_was_finished_asks_nothing() {
    var server = start();
    var model = relaying(ASK_A1);
    var harness = parent(server, model, fraud(server, _ -> Samples.answer(VERDICT)));
    answerOf(harness.ask(agent, "A1"));
    var request =
        history(harness).stream()
            .filter(AgentEvent.ActionsRequested.class::isInstance)
            .map(AgentEvent.ActionsRequested.class::cast)
            .findFirst()
            .orElseThrow();
    var action = (ActionRequest.ToolCall) request.actions().getFirst();
    var asks = new AtomicInteger();

    running(harness)
        .subagentCalls()
        .begin(
            agent,
            new AgentEffect.CallTool(
                request.turn(), request.seq(), action.id(), action.name(), action.idempotencyKey()),
            AgentId.random().value().toString(),
            () -> {
              asks.incrementAndGet();
              return "nobody";
            });

    assertThat(asks).hasValue(0);
    assertThat(childCalls).hasValue(1);
    assertThat(openCalls()).isZero();
  }

  @Test
  void two_servers_that_both_listen_finish_a_call_once() {
    var one = start();
    var two = start();
    var model = relaying(ASK_A1);
    var first = parent(one, model, fraud(one, SubagentTest::lookingUp));
    var second = parent(two, model, fraud(two, SubagentTest::lookingUp));

    var pending = first.ask(agent, "A1");
    await()
        .atMost(LIMIT)
        .until(() ->
            running(first).subagentCalls().listening() == 1
                && running(second).subagentCalls().listening() == 1);
    approveLookUp(one);

    assertThat(answerOf(pending)).isEqualTo(VERDICT);
    await()
        .atMost(LIMIT)
        .until(() ->
            running(first).subagentCalls().listening() == 0
                && running(second).subagentCalls().listening() == 0);
    assertThat(history(first).stream().filter(AgentEvent.ToolSucceeded.class::isInstance))
        .hasSize(1);
    assertThat(openCalls()).isZero();
  }

  @Test
  void each_call_gets_an_agent_of_its_own() {
    var server = start();
    var child =
        fraud(
            server,
            context ->
                Samples.answer(
                    "{\"fraud\":false,\"why\":\""
                        + ((Block.Text) context.activeTurn().input().getFirst())
                            .text()
                            .replaceAll("[^A-Z0-9]", "")
                        + "\"}"));
    var one = new Block.ToolCall("a", "check_fraud", "{\"order\":\"A1\"}");
    var two = new Block.ToolCall("b", "check_fraud", "{\"order\":\"B2\"}");
    var model = relaying(one, two);
    var harness = parent(server, model, child);

    answerOf(harness.ask(agent, "both"));

    var results = resultsShown(model);
    assertThat(results).hasSize(2);
    assertThat(results).noneMatch(ToolResult::failed);
    assertThat(results.getFirst().text()).contains("A1");
    assertThat(results.getLast().text()).contains("B2");
    childTurns.atLeast(2);
    assertThat(childTurns.agents).hasSize(2).doesNotHaveDuplicates().doesNotContain(agent);
  }

  @Test
  void a_refusal_is_a_failed_call() {
    var server = start();
    var model = relaying(ASK_A1);
    var harness = parent(server, model, fraud(server, _ -> Samples.refusal()));

    answerOf(harness.ask(agent, "A1"));

    assertThat(resultsShown(model))
        .containsExactly(ToolResult.failed(ASK_A1, "The other agent's model declined."));
  }

  @Test
  void a_failure_of_the_subagent_is_a_failed_call() {
    var server = start();
    var model = relaying(ASK_A1);
    var harness = parent(server, model, fraud(server, _ -> Samples.failure(Kind.PERMANENT)));

    answerOf(harness.ask(agent, "A1"));

    assertThat(resultsShown(model))
        .containsExactly(ToolResult.failed(ASK_A1, "The other agent failed: the vendor is down"));
  }

  @Test
  void an_answer_that_does_not_fit_is_a_failed_call() {
    var server = start();
    var model = relaying(ASK_A1);
    var harness = parent(server, model, fraud(server, _ -> Samples.answer("not json")));

    answerOf(harness.ask(agent, "A1"));

    var results = resultsShown(model);
    assertThat(results).hasSize(1).allMatch(ToolResult::failed);
    assertThat(results.getFirst().text()).startsWith("The other agent failed: ");
  }

  @Test
  void an_answer_that_ran_out_is_a_failed_call() {
    var server = start();
    var model = relaying(ASK_A1);
    var harness = parent(server, model, fraud(server, SubagentTest::lookingUp));
    var pending = harness.ask(agent, "A1");
    await().atMost(LIMIT).until(() -> !inbox.isEmpty() && openCalls() == 1);

    var changed =
        JdbcClient.create(Harnesses.anotherDataSource())
            .sql(
                """
                UPDATE substrate_mailbox SET expires_at = now() - interval '1 second'
                WHERE key LIKE ?
                """)
            .param("%" + answerId())
            .update();
    assertThat(changed).isEqualTo(1);
    // Whoever listens hears of it when it next looks.
    stop(server);
    var second = start();
    var again = parent(second, model, fraud(second, SubagentTest::lookingUp));

    answerOf(again.answer(pending.id()));
    assertThat(resultsShown(model))
        .containsExactly(ToolResult.failed(ASK_A1, "The other agent gave no answer in time."));
    assertThat(openCalls()).isZero();
  }

  @Test
  void an_answer_that_cannot_be_read_is_a_failed_call_that_is_logged_once() {
    listenToTheLog();
    var server = start();
    var model = relaying(ASK_A1);
    var harness = parent(server, model, fraud(server, SubagentTest::lookingUp));
    var pending = harness.ask(agent, "A1");
    await().atMost(LIMIT).until(() -> !inbox.isEmpty() && openCalls() == 1);

    server
        .mailboxes
        .connect("nessy-answer/" + childType.value() + "/" + answerId(), String.class)
        .deliver("secret nonsense");

    answerOf(pending);
    assertThat(resultsShown(model))
        .containsExactly(
            ToolResult.failed(ASK_A1, "The other agent failed: its answer could not be read"));
    assertThat(loggedAt(Level.ERROR)).hasSize(1);
    assertThat(loggedAt(Level.INFO)).noneMatch(line -> line.contains("secret"));
  }

  @Test
  void a_call_that_is_never_answered_is_given_up_on() {
    var hurried =
        new Timing(QUICK.attempt(), Duration.ofSeconds(2), QUICK.retryPauses(), QUICK.pollEvery());
    var server = start(hurried);
    var never = gate();
    var child =
        fraud(
            server,
            _ -> {
              pass(never);
              return Samples.answer(VERDICT);
            });
    var model = relaying(ASK_A1);
    var harness = parent(server, model, child);

    answerOf(harness.ask(agent, "A1"));

    assertThat(resultsShown(model))
        .containsExactly(ToolResult.failed(ASK_A1, "The other agent gave no answer in time."));
    assertThat(openCalls()).isZero();
  }

  @Test
  void a_waiting_call_whose_task_cannot_be_read_is_still_given_up_on() {
    var hurried =
        new Timing(QUICK.attempt(), Duration.ofSeconds(3), QUICK.retryPauses(), QUICK.pollEvery());
    var server = start(hurried);
    var never = gate();
    var child =
        fraud(
            server,
            _ -> {
              pass(never);
              return Samples.answer(VERDICT);
            });
    var one = new Block.ToolCall("a", "check_fraud", "{\"order\":\"A1\"}");
    var two = new Block.ToolCall("b", "check_fraud", "{\"order\":\"B2\"}");
    var model = relaying(one, two);
    var harness = parent(server, model, child);
    var pending = harness.ask(agent, "both");
    var jdbc = JdbcClient.create(Harnesses.anotherDataSource());
    var waiting = "instance_id = ? AND status = 'AWAITING_REPLY'";
    await()
        .atMost(LIMIT)
        .until(() ->
            jdbc.sql("SELECT count(*) FROM pawl_task WHERE " + waiting)
                    .param(agent.value().toString())
                    .query(Integer.class)
                    .single()
                == 2);

    jdbc.sql("UPDATE pawl_task SET body = ? WHERE " + waiting)
        .params(new byte[] {1, 2, 3}, agent.value().toString())
        .update();

    answerOf(pending);
    assertThat(resultsShown(model))
        .containsExactly(
            ToolResult.failed(one, "The other agent gave no answer in time."),
            ToolResult.failed(two, "The other agent gave no answer in time."));
    assertThat(openCalls()).isZero();
  }

  @Test
  void arguments_that_do_not_fit_are_a_failed_call() {
    var server = start();
    var call = new Block.ToolCall("f", "check_fraud", "{\"nope\":1}");
    var model = relaying(call);
    var harness = parent(server, model, fraud(server, _ -> Samples.answer(VERDICT)));

    answerOf(harness.ask(agent, "A1"));

    var results = resultsShown(model);
    assertThat(results).hasSize(1).allMatch(ToolResult::failed);
    assertThat(results.getFirst().text()).startsWith("The arguments did not fit: ");
    assertThat(childCalls).hasValue(0);
    assertThat(openCalls()).isZero();
  }

  @Test
  void its_approver_is_asked_first() {
    var server = start();
    var model = relaying(ASK_A1);
    var harness =
        parent(
            server,
            model,
            fraud(server, _ -> Samples.answer(VERDICT)),
            _ -> Awaited.ready(ApprovalResult.deniedBy("not this one", "rules")));

    answerOf(harness.ask(agent, "A1"));

    var results = resultsShown(model);
    assertThat(results).hasSize(1).allMatch(ToolResult::failed);
    assertThat(childCalls).hasValue(0);
    assertThat(openCalls()).isZero();
  }

  @Test
  void an_agent_of_another_factory_is_refused() {
    var other = start();
    var child = fraud(other, _ -> Samples.answer(VERDICT));
    var server = start();
    var model = relaying(ASK_A1);

    assertThatThrownBy(() -> parent(server, model, child))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("check_fraud");
  }

  @Test
  void an_agent_that_no_factory_made_is_refused() {
    var server = start();
    var model = relaying(ASK_A1);
    AskHarness<Check, Verdict> foreign =
        new AskHarness<>() {
          @Override
          public PendingAnswer<Verdict> ask(AgentId agentId, Check input) {
            throw new UnsupportedOperationException();
          }

          @Override
          public PendingAnswer<Verdict> answer(String id) {
            throw new UnsupportedOperationException();
          }
        };

    assertThatThrownBy(() -> parent(server, model, foreign))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("check_fraud");
  }

  @Test
  void closing_while_a_call_is_open_says_nothing_is_wrong() {
    var server = start();
    var harness = parent(server, relaying(ASK_A1), fraud(server, SubagentTest::lookingUp));
    harness.ask(agent, "A1");
    var calls = running(harness).subagentCalls();
    await().atMost(LIMIT).until(() -> !inbox.isEmpty() && calls.listening() == 1);
    listenToTheLog();

    stop(server);

    assertThat(calls.listening()).isZero();
    assertThat(loggedAt(Level.WARN)).isEmpty();
  }

  @Test
  void a_quick_answer_does_not_warn_of_work_done_twice() {
    listenToTheLog();
    var server = start();
    var harness = parent(server, relaying(ASK_A1), fraud(server, _ -> Samples.answer(VERDICT)));
    running(harness).subagentCalls().afterBegin =
        () -> await().atMost(LIMIT).until(() -> openCalls() == 0);

    answerOf(harness.ask(agent, "A1"));
    stop(server);

    assertThat(loggedAt(Level.WARN)).isEmpty();
  }

  @Test
  void a_close_that_is_interrupted_still_stops_the_listeners() {
    var server = start();
    var harness = parent(server, relaying(ASK_A1), fraud(server, SubagentTest::lookingUp));
    harness.ask(agent, "A1");
    var calls = running(harness).subagentCalls();
    await().atMost(LIMIT).until(() -> !inbox.isEmpty() && calls.listening() == 1);

    Thread.currentThread().interrupt();
    calls.close();
    assertThat(Thread.interrupted()).isTrue();

    await().atMost(Duration.ofSeconds(5)).until(() -> calls.listening() == 0);
  }

  @Test
  void an_attempt_that_is_overtaken_by_giving_up_does_not_ask_again() throws Exception {
    var hurried =
        new Timing(QUICK.attempt(), Duration.ofSeconds(4), QUICK.retryPauses(), QUICK.pollEvery());
    var server = start(hurried);
    var never = gate();
    var child =
        fraud(
            server,
            _ -> {
              pass(never);
              return Samples.answer(VERDICT);
            });
    var harness = parent(server, relaying(ASK_A1), child);
    var calls = running(harness).subagentCalls();
    harness.ask(agent, "A1");
    await().atMost(LIMIT).until(() -> awaitingReply() == 1);
    var request =
        history(harness).stream()
            .filter(AgentEvent.ActionsRequested.class::isInstance)
            .map(AgentEvent.ActionsRequested.class::cast)
            .findFirst()
            .orElseThrow();
    var action = (ActionRequest.ToolCall) request.actions().getFirst();
    var effect =
        new AgentEffect.CallTool(
            request.turn(), request.seq(), action.id(), action.name(), action.idempotencyKey());
    var asks = new AtomicInteger();
    var late =
        new Thread(() ->
            calls.begin(
                agent,
                effect,
                AgentId.random().value().toString(),
                () -> {
                  asks.incrementAndGet();
                  return "nobody";
                }));

    // Giving up has removed the row and is held before its commit. The late attempt still finds the
    // call open, and waits for the row.
    try (var connection = Harnesses.anotherDataSource().getConnection()) {
      connection.setAutoCommit(false);
      try (var row =
          connection.prepareStatement(
              "SELECT 1 FROM pawl_instance WHERE instance_id = ? FOR UPDATE")) {
        row.setString(1, agent.value().toString());
        row.executeQuery();
      }
      await().atMost(LIMIT).until(() -> waitingForALock("%UPDATE pawl_instance%") == 1);
      late.start();
      await().atMost(LIMIT).until(() -> waitingForALock("INSERT INTO nessy_subagent_call%") == 1);
      connection.rollback();
    }
    late.join();

    assertThat(asks).hasValue(0);
  }

  private int awaitingReply() {
    return JdbcClient.create(Harnesses.anotherDataSource())
        .sql("SELECT count(*) FROM pawl_task WHERE instance_id = ? AND status = 'AWAITING_REPLY'")
        .param(agent.value().toString())
        .query(Integer.class)
        .single();
  }

  private static int waitingForALock(String statement) {
    return JdbcClient.create(Harnesses.anotherDataSource())
        .sql(
            "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE ?")
        .param(statement)
        .query(Integer.class)
        .single();
  }

  @Test
  void a_question_that_cannot_be_asked_is_not_called_late() {
    var server = start();
    var child =
        server.factory.createAsk(
            childType,
            String.class,
            String.class,
            config ->
                config
                    .instructions("You check.")
                    .inference(new ScriptedModel(_ -> Samples.answer("fine")), OPTIONS)
                    .inputRenderer(input -> {
                      throw new IllegalArgumentException("no order named");
                    }));
    var model = relaying(new Block.ToolCall("f", "check_fraud", "{\"value\":\"A1\"}"));
    var harness = parent(server, model, child);

    answerOf(harness.ask(agent, "go"));

    var results = resultsShown(model);
    assertThat(results).hasSize(1).allMatch(ToolResult::failed);
    assertThat(results.getFirst().text()).isEqualTo("The other agent could not be asked.");
  }

  @Test
  void a_call_left_over_from_a_finished_turn_is_forgotten() {
    var server = start();
    var model = relaying(ASK_A1);
    var harness = parent(server, model, fraud(server, SubagentTest::lookingUp));
    var pending = harness.ask(agent, "A1");
    await().atMost(LIMIT).until(() -> !inbox.isEmpty() && openCalls() == 1);
    var jdbc = JdbcClient.create(Harnesses.anotherDataSource());
    var row =
        jdbc.sql("SELECT * FROM nessy_subagent_call WHERE agent_type = ?")
            .param(parentType.value())
            .query()
            .singleRow();
    approveLookUp(server);
    answerOf(pending);
    await().atMost(LIMIT).until(() -> openCalls() == 0);

    // As if giving up on the call had not seen it.
    jdbc.sql("INSERT INTO nessy_subagent_call VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")
        .params(List.copyOf(row.values()))
        .update();
    await().atMost(LIMIT).until(() -> openCalls() == 0);
    assertThat(history(harness).stream().filter(AgentEvent.ToolSucceeded.class::isInstance))
        .hasSize(1);
  }

  @Test
  void an_answer_that_is_not_taken_is_given_again() {
    var server = start();
    var model = relaying(ASK_A1);
    var harness = parent(server, model, fraud(server, SubagentTest::lookingUp));
    var pending = harness.ask(agent, "A1");
    await().atMost(LIMIT).until(() -> !inbox.isEmpty() && openCalls() == 1);
    var jdbc = JdbcClient.create(Harnesses.anotherDataSource());
    await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 1);
    var elsewhere = "elsewhere-" + agent.value();
    var move = "UPDATE pawl_task SET instance_id = ? WHERE instance_id = ?";
    // Out of reach, so that Pawl says nobody is waiting.
    jdbc.sql(move).params(elsewhere, agent.value().toString()).update();
    int before = contentsOf(jdbc);

    approveLookUp(server);
    childTurns.atLeast(1);
    await()
        .during(Duration.ofSeconds(2))
        .atMost(LIMIT)
        .until(() -> openCalls() == 1 && contentsOf(jdbc) == before);
    jdbc.sql(move).params(agent.value().toString(), elsewhere).update();

    assertThat(answerOf(pending)).isEqualTo(VERDICT);
    assertThat(openCalls()).isZero();
  }

  private int contentsOf(JdbcClient jdbc) {
    return jdbc.sql("SELECT count(*) FROM nessy_content WHERE agent_id = ?")
        .param(agent.value())
        .query(Integer.class)
        .single();
  }

  @Test
  void unreadable_calls_end_after_the_subagents_are_gone() {
    var hurried =
        new Timing(QUICK.attempt(), Duration.ofSeconds(5), QUICK.retryPauses(), QUICK.pollEvery());
    var first = start(hurried);
    var one = new Block.ToolCall("a", "check_fraud", "{\"order\":\"A1\"}");
    var two = new Block.ToolCall("b", "check_fraud", "{\"order\":\"B2\"}");
    var model = relaying(one, two);
    var id = parent(first, model, fraud(first, SubagentTest::lookingUp)).ask(agent, "both").id();
    await().atMost(LIMIT).until(() -> openCalls() == 2 && inbox.size() == 2);
    stop(first);
    JdbcClient.create(Harnesses.anotherDataSource())
        .sql("UPDATE pawl_task SET body = ? WHERE instance_id = ?")
        .params(new byte[] {1, 2, 3}, agent.value().toString())
        .update();

    var second = start(hurried);
    var harness =
        second.factory.createAsk(
            parentType,
            String.class,
            String.class,
            config -> config.instructions("You handle returns.").inference(model, OPTIONS));

    answerOf(harness.answer(id));
  }

  @Test
  void an_agent_that_was_asked_is_not_said_to_be_unasked() {
    var server = start();
    var never = gate();
    var child =
        fraud(
            server,
            _ -> {
              pass(never);
              return Samples.answer(VERDICT);
            });
    var model = relaying(ASK_A1);
    var harness = parent(server, model, child);
    running(harness).subagentCalls().afterBegin =
        () -> {
          await().atMost(LIMIT).until(() -> childCalls.get() == 1);
          throw new IllegalStateException("the database went away");
        };

    answerOf(harness.ask(agent, "A1"));

    var results = resultsShown(model);
    assertThat(results).hasSize(1).allMatch(ToolResult::failed);
    assertThat(childCalls).hasValue(1);
    assertThat(results.getFirst().text()).isNotEqualTo("The other agent could not be asked.");
  }
}
