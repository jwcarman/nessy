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

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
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
import org.jwcarman.nessy.api.Narration;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.harness.Harnesses.Server;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.ToolResult;
import org.springframework.jdbc.core.simple.JdbcClient;

/** An agent that asks an agent that asks an agent, every answer typed. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class NestedSubagentTest {

  record Return(String order) {}

  record Decision(boolean refund) {}

  record Quote(int cents) {}

  record Verdict(boolean fraud) {}

  private final AgentType desk = Harnesses.freshType();
  private final AgentType quotes = Harnesses.freshType();
  private final AgentType fraud = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final List<Server> servers = new ArrayList<>();
  private final List<Narrated> heard = new CopyOnWriteArrayList<>();
  private final List<ApprovalRequest> inbox = new CopyOnWriteArrayList<>();
  private final List<AskOutcome<Decision>> told = new CopyOnWriteArrayList<>();
  private final AtomicInteger lookups = new AtomicInteger();
  private final AtomicInteger modelCalls = new AtomicInteger();

  @AfterEach
  void close() {
    servers.forEach(Server::close);
  }

  private Server start() {
    var server = Harnesses.server();
    servers.add(server);
    return server;
  }

  private ScriptedModel callingThen(String tool, String arguments, String answer) {
    return new ScriptedModel(context -> next(context, tool, arguments, answer));
  }

  private InferenceResult next(
      InferenceContext context, String tool, String arguments, String answer) {
    modelCalls.incrementAndGet();
    return context.activeTurn().exchanges().isEmpty()
        ? Samples.calls(new Block.ToolCall("c", tool, arguments))
        : Samples.answer(answer);
  }

  private AskHarness<Return, Decision> desk(Server server) {
    var lookUp =
        Harnesses.tool(
            "look_up",
            call -> {
              lookups.incrementAndGet();
              return ToolResult.of(call, "clean");
            });
    Approver person =
        request -> {
          inbox.add(request);
          return Awaited.deferred();
        };
    var innermost =
        server
            .factory
            .harness(fraud.value())
            .input(Return.class)
            .instructions("You check for fraud.")
            .inference(callingThen("look_up", "{}", "{\"fraud\":false}"), OPTIONS)
            .tools(lookUp, person)
            .listener(heard::add)
            .answer(Verdict.class)
            .subagent("check_fraud", "Checks.")
            .build();
    var middle =
        server
            .factory
            .harness(quotes.value())
            .input(Return.class)
            .instructions("You quote.")
            .inference(
                callingThen("check_fraud", "{\"order\":\"A1\"}", "{\"cents\":1250}"), OPTIONS)
            .tools(innermost, Approver.allow())
            .listener(heard::add)
            .answer(Quote.class)
            .subagent("get_quote", "Quotes.")
            .build();
    return server.factory.createAsk(
        desk,
        Return.class,
        Decision.class,
        config ->
            config
                .instructions("You decide.")
                .inference(
                    callingThen("get_quote", "{\"order\":\"A1\"}", "{\"refund\":true}"), OPTIONS)
                .tools(middle, Approver.allow())
                .listener(heard::add));
  }

  private static int rows(String table, AgentType type) {
    return JdbcClient.create(Harnesses.anotherDataSource())
        .sql("SELECT count(*) FROM " + table + " WHERE agent_type = ?")
        .param(type.value())
        .query(Integer.class)
        .single();
  }

  @Test
  void an_answer_comes_up_through_two_agents_though_everything_restarts_on_the_way()
      throws InterruptedException {
    var first = start();
    var id = desk(first).ask(agent, new Return("A1")).id();
    await()
        .atMost(LIMIT)
        .until(() ->
            !inbox.isEmpty()
                && rows("nessy_subagent_call", desk) == 1
                && rows("nessy_subagent_call", quotes) == 1);
    servers.remove(first);
    first.close();

    var second = start();
    var harness = desk(second);
    harness.answer(id).whenAnswered(told::add);
    var request = inbox.getFirst();
    second
        .factory
        .replies()
        .approve(
            fraud, request.agentId(), request.idempotencyKey(), ApprovalResult.approvedBy("dana"));

    Optional<AskOutcome<Decision>> outcome = harness.answer(id).await(LIMIT);

    assertThat(outcome)
        .hasValueSatisfying(it ->
            assertThat(it)
                .isInstanceOfSatisfying(
                    AskOutcome.Answered.class,
                    answered -> assertThat(answered.value()).isEqualTo(new Decision(true))));
    await().atMost(LIMIT).until(() -> told.size() == 1);
    assertThat(told).isEqualTo(List.of(outcome.orElseThrow()));
    assertThat(lookups).hasValue(1);
    assertThat(modelCalls).hasValue(6);
    for (var type : List.of(desk, quotes, fraud)) {
      assertThat(rows("nessy_subagent_call", type)).isZero();
      assertThat(rows("nessy_asked", type)).isZero();
      assertThat(rows("nessy_backlog", type)).isZero();
      assertThat(rows("nessy_owed", type)).isZero();
    }
    await()
        .atMost(LIMIT)
        .until(() ->
            heard.stream().filter(one -> one.event() instanceof Narration.Answered).count() == 3);
    var numbers =
        heard.stream()
            .filter(one -> one.position().isPresent())
            .map(one -> one.agentType() + "/" + one.position().orElseThrow().seq())
            .toList();
    assertThat(numbers).isNotEmpty().doesNotHaveDuplicates();
  }
}
