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
import static org.jwcarman.nessy.harness.Harnesses.ask;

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
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.harness.Harnesses.Outcomes;
import org.jwcarman.nessy.harness.Harnesses.Ref;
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

  private record Heard(AgentId agentId, TurnEvent event) {}

  private final AgentType desk = Harnesses.freshType();
  private final AgentType quotes = Harnesses.freshType();
  private final AgentType fraud = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final List<Server> servers = new ArrayList<>();
  private final List<Heard> heard = new CopyOnWriteArrayList<>();
  private final List<ApprovalRequest> inbox = new CopyOnWriteArrayList<>();
  private final Outcomes<Decision> told = new Outcomes<>();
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

  private AskHarness<Return, Decision, Ref> desk(Server server) {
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
            .tool(lookUp, person)
            .listener((id, event) -> heard.add(new Heard(id, event)))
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
            .tool(innermost, Approver.allow())
            .listener((id, event) -> heard.add(new Heard(id, event)))
            .answer(Quote.class)
            .subagent("get_quote", "Quotes.")
            .build();
    return server
        .factory
        .harness(desk.value())
        .input(Return.class)
        .instructions("You decide.")
        .inference(callingThen("get_quote", "{\"order\":\"A1\"}", "{\"refund\":true}"), OPTIONS)
        .tool(middle, Approver.allow())
        .listener((id, event) -> heard.add(new Heard(id, event)))
        .answer(Decision.class)
        .deliver(Ref.class, told)
        .build();
  }

  private static int rows(String table, AgentType type) {
    return JdbcClient.create(Harnesses.anotherDataSource())
        .sql("SELECT count(*) FROM " + table + " WHERE agent_type = ?")
        .param(type.value())
        .query(Integer.class)
        .single();
  }

  @Test
  void a_parents_listener_hears_the_path_its_subagent_took_and_not_its_own() {
    var server = start();
    var child =
        server
            .factory
            .harness(fraud.value())
            .input(Return.class)
            .instructions("You check for fraud.")
            .inference(callingThen("look_up", "{}", "{\"fraud\":false}"), OPTIONS)
            .tool(Harnesses.tool("look_up", call -> ToolResult.of(call, "clean")), Approver.allow())
            .answer(Verdict.class)
            .subagent("check_fraud", "Checks.")
            .build();
    server
        .factory
        .harness(desk.value())
        .input(String.class)
        .instructions("You decide.")
        .inference(callingThen("check_fraud", "{\"order\":\"A1\"}", "done"), OPTIONS)
        .tool(child, Approver.allow())
        .listener((id, event) -> heard.add(new Heard(id, event)))
        .build()
        .tell(agent, "refund it");

    await()
        .atMost(LIMIT)
        .until(() -> heard.stream().anyMatch(one -> one.event() instanceof TurnEvent.TurnEnded));
    assertThat(heard)
        .extracting(Heard::event)
        .filteredOn(TurnEvent.SubagentEvent.class::isInstance)
        .extracting(event -> ((TurnEvent.SubagentEvent) event).event())
        .filteredOn(TurnEvent.TurnEnded.class::isInstance)
        .extracting(event -> ((TurnEvent.TurnEnded) event).trajectory())
        .containsExactly(Paths.answeredAfter(Paths.ok("look_up")));
    assertThat(heard)
        .extracting(Heard::event)
        .filteredOn(TurnEvent.TurnEnded.class::isInstance)
        .extracting(event -> ((TurnEvent.TurnEnded) event).trajectory())
        .containsExactly(Paths.answeredAfter(Paths.ok("check_fraud")));
  }

  @Test
  void an_answer_comes_up_through_two_agents_though_everything_restarts_on_the_way() {
    var first = start();
    var recipient = ask(desk(first), agent, new Return("A1"));
    await()
        .atMost(LIMIT)
        .until(() ->
            !inbox.isEmpty()
                && rows("nessy_subagent_call", desk) == 1
                && rows("nessy_subagent_call", quotes) == 1);
    servers.remove(first);
    first.close();

    var second = start();
    desk(second);
    var request = inbox.getFirst();
    second
        .factory
        .replies()
        .approve(
            fraud, request.agentId(), request.idempotencyKey(), ApprovalResult.approvedBy("dana"));

    assertThat(told.of(recipient))
        .isInstanceOfSatisfying(
            AskOutcome.Answered.class,
            answered -> assertThat(answered.value()).isEqualTo(new Decision(true)));
    await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);
    assertThat(told.all).hasSize(1);
    assertThat(lookups).hasValue(1);
    assertThat(modelCalls).hasValue(6);
    for (var type : List.of(desk, quotes, fraud)) {
      assertThat(rows("nessy_subagent_call", type)).isZero();
      assertThat(rows("nessy_backlog", type)).isZero();
      assertThat(rows("nessy_owed", type)).isZero();
    }
    await()
        .atMost(LIMIT)
        .until(() ->
            heard.stream().filter(one -> one.event() instanceof TurnEvent.TurnEnded).count() == 3);
    // What was saved is heard once, whichever server heard it.
    var saved =
        heard.stream()
            .filter(one -> !(one.event() instanceof TurnEvent.ModelCalled))
            .filter(one -> !(one.event() instanceof TurnEvent.SubagentEvent))
            .toList();
    assertThat(saved).isNotEmpty().doesNotHaveDuplicates();
  }
}
