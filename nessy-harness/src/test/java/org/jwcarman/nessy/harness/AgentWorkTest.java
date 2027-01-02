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

import static java.time.temporal.ChronoUnit.MILLIS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.QUICK;
import static org.jwcarman.nessy.harness.Harnesses.call;
import static org.jwcarman.nessy.harness.Harnesses.callingThenAnswering;
import static org.jwcarman.nessy.harness.Harnesses.echo;
import static org.jwcarman.nessy.harness.StoredAgentWork.MAXIMUM_WAITING;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentStatus;
import org.jwcarman.nessy.api.AgentStatus.Activity;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.TurnPolicy;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.api.tool.ReplyOutcome;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.nessy.harness.Harnesses.Server;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.InferenceResult.Failure.Kind;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** What a chat page reads: an agent's turns, what it is doing and what waits for a person. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AgentWorkTest {

  private static final Block.ToolCall PAY = call("a", "pay");

  private final AgentType type = Harnesses.freshType();
  private final AgentType quotes = Harnesses.freshType();
  private final AgentType fraud = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final List<Server> servers = new ArrayList<>();
  private final Turns turns = new Turns();
  private final List<ApprovalRequest> inbox = new CopyOnWriteArrayList<>();
  private final CountDownLatch release = new CountDownLatch(1);

  /** Puts the request where a person will see it. */
  private final Approver person =
      request -> {
        inbox.add(request);
        return Awaited.deferred();
      };

  @AfterEach
  void close() {
    release.countDown();
    servers.forEach(Server::close);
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

  /** Asks to pay when told to, and answers anything else. */
  private static ScriptedModel payer() {
    return new ScriptedModel(context ->
        said(context).equals("pay it")
            ? callingThenAnswering(PAY).apply(context)
            : Samples.answer("done"));
  }

  private static String said(InferenceContext context) {
    return ((Block.Text) context.activeTurn().input().getFirst()).text();
  }

  private TellHarness<String> bills(Server server, ScriptedModel model, Approver approver) {
    return server
        .factory
        .harness(type.value())
        .input(String.class)
        .instructions("You pay bills.")
        .inference(model, OPTIONS)
        .tool(echo("pay"), approver)
        .enricher(request -> request.evidence("payee", "the water company"))
        .listener(turns.of(server.factory, type))
        .build();
  }

  /** A desk that asks a quoter that asks a checker, whose tool a person must allow. */
  private TellHarness<String> desk(
      Server server, Function<InferenceContext, InferenceResult> atTheBottom) {
    var checker =
        server
            .factory
            .harness(fraud.value())
            .input(Question.class)
            .instructions("You check for fraud.")
            .inference(new ScriptedModel(atTheBottom), OPTIONS)
            .tool(echo("look_up"), person)
            .answer(String.class)
            .subagent("check_fraud", "Checks.")
            .build();
    var quoter =
        server
            .factory
            .harness(quotes.value())
            .input(Question.class)
            .instructions("You quote.")
            .inference(new ScriptedModel(callingThenAnswering(ask("q", "check_fraud"))), OPTIONS)
            .tool(checker, Approver.allow())
            .answer(String.class)
            .subagent("get_quote", "Quotes.")
            .build();
    return server
        .factory
        .harness(type.value())
        .input(String.class)
        .instructions("You decide.")
        .inference(new ScriptedModel(callingThenAnswering(PAY, ask("b", "get_quote"))), OPTIONS)
        .tool(echo("pay"), person)
        .tool(quoter, Approver.allow())
        .listener(turns.of(server.factory, type))
        .build();
  }

  record Question(String order) {}

  private static Block.ToolCall ask(String id, String tool) {
    return new Block.ToolCall(id, tool, "{\"order\":\"A1\"}");
  }

  private static final Function<InferenceContext, InferenceResult> LOOKING_UP =
      callingThenAnswering(call("c", "look_up"));

  private AgentStatus status(Server server) {
    return server.factory.work().status(type, agent);
  }

  private AgentStatus awaitStatus(Server server, Activity activity, int approvals) {
    await()
        .atMost(LIMIT)
        .until(() -> {
          var status = status(server);
          return status.activity() == activity && status.waitingApprovals().size() == approvals;
        });
    return status(server);
  }

  private static ReplyOutcome approve(Server server, ApprovalRequest request) {
    return server
        .factory
        .replies()
        .approve(
            request.agentType(),
            request.agentId(),
            request.idempotencyKey(),
            ApprovalResult.approvedBy("dana"));
  }

  @Test
  void the_turns_of_an_agent_are_read_back_oldest_first() {
    var model =
        new ScriptedModel(context ->
            switch (said(context)) {
              case "pay it" -> callingThenAnswering(PAY).apply(context);
              case "bad" -> Samples.refusal();
              case "broken" -> Samples.failure(Kind.PERMANENT);
              case "round and round" -> Samples.calls(PAY);
              default -> Samples.answer("done");
            });
    var server = start();
    var started = new CopyOnWriteArrayList<TurnId>();
    var harness =
        server
            .factory
            .harness(type.value())
            .input(String.class)
            .instructions("You pay bills.")
            .inference(model, OPTIONS)
            .tool(echo("pay"), Approver.allow())
            .turnPolicy(TurnPolicy.calls(2, 3))
            .listener(turns.of(server.factory, type))
            .listener((_, event) -> {
              if (event instanceof TurnEvent.TurnStarted) {
                started.add(event.turnId());
              }
            })
            .build();

    List.of("hello", "pay it", "bad", "broken", "round and round")
        .forEach(input -> harness.tell(agent, input));
    var heard = turns.atLeast(5);
    await().atMost(LIMIT).until(() -> started.size() == 5);
    var byId = server.factory.turns(type, agent);
    var read = List.copyOf(byId.values());

    assertThat(byId.sequencedKeySet()).containsExactlyElementsOf(started);
    assertThatThrownBy(byId::pollFirstEntry).isInstanceOf(UnsupportedOperationException.class);
    assertThat(read).isEqualTo(heard);
    var done = new Turn.Result.Answered(Samples.answer("done").content());
    var paid = new Exchange(List.of(PAY), List.of(ToolResult.of(PAY, "pay done")), List.of());
    assertThat(read.get(0)).isEqualTo(Turn.of("hello").ended(done));
    assertThat(read.get(1)).isEqualTo(Turn.of("pay it").with(paid).ended(done));
    assertThat(read.get(2)).isEqualTo(Turn.of("bad").ended(new Turn.Result.Refused()));
    assertThat(read.get(3)).isEqualTo(Turn.of("broken").ended(new Turn.Result.Failed()));
    assertThat(read.get(4).result()).contains(new Turn.Result.Failed());
    assertThat(read.get(4).exchanges()).isNotEmpty();
  }

  @Test
  void the_turn_under_way_is_read_too() {
    var server = start();
    var harness = bills(server, payer(), person);

    harness.tell(agent, "hello");
    harness.tell(agent, "pay it");
    awaitStatus(server, Activity.WAITING, 1);

    var unanswered =
        new ToolResult("a", List.of(new Block.Text("This call has no result yet.")), false);
    var read = server.factory.turns(type, agent);
    assertThat(read.values())
        .containsExactly(
            Turn.of("hello").ended(new Turn.Result.Answered(Samples.answer("done").content())),
            Turn.of("pay it").with(new Exchange(List.of(PAY), List.of(unanswered), List.of())));
    assertThat(read.lastEntry().getKey()).isEqualTo(inbox.getFirst().turn());
  }

  @Test
  void an_agent_nobody_told_has_no_turns_and_is_idle() {
    var server = start();
    bills(server, payer(), person);

    assertThat(server.factory.turns(type, agent)).isEmpty();
    assertThat(status(server))
        .isEqualTo(new AgentStatus(Activity.IDLE, 0, Optional.empty(), List.of(), 0));
  }

  @Test
  void an_approval_waiting_for_a_person_is_listed_with_its_action() {
    var server = start();
    var listedWhenHeard = new CompletableFuture<List<ApprovalRequest>>();
    var harness =
        server
            .factory
            .harness(type.value())
            .input(String.class)
            .instructions("You pay bills.")
            .inference(payer(), OPTIONS)
            .tool(echo("pay"), person)
            .enricher(request -> request.evidence("payee", "the water company"))
            .listener((id, event) -> {
              if (event instanceof TurnEvent.ApprovalRequested) {
                listedWhenHeard.complete(server.factory.work().waitingApprovals(type));
              }
            })
            .build();
    var before = Instant.now();

    harness.tell(agent, "pay it");
    var status = awaitStatus(server, Activity.WAITING, 1);
    var asked = inbox.getFirst();

    var listed = status.waitingApprovals().getFirst();
    assertThat(listed.agentType()).isEqualTo(type);
    assertThat(listed.agentId()).isEqualTo(agent);
    assertThat(listed.turn()).isEqualTo(asked.turn());
    assertThat(listed.callId()).isEqualTo(asked.callId());
    assertThat(listed.idempotencyKey()).isEqualTo(asked.idempotencyKey());
    assertThat(listed.toolName()).isEqualTo(ToolName.of("pay"));
    assertThat(listed.arguments()).isEqualTo("{}");
    assertThat(listed.action()).isEqualTo("pay({})");
    assertThat(listed.askedAt()).isBetween(before.minusMillis(1), Instant.now());
    assertThat(listed.deadline()).isCloseTo(asked.deadline(), within(1, MILLIS));
    assertThat(listed.evidence()).isEqualTo(asked.evidence());
    assertThat(listed.evidence("payee")).isPresent();
    assertThat(status.turn()).contains(asked.turn());
    assertThat(server.factory.turns(type, agent).sequencedKeySet()).containsExactly(listed.turn());
    assertThat(status.queued()).isZero();
    assertThat(status.waitingToolCalls()).isZero();
    assertThat(listedWhenHeard).succeedsWithin(LIMIT).isEqualTo(List.of(listed));
    assertThat(server.factory.work().waitingApprovals()).contains(listed);

    stop(server);
    var again = start();
    bills(again, payer(), person);

    assertThat(again.factory.work().waitingApprovals(type)).containsExactly(listed);
    assertThat(status(again).activity()).isEqualTo(Activity.WAITING);
  }

  @Test
  void an_approval_that_was_answered_or_ran_out_is_no_longer_listed() throws InterruptedException {
    var server = start();
    var harness = bills(server, payer(), person);

    harness.tell(agent, "pay it");
    awaitStatus(server, Activity.WAITING, 1);
    assertThat(approve(server, inbox.getFirst())).isEqualTo(new ReplyOutcome.Applied());

    assertThat(server.factory.work().waitingApprovals(type)).isEmpty();
    assertThat(status(server).waitingApprovals()).isEmpty();
    turns.atLeast(1);
    assertThat(status(server).activity()).isEqualTo(Activity.IDLE);
    stop(server);

    var impatient =
        new Timing(QUICK.attempt(), Duration.ofSeconds(3), QUICK.retryPauses(), QUICK.pollEvery());
    var second = start(impatient);
    bills(second, payer(), person).tell(agent, "pay it");
    var waiting = awaitStatus(second, Activity.WAITING, 1).waitingApprovals().getFirst();
    stop(second);
    // With no server working, nothing takes the row away.
    var idle = Harnesses.unstartedServer();
    servers.add(idle);
    bills(idle, payer(), person);
    await().atMost(LIMIT).until(() -> Instant.now().isAfter(waiting.deadline()));

    assertThat(Harnesses.approvalTasks(agent)).isEqualTo(1);
    assertThat(idle.factory.work().waitingApprovals(type)).isEmpty();
    assertThat(status(idle).waitingApprovals()).isEmpty();
  }

  @Test
  void the_status_of_an_agent_has_the_approvals_of_its_subagents_too() {
    var server = start();
    var harness = desk(server, LOOKING_UP);

    harness.tell(agent, "decide");
    var status = awaitStatus(server, Activity.WAITING, 2);

    assertThat(status.waitingToolCalls()).isEqualTo(1);
    assertThat(status.queued()).isZero();
    assertThat(status.waitingApprovals())
        .extracting(ApprovalRequest::agentType)
        .containsExactlyInAnyOrder(type, fraud);
    status
        .waitingApprovals()
        .forEach(
            request -> assertThat(approve(server, request)).isEqualTo(new ReplyOutcome.Applied()));
    assertThat(turns.atLeast(1).getFirst().result())
        .contains(new Turn.Result.Answered(Samples.answer("done").content()));
    assertThat(status(server).waitingApprovals()).isEmpty();
  }

  @Test
  void an_agent_waiting_for_a_subagent_that_is_at_work_is_working() {
    var server = start();
    var reached = new CountDownLatch(1);
    var harness =
        desk(
            server,
            context -> {
              reached.countDown();
              awaitRelease();
              return Samples.answer("clean");
            });

    harness.tell(agent, "decide");
    var ownOnly = awaitStatus(server, Activity.WORKING, 1);
    var request = ownOnly.waitingApprovals().getFirst();
    assertThat(approve(server, request)).isEqualTo(new ReplyOutcome.Applied());
    await().atMost(LIMIT).until(() -> reached.getCount() == 0);
    var status = awaitStatus(server, Activity.WORKING, 0);

    assertThat(status.waitingToolCalls()).isEqualTo(1);
    assertThat(status.turn()).isPresent();
  }

  private void awaitRelease() {
    try {
      release.await(20, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Test
  void a_subagents_approval_is_listed_once_among_all() {
    var server = start();
    var harness = desk(server, LOOKING_UP);

    harness.tell(agent, "decide");
    awaitStatus(server, Activity.WAITING, 2);
    var all = server.factory.work().waitingApprovals();

    assertThat(all.stream().filter(request -> request.agentType().equals(fraud))).hasSize(1);
    assertThat(all.stream().filter(request -> request.agentType().equals(type))).hasSize(1);
    assertThat(all).doesNotHaveDuplicates();
    assertThat(server.factory.work().waitingApprovals(quotes)).isEmpty();
    assertThat(server.factory.work().waitingApprovals(fraud)).hasSize(1);
  }

  @Test
  void an_approval_of_a_type_the_factory_has_no_harness_for_is_not_listed() {
    var server = start();
    bills(server, payer(), person).tell(agent, "pay it");
    awaitStatus(server, Activity.WAITING, 1);

    var other = start();

    assertThat(other.factory.work().waitingApprovals()).isEmpty();
  }

  @Test
  void an_approval_whose_request_cannot_be_read_is_left_out() {
    var server = start();
    bills(server, payer(), person).tell(agent, "pay it");
    awaitStatus(server, Activity.WAITING, 1);

    JdbcClient.create(Harnesses.anotherDataSource())
        .sql("DELETE FROM nessy_content WHERE agent_id = ?")
        .param(agent.value())
        .update();

    assertThat(server.factory.work().waitingApprovals(type)).isEmpty();
    assertThat(status(server).waitingApprovals()).isEmpty();
  }

  @Test
  void what_waits_behind_a_turn_is_counted() {
    var server = start();
    var harness = bills(server, payer(), person);

    harness.tell(agent, "pay it");
    harness.tell(agent, "two");
    harness.tell(agent, "three");
    var status = awaitStatus(server, Activity.WAITING, 1);

    assertThat(status.queued()).isEqualTo(2);
    assertThat(status.turn()).contains(inbox.getFirst().turn());
  }

  @Test
  void reading_does_not_wait_for_an_agent_that_is_being_told() {
    var server = start();
    var harness = bills(server, payer(), person);
    harness.tell(agent, "pay it");
    awaitStatus(server, Activity.WAITING, 1);

    Harnesses.transactions()
        .executeWithoutResult(transaction -> {
          harness.tell(agent, "two");
          // The telling holds the agent's lock until this transaction ends.
          var read =
              CompletableFuture.supplyAsync(() -> {
                server.factory.turns(type, agent);
                server.factory.work().waitingApprovals();
                return status(server);
              });
          assertThat(read).succeedsWithin(Duration.ofSeconds(10));
          transaction.setRollbackOnly();
        });
  }

  @Test
  void a_type_without_a_harness_is_refused() {
    var server = start();
    var factory = server.factory;
    var work = factory.work();
    var unknown = Harnesses.freshType();

    assertThatThrownBy(() -> factory.turns(unknown, agent))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("there is no harness for " + unknown.value());
    assertThatThrownBy(() -> work.status(unknown, agent))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("there is no harness for " + unknown.value());
    assertThatThrownBy(() -> work.waitingApprovals(unknown))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("there is no harness for " + unknown.value());
  }

  /** A data source that hands every statement's SQL to the hook before it is prepared. */
  private interface Hook {
    void before(String sql) throws Exception;
  }

  private static <T> T proxy(Class<T> as, Object target, Hook hook) {
    return as.cast(
        Proxy.newProxyInstance(
            as.getClassLoader(),
            new Class<?>[] {as},
            (self, method, args) -> {
              if (method.getName().equals("prepareStatement")) {
                hook.before((String) args[0]);
              }
              try {
                var result = method.invoke(target, args);
                return result instanceof Connection connection
                    ? proxy(Connection.class, connection, hook)
                    : result;
              } catch (InvocationTargetException e) {
                throw e.getCause();
              }
            }));
  }

  private HarnessFactory reader(Hook hook) {
    DataSource source = proxy(DataSource.class, Harnesses.dataSource(), hook);
    return HarnessFactory.of(source, new DataSourceTransactionManager(source), QUICK);
  }

  private static TellHarness<String> plainBills(HarnessFactory factory, AgentType type) {
    return factory
        .harness(type.value())
        .input(String.class)
        .instructions("You pay bills.")
        .inference(payer(), OPTIONS)
        .tool(echo("pay"), Approver.allow())
        .build();
  }

  @Test
  void an_agent_between_two_turns_is_never_read_as_idle() throws Exception {
    var server = start();
    var secondTurn = new CountDownLatch(1);
    var answering = new CountDownLatch(1);
    var go = new CountDownLatch(1);
    var model =
        new ScriptedModel(context -> {
          if (said(context).equals("two")) {
            secondTurn.countDown();
            awaitRelease();
            return Samples.answer("done");
          }
          if (!context.activeTurn().exchanges().isEmpty()) {
            answering.countDown();
            try {
              go.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
          return callingThenAnswering(PAY).apply(context);
        });
    var harness = bills(server, model, person);
    harness.tell(agent, "pay it");
    harness.tell(agent, "two");
    var waiting = awaitStatus(server, Activity.WAITING, 1);
    approve(server, waiting.waitingApprovals().getFirst());
    assertThat(answering.await(20, TimeUnit.SECONDS)).isTrue();

    // The agent's lock, so that the next input is not taken until the reader is half way.
    var lock = Harnesses.anotherDataSource().getConnection();
    lock.setAutoCommit(false);
    try (var statement =
        lock.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
      statement.setString(1, "nessy-backlog/" + type.value() + "/" + agent.value());
      statement.execute();
    }
    go.countDown();
    // The first turn is over, and its next input still waits.
    await()
        .atMost(LIMIT)
        .until(() -> status(server).turn().isEmpty() && status(server).queued() == 1);
    assertThat(status(server).activity()).isEqualTo(Activity.WORKING);

    var reading =
        reader(sql -> {
          if (sql.startsWith("SELECT count(*) FROM nessy_backlog") && !lock.isClosed()) {
            lock.commit();
            lock.close();
            assertThat(secondTurn.await(20, TimeUnit.SECONDS)).isTrue();
          }
        });
    try (reading) {
      plainBills(reading, type);
      var read = reading.work().status(type, agent);

      assertThat(read.activity()).isEqualTo(Activity.WORKING);
    }
  }

  @Test
  void an_approval_is_not_dropped_when_the_database_fails_for_a_moment() {
    var server = start();
    bills(server, payer(), person).tell(agent, "pay it");
    awaitStatus(server, Activity.WAITING, 1);

    try (var failing =
        reader(sql -> {
          if (sql.contains("FROM nessy_content")) {
            throw new SQLException("the connection was lost", "08006");
          }
        })) {
      plainBills(failing, type);
      var work = failing.work();

      assertThatThrownBy(() -> work.status(type, agent)).isInstanceOf(DataAccessException.class);
    }
  }

  @Test
  void one_agent_that_cannot_be_read_does_not_hide_the_approvals_of_the_others() {
    var server = start();
    var harness = bills(server, payer(), person);
    var broken = AgentId.random();
    harness.tell(broken, "pay it");
    harness.tell(agent, "pay it");
    await().atMost(LIMIT).until(() -> server.factory.work().waitingApprovals(type).size() == 2);

    JdbcClient.create(Harnesses.anotherDataSource())
        .sql("UPDATE pawl_event SET body = decode('00', 'hex') WHERE instance_id = ?")
        .param(broken.value().toString())
        .update();

    assertThat(server.factory.work().waitingApprovals(type))
        .extracting(ApprovalRequest::agentId)
        .containsExactly(agent);
  }

  @Test
  void a_row_left_for_a_call_that_is_already_decided_is_not_listed() {
    var server = start();
    var running = new CountDownLatch(1);
    var harness =
        server
            .factory
            .harness(type.value())
            .input(String.class)
            .instructions("You pay bills.")
            .inference(payer(), OPTIONS)
            .tool(
                Harnesses.tool(
                    "pay",
                    call -> {
                      running.countDown();
                      awaitRelease();
                      return ToolResult.of(call, "paid");
                    }),
                person)
            .build();
    harness.tell(agent, "pay it");
    var request = awaitStatus(server, Activity.WAITING, 1).waitingApprovals().getFirst();
    var jdbc = JdbcClient.create(Harnesses.anotherDataSource());
    var row =
        jdbc.sql("SELECT * FROM nessy_approval_task WHERE agent_id = ?")
            .param(agent.value())
            .query()
            .singleRow();
    approve(server, request);
    await().atMost(LIMIT).until(() -> running.getCount() == 0);

    jdbc.sql(
            """
            INSERT INTO nessy_approval_task (agent_type, agent_id, idempotency_key, task_id,
              put_off, evidence, asked_at, deadline) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """)
        .params(
            row.get("agent_type"),
            row.get("agent_id"),
            row.get("idempotency_key"),
            row.get("task_id"),
            row.get("put_off"),
            row.get("evidence"),
            row.get("asked_at"),
            row.get("deadline"))
        .update();

    assertThat(status(server).waitingApprovals()).isEmpty();
    assertThat(server.factory.work().waitingApprovals(type)).isEmpty();
    assertThat(status(server).activity()).isEqualTo(Activity.WORKING);
  }

  @Test
  void waiting_approvals_are_not_cut_short_by_a_database_that_fails_for_a_moment() {
    var server = start();
    bills(server, payer(), person).tell(agent, "pay it");
    awaitStatus(server, Activity.WAITING, 1);

    try (var failing =
        reader(sql -> {
          if (sql.contains("FROM nessy_content")) {
            throw new SQLException("the connection was lost", "08006");
          }
        })) {
      plainBills(failing, type);
      var work = failing.work();

      assertThatThrownBy(() -> work.waitingApprovals(type)).isInstanceOf(DataAccessException.class);
      assertThatThrownBy(work::waitingApprovals).isInstanceOf(DataAccessException.class);
    }
  }

  @Test
  void evidence_that_cannot_be_read_hides_only_its_own_approval() {
    var server = start();
    var harness = bills(server, payer(), person);
    var broken = AgentId.random();
    harness.tell(broken, "pay it");
    harness.tell(agent, "pay it");
    await().atMost(LIMIT).until(() -> server.factory.work().waitingApprovals(type).size() == 2);

    JdbcClient.create(Harnesses.anotherDataSource())
        .sql("UPDATE nessy_approval_task SET evidence = decode('00', 'hex') WHERE agent_id = ?")
        .param(broken.value())
        .update();

    assertThat(server.factory.work().waitingApprovals(type))
        .extracting(ApprovalRequest::agentId)
        .containsExactly(agent);
    assertThat(server.factory.work().status(type, broken).waitingApprovals()).isEmpty();
  }

  @Test
  void a_subagent_that_cannot_be_read_does_not_hide_the_rest_of_the_status() {
    var server = start();
    desk(server, LOOKING_UP).tell(agent, "decide");
    var checker =
        awaitStatus(server, Activity.WAITING, 2).waitingApprovals().stream()
            .filter(request -> request.agentType().equals(fraud))
            .findFirst()
            .orElseThrow();

    JdbcClient.create(Harnesses.anotherDataSource())
        .sql("UPDATE pawl_event SET body = decode('00', 'hex') WHERE instance_id = ?")
        .param(checker.agentId().value().toString())
        .update();

    var status = status(server);
    assertThat(status.waitingApprovals())
        .extracting(ApprovalRequest::agentType)
        .containsExactly(type);
    assertThat(status.waitingToolCalls()).isEqualTo(1);
    assertThat(status.activity()).isEqualTo(Activity.WORKING);
  }

  @Test
  void only_the_oldest_waiting_approvals_are_listed_up_to_the_maximum() {
    var server = start();
    var harness = bills(server, payer(), person);
    var agents = Stream.generate(AgentId::random).limit(MAXIMUM_WAITING + 1L).toList();
    var jdbc = JdbcClient.create(Harnesses.anotherDataSource());
    waitForAPerson(jdbc, harness, agents);
    // Each was asked a second after the one before it.
    for (int i = 0; i < agents.size(); i++) {
      jdbc.sql(
              "UPDATE nessy_approval_task"
                  + " SET asked_at = TIMESTAMPTZ '2020-01-01Z' + make_interval(secs => ?)"
                  + " WHERE agent_id = ?")
          .params(i, agents.get(i).value())
          .update();
    }
    var work = server.factory.work();

    assertThat(work.waitingApprovals(type))
        .extracting(ApprovalRequest::agentId)
        .containsExactlyElementsOf(agents.subList(0, MAXIMUM_WAITING));
    assertThat(work.waitingApprovals())
        .extracting(ApprovalRequest::agentId)
        .containsExactlyElementsOf(agents.subList(0, MAXIMUM_WAITING));

    // One that cannot be read leaves room for the next.
    jdbc.sql("UPDATE pawl_event SET body = decode('00', 'hex') WHERE instance_id = ?")
        .param(agents.getFirst().value().toString())
        .update();

    assertThat(work.waitingApprovals(type))
        .extracting(ApprovalRequest::agentId)
        .containsExactlyElementsOf(agents.subList(1, MAXIMUM_WAITING + 1));
  }

  @Test
  void approvals_asked_at_one_instant_are_paged_by_their_keys() {
    var server = start();
    var harness = bills(server, payer(), person);
    var jdbc = JdbcClient.create(Harnesses.anotherDataSource());
    waitForAPerson(jdbc, harness, Stream.generate(AgentId::random).limit(4).toList());
    jdbc.sql("UPDATE nessy_approval_task SET asked_at = now() WHERE agent_type = ?")
        .param(type.value())
        .update();
    var byKey =
        jdbc.sql(
                "SELECT agent_id FROM nessy_approval_task WHERE agent_type = ?"
                    + " ORDER BY idempotency_key")
            .param(type.value())
            .query(java.util.UUID.class)
            .list();
    // Rows of calls that nobody waits for, which are not listed and whose keys sort first. With
    // the two that cannot be read they fill the whole first page, so the second has to be found.
    jdbc.sql(
            """
            INSERT INTO nessy_approval_task (agent_type, agent_id, idempotency_key, task_id,
              evidence, put_off, asked_at, deadline)
            SELECT agent_type, gen_random_uuid(),
              ('00000000-0000-0000-0000-' || lpad(to_hex(n), 12, '0'))::uuid, gen_random_uuid(),
              evidence, put_off, asked_at, deadline
            FROM (SELECT * FROM nessy_approval_task WHERE agent_type = ? LIMIT 1) one,
              generate_series(1, ?) n
            """)
        .params(type.value(), MAXIMUM_WAITING - 2)
        .update();
    byKey
        .subList(0, 2)
        .forEach(broken ->
            jdbc.sql("UPDATE pawl_event SET body = decode('00', 'hex') WHERE instance_id = ?")
                .param(broken.toString())
                .update());

    assertThat(server.factory.work().waitingApprovals(type))
        .extracting(request -> request.agentId().value())
        .containsExactlyInAnyOrder(byKey.get(2), byKey.get(3));
  }

  /** Tells each agent to pay, and waits until every approval has been put off. */
  private void waitForAPerson(JdbcClient jdbc, TellHarness<String> harness, List<AgentId> agents) {
    agents.forEach(each -> harness.tell(each, "pay it"));
    await()
        .atMost(LIMIT.multipliedBy(6))
        .until(() ->
            jdbc.sql("SELECT count(*) FROM nessy_approval_task WHERE agent_type = ? AND put_off")
                    .param(type.value())
                    .query(Integer.class)
                    .single()
                == agents.size());
  }
}
