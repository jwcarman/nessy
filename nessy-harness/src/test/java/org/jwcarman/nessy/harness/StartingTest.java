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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.QUICK;
import static org.jwcarman.nessy.harness.Harnesses.running;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.Narrated;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.api.tool.ReplyOutcome;
import org.jwcarman.nessy.harness.Harnesses.Server;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolResult;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Nothing is taken up until the factory is started. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class StartingTest {

  /** Long enough for a factory that was at work to have been seen at it. */
  private static final Duration QUIET = Duration.ofMillis(500);

  record Check(String order) {}

  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final List<AutoCloseable> opened = new ArrayList<>();
  private final List<ApprovalRequest> inbox = new CopyOnWriteArrayList<>();
  private final Turns turns = new Turns();
  private final ScriptedModel model = new ScriptedModel(_ -> Samples.answer("fine"));

  @AfterEach
  void close() throws Exception {
    for (var each : opened) {
      each.close();
    }
  }

  private HarnessFactory unstarted() {
    var factory =
        HarnessFactory.of(
            Harnesses.dataSource(), Harnesses.transactions().getTransactionManager(), QUICK);
    opened.add(factory);
    return factory;
  }

  private Server opened(Server server) {
    opened.add(server);
    return server;
  }

  private TellHarness<String> clerk(HarnessFactory factory, AgentType of) {
    return factory.create(
        of,
        String.class,
        config -> config.instructions("You answer.").inference(model, OPTIONS).whenTurnEnds(turns));
  }

  private Approver askingAPerson() {
    return request -> {
      inbox.add(request);
      return Awaited.deferred();
    };
  }

  @Test
  void nothing_is_done_before_the_start_and_what_was_told_is_done_after_it() {
    List<Narrated> heard = new CopyOnWriteArrayList<>();
    var factory = unstarted();
    var harness =
        factory.create(
            type,
            String.class,
            config ->
                config
                    .instructions("You answer.")
                    .inference(model, OPTIONS)
                    .listener(heard::add)
                    .whenTurnEnds(turns));

    harness.tell(agent, "one");

    await()
        .during(QUIET)
        .atMost(LIMIT)
        .until(() -> model.shown.isEmpty() && heard.isEmpty() && turns.heard.isEmpty());

    factory.start();

    turns.atLeast(1);
    assertThat(model.shown).hasSize(1);
    await().atMost(LIMIT).until(() -> !heard.isEmpty());
  }

  @Test
  void a_question_asked_before_the_start_is_answered_after_it() throws InterruptedException {
    var server = opened(Harnesses.unstartedServer());
    var harness =
        server.factory.createAsk(
            type,
            String.class,
            String.class,
            config -> config.instructions("You answer.").inference(model, OPTIONS));

    var pending = harness.ask(agent, "one");

    assertThat(pending.await(Duration.ofMillis(300))).isEmpty();
    assertThat(model.shown).isEmpty();

    server.factory.start();

    assertThat(pending.await(LIMIT)).containsInstanceOf(AskOutcome.Answered.class);
  }

  @Test
  void an_approval_given_before_the_start_is_used_after_it() {
    var paid = new AtomicInteger();
    var payer = new ScriptedModel(Harnesses.callingThenAnswering(Harnesses.call("a", "pay")));
    var pay =
        Harnesses.tool(
            "pay",
            call -> {
              paid.incrementAndGet();
              return ToolResult.of(call, "paid");
            });
    var first = unstarted();
    first.start();
    first
        .create(
            type,
            String.class,
            config ->
                config
                    .instructions("You pay bills.")
                    .inference(payer, OPTIONS)
                    .tools(pay, askingAPerson()))
        .tell(agent, "pay it");
    await().atMost(LIMIT).until(() -> !inbox.isEmpty());
    first.close();

    var second = unstarted();
    second.create(
        type,
        String.class,
        config ->
            config
                .instructions("You pay bills.")
                .inference(payer, OPTIONS)
                .tools(pay, askingAPerson())
                .whenTurnEnds(turns));

    assertThat(
            second
                .replies()
                .approve(type, agent, inbox.getFirst().idempotencyKey(), ApprovalResult.approved()))
        .isEqualTo(new ReplyOutcome.Applied());
    await().during(QUIET).atMost(LIMIT).until(() -> paid.get() == 0);

    second.start();

    turns.atLeast(1);
    assertThat(paid).hasValue(1);
  }

  @Test
  void a_subagents_answer_is_not_taken_up_before_the_start() {
    var childType = Harnesses.freshType();
    var childTurns = new Turns();
    var first = opened(Harnesses.server());
    parent(first, child(first, childType, childTurns)).tell(agent, "one");
    await().atMost(LIMIT).until(() -> !inbox.isEmpty());
    first.close();
    var between = opened(Harnesses.server());
    child(between, childType, childTurns);
    var request = inbox.getFirst();
    between
        .factory
        .replies()
        .approve(childType, request.agentId(), request.idempotencyKey(), ApprovalResult.approved());
    childTurns.atLeast(1);
    between.close();

    var second = opened(Harnesses.unstartedServer());
    var harness = running(parent(second, child(second, childType, childTurns)));
    var before = harness.events(agent);
    assertThat(openCalls()).isEqualTo(1);

    await()
        .during(QUIET)
        .atMost(Duration.ofSeconds(2))
        .until(() -> openCalls() == 1 && harness.events(agent).equals(before));

    second.factory.start();

    turns.atLeast(1);
    assertThat(openCalls()).isZero();
  }

  private int openCalls() {
    return JdbcClient.create(Harnesses.dataSource())
        .sql("SELECT count(*) FROM nessy_subagent_call WHERE agent_type = ?")
        .param(type.value())
        .query(Integer.class)
        .single();
  }

  private AskHarness<Check, String> child(Server server, AgentType childType, Turns childTurns) {
    return server.factory.createAsk(
        childType,
        Check.class,
        String.class,
        config ->
            config
                .instructions("You check.")
                .inference(
                    new ScriptedModel(
                        Harnesses.callingThenAnswering(Harnesses.call("l", "look_up"))),
                    OPTIONS)
                .tools(Harnesses.echo("look_up"), askingAPerson())
                .whenTurnEnds(childTurns));
  }

  private TellHarness<String> parent(Server server, AskHarness<Check, String> child) {
    return server.factory.create(
        type,
        String.class,
        config ->
            config
                .instructions("You handle returns.")
                .inference(
                    new ScriptedModel(
                        Harnesses.callingThenAnswering(
                            new Block.ToolCall("f", "check", "{\"order\":\"A1\"}"))),
                    OPTIONS)
                .subagent("check", "Checks an order.", child, Approver.allow())
                .whenTurnEnds(turns));
  }

  @Test
  void an_answer_that_is_already_there_is_heard_before_the_start() throws InterruptedException {
    var first = opened(Harnesses.server());
    var asked = answering(first).ask(agent, "one");
    assertThat(asked.await(LIMIT)).containsInstanceOf(AskOutcome.Answered.class);
    first.close();

    var second = opened(Harnesses.unstartedServer());
    List<AskOutcome<String>> heard = new CopyOnWriteArrayList<>();

    answering(second).answer(asked.id()).whenAnswered(heard::add);

    await().atMost(LIMIT).until(() -> !heard.isEmpty());
    assertThat(heard).singleElement().isInstanceOf(AskOutcome.Answered.class);
  }

  private AskHarness<String, String> answering(Server server) {
    return server.factory.createAsk(
        type,
        String.class,
        String.class,
        config -> config.instructions("You answer.").inference(model, OPTIONS));
  }

  @Test
  void a_harness_made_after_the_start_works_at_once() {
    var factory = unstarted();
    factory.start();

    for (int made = 1; made <= 50; made++) {
      clerk(factory, Harnesses.freshType()).tell(agent, "one");

      turns.atLeast(made);
    }
    assertThat(model.shown).hasSize(50);
  }

  @Test
  void starting_again_does_nothing() {
    var factory = unstarted();
    var harness = clerk(factory, type);
    factory.start();
    factory.start();

    harness.tell(agent, "one");

    turns.atLeast(1);
    assertThat(model.shown).hasSize(1);
  }

  @Test
  void a_closed_factory_cannot_be_started() {
    var factory = unstarted();
    factory.close();

    assertThatThrownBy(factory::start)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("closed");
  }

  @Test
  void a_factory_that_was_never_started_closes_at_once() {
    var factory = unstarted();
    clerk(factory, type).tell(agent, "one");

    assertTimeoutPreemptively(Duration.ofSeconds(5), factory::close);

    assertThat(model.shown).isEmpty();
  }
}
