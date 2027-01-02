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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.QUICK;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.harness.Harnesses.CommittedCalls;
import org.jwcarman.nessy.harness.Harnesses.Server;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceNarrator;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.InferenceResult.Failure.Kind;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.ToolResult;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

/** An agent that another agent calls, and how its answer gets back to the call. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class SubagentDeliveryTest {

  record Check(String order) {}

  /** The facts of a subagent that has them. */
  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface Seen {
    @JsonTypeName("order")
    record Order(String order) implements Seen {}
  }

  private static final Approver YES = _ -> Awaited.ready(ApprovalResult.approvedBy("rules"));
  private static final Block.ToolCall ASK_A1 = check("f", "A1");

  private final AgentType childType = Harnesses.freshType();
  private final AgentType parentType = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final List<Server> servers = new ArrayList<>();
  private final List<CountDownLatch> gates = new ArrayList<>();
  private final List<ApprovalRequest> inbox = new CopyOnWriteArrayList<>();
  private final Turns turns = new Turns();
  private final Turns childTurns = new Turns();

  @AfterEach
  void close() {
    gates.forEach(CountDownLatch::countDown);
    servers.forEach(Server::close);
  }

  private static Block.ToolCall check(String id, String order) {
    return new Block.ToolCall(id, "check_fraud", "{\"order\":\"" + order + "\"}");
  }

  private Server start() {
    return start(QUICK);
  }

  private Server start(Timing timing) {
    var server = Harnesses.server(timing);
    servers.add(server);
    return server;
  }

  private Server start(CommittedCalls calls) {
    var server = Harnesses.server(calls);
    servers.add(server);
    return server;
  }

  private void stop(Server server) {
    servers.remove(server);
    server.close();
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

  private static Subagent child(
      Server server, AgentType type, ScriptedModel model, Turns childTurns) {
    return server
        .factory
        .harness(type.value())
        .input(Check.class)
        .instructions("You check for fraud.")
        .inference(model, OPTIONS)
        .listener(childTurns.of(server.factory, type))
        .answer(String.class)
        .subagent("check_fraud", "Checks an order for fraud.")
        .build();
  }

  private Subagent child(Server server, ScriptedModel model) {
    return child(server, childType, model, childTurns);
  }

  private Subagent child(Server server, Function<InferenceContext, InferenceResult> script) {
    return child(server, new ScriptedModel(script));
  }

  /** A subagent that looks something up once a person says it may. */
  private Subagent asking(Server server) {
    return server
        .factory
        .harness(childType.value())
        .input(Check.class)
        .instructions("You check for fraud.")
        .inference(
            new ScriptedModel(Harnesses.callingThenAnswering(Harnesses.call("l", "look_up"))),
            OPTIONS)
        .tool(
            Harnesses.echo("look_up"),
            request -> {
              inbox.add(request);
              return Awaited.deferred();
            })
        .listener(childTurns.of(server.factory, childType))
        .answer(String.class)
        .subagent("check_fraud", "Checks an order for fraud.")
        .build();
  }

  private TellHarness<String> parent(Server server, ScriptedModel model, Subagent child) {
    return server
        .factory
        .harness(parentType.value())
        .input(String.class)
        .instructions("You handle returns.")
        .inference(model, OPTIONS)
        .tool(child, YES)
        .listener(turns.of(server.factory, parentType))
        .build();
  }

  private static ScriptedModel calling(Block.ToolCall... calls) {
    return new ScriptedModel(Harnesses.callingThenAnswering(calls));
  }

  private List<ToolResult> results() {
    return turns.atLeast(1).getFirst().exchanges().getLast().results();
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

  private static JdbcClient database() {
    return JdbcClient.create(Harnesses.anotherDataSource());
  }

  private static int rows(String table, AgentType type) {
    return database()
        .sql("SELECT count(*) FROM " + table + " WHERE agent_type = ?")
        .param(type.value())
        .query(Integer.class)
        .single();
  }

  private int openCalls() {
    return rows("nessy_subagent_call", parentType);
  }

  private int owed() {
    return rows("nessy_owed", childType);
  }

  private AgentId owingChild() {
    return new AgentId(
        database()
            .sql("SELECT agent_id FROM nessy_owed WHERE agent_type = ?")
            .param(childType.value())
            .query(UUID.class)
            .single());
  }

  private Map<String, Object> openCall() {
    return database()
        .sql("SELECT * FROM nessy_subagent_call WHERE agent_type = ?")
        .param(parentType.value())
        .query()
        .singleRow();
  }

  private List<AgentEvent> history(TellHarness<String> harness) {
    return Harnesses.running(harness).events(agent);
  }

  @Test
  void a_parent_goes_on_with_what_its_subagent_answered() {
    var server = start();
    var model = calling(ASK_A1);
    var harness = parent(server, model, child(server, _ -> Samples.answer("clean")));

    harness.tell(agent, "one");

    assertThat(results()).containsExactly(ToolResult.of(ASK_A1, "clean"));
    assertThat(model.shown).hasSize(2);
    await().atMost(LIMIT).until(() -> owed() == 0 && openCalls() == 0);
    assertThat(rows("nessy_backlog", childType)).isZero();
  }

  @Test
  void a_refusal_and_a_failure_reach_the_parent_as_failed_calls() {
    var server = start();
    var one = check("a", "A1");
    var two = check("b", "B2");
    var child =
        child(
            server,
            context ->
                context.activeTurn().input().toString().contains("A1")
                    ? Samples.refusal()
                    : Samples.failure(Kind.PERMANENT));
    var harness = parent(server, calling(one, two), child);

    harness.tell(agent, "both");

    assertThat(results())
        .containsExactly(
            ToolResult.failed(one, "The other agent's model declined."),
            ToolResult.failed(two, "The other agent failed: the vendor is down"));
    await().atMost(LIMIT).until(() -> owed() == 0);
  }

  @Test
  void an_answer_reaches_the_parent_after_everything_restarted() {
    var briefly =
        new Timing(
            Duration.ofSeconds(2), Duration.ofDays(1), QUICK.retryPauses(), QUICK.pollEvery());
    var held = gate();
    var childCalls = new AtomicInteger();
    Function<InferenceContext, InferenceResult> slowAtFirst =
        _ -> {
          if (childCalls.incrementAndGet() == 1) {
            pass(held);
          }
          return Samples.answer("clean");
        };
    var model = calling(ASK_A1);
    var first = start(briefly);
    parent(first, model, child(first, slowAtFirst)).tell(agent, "one");
    await().atMost(LIMIT).until(() -> childCalls.get() == 1 && openCalls() == 1);
    stop(first);

    var second = start(briefly);
    parent(second, model, child(second, slowAtFirst));

    assertThat(results()).containsExactly(ToolResult.of(ASK_A1, "clean"));
    assertThat(childCalls).hasValue(2);
    await().atMost(LIMIT).until(() -> owed() == 0 && openCalls() == 0);
  }

  @Test
  void the_outcome_is_given_with_the_parents_backlog_locked() throws SQLException {
    var server = start();
    var held = gate();
    var childModel =
        new ScriptedModel(_ -> {
          pass(held);
          return Samples.answer("clean");
        });
    var harness = parent(server, calling(ASK_A1), child(server, childModel));
    harness.tell(agent, "one");
    await().atMost(LIMIT).until(() -> !childModel.shown.isEmpty() && openCalls() == 1);

    try (var connection = Harnesses.anotherDataSource().getConnection()) {
      connection.setAutoCommit(false);
      try (var lock =
          connection.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
        lock.setString(1, "nessy-backlog/" + parentType.value() + "/" + agent.value());
        lock.execute();
      }
      held.countDown();
      await()
          .atMost(LIMIT)
          .until(() ->
              database()
                      .sql(
                          """
                          SELECT count(*) FROM pg_stat_activity
                          WHERE wait_event_type = 'Lock' AND query LIKE '%pg_advisory%'
                          """)
                      .query(Integer.class)
                      .single()
                  >= 1);
      assertThat(openCalls()).isEqualTo(1);
      assertThat(owed()).isEqualTo(1);
      connection.rollback();
    }

    assertThat(results()).containsExactly(ToolResult.of(ASK_A1, "clean"));
    await().atMost(LIMIT).until(() -> owed() == 0 && openCalls() == 0);
  }

  @Test
  void an_outcome_nobody_waits_for_changes_nothing_and_leaves_no_row() {
    var hurried =
        new Timing(QUICK.attempt(), Duration.ofSeconds(2), QUICK.retryPauses(), QUICK.pollEvery());
    var server = start(hurried);
    var held = gate();
    var child =
        child(
            server,
            _ -> {
              pass(held);
              return Samples.answer("clean");
            });
    var harness = parent(server, calling(ASK_A1), child);
    harness.tell(agent, "one");
    assertThat(results())
        .containsExactly(ToolResult.failed(ASK_A1, "The other agent gave no answer in time."));
    var childId = owingChild();
    var before = history(harness);

    held.countDown();

    await().atMost(LIMIT).until(() -> owed() == 0 && Harnesses.openTasks(childId) == 0);
    assertThat(openCalls()).isZero();
    assertThat(history(harness)).isEqualTo(before);
  }

  @Test
  void a_call_left_over_from_a_finished_turn_is_forgotten_when_its_outcome_comes() {
    var hurried =
        new Timing(QUICK.attempt(), Duration.ofSeconds(3), QUICK.retryPauses(), QUICK.pollEvery());
    var server = start(hurried);
    var held = gate();
    var child =
        child(
            server,
            _ -> {
              pass(held);
              return Samples.answer("clean");
            });
    var harness = parent(server, calling(ASK_A1), child);
    harness.tell(agent, "one");
    await().atMost(LIMIT).until(() -> openCalls() == 1);
    var row = openCall();
    turns.atLeast(1);
    // As if giving up on the call had not seen it.
    database()
        .sql("INSERT INTO nessy_subagent_call VALUES (?, ?, ?, ?, ?, ?, ?)")
        .params(List.copyOf(row.values()))
        .update();
    var before = history(harness);

    held.countDown();

    await().atMost(LIMIT).until(() -> owed() == 0 && openCalls() == 0);
    assertThat(history(harness)).isEqualTo(before);
  }

  @Test
  void an_outcome_that_comes_before_the_call_is_put_aside_still_finishes_it() {
    var calls = new CommittedCalls();
    var server = start(calls);
    var harness = parent(server, calling(ASK_A1), child(server, _ -> Samples.answer("clean")));
    calls.then(() -> await().atMost(LIMIT).until(() -> openCalls() == 0 && owed() == 0));

    harness.tell(agent, "one");

    assertThat(results()).containsExactly(ToolResult.of(ASK_A1, "clean"));
    await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);
    assertThat(history(harness)).isNotEmpty().noneMatch(AgentEvent.ToolDeferred.class::isInstance);
  }

  @Test
  void a_server_without_the_parent_leaves_the_outcome_for_one_that_has_it() {
    var model = calling(ASK_A1);
    var first = start();
    var harness = parent(first, model, asking(first));
    harness.tell(agent, "one");
    await().atMost(LIMIT).until(() -> !inbox.isEmpty() && openCalls() == 1);
    var before = history(harness);
    stop(first);
    var second = start();
    asking(second);
    approveLookUp(second);
    childTurns.atLeast(1);
    var childId = childTurns.agents.getFirst();
    await()
        .atMost(LIMIT)
        .until(() ->
            database()
                    .sql(
                        """
                        SELECT count(*) FROM pawl_task
                        WHERE instance_id = ? AND status = 'PENDING' AND attempts_made >= 1
                        """)
                    .param(childId.value().toString())
                    .query(Integer.class)
                    .single()
                >= 1);
    assertThat(owed()).isEqualTo(1);
    assertThat(openCalls()).isEqualTo(1);
    stop(second);

    var third = start();
    var again = parent(third, model, asking(third));

    assertThat(results()).containsExactly(ToolResult.of(ASK_A1, "done"));
    await().atMost(LIMIT).until(() -> owed() == 0 && openCalls() == 0);
    assertThat(history(again)).startsWith(before.toArray(AgentEvent[]::new));
  }

  @Test
  void each_call_is_a_new_agent_with_no_history_and_no_facts() {
    var server = start();
    var childModel = new ScriptedModel(_ -> Samples.answer("clean"));
    var child =
        server
            .factory
            .harness(childType.value())
            .input(Check.class)
            .facts(
                Seen.class,
                facts ->
                    facts
                        .fromInput(
                            (check, context) -> context.establish(new Seen.Order(check.order())))
                        .shownAs(KnowledgeRenderer.eachFact(Object::toString)))
            .instructions("You check for fraud.")
            .inference(childModel, OPTIONS)
            .listener(childTurns.of(server.factory, childType))
            .answer(String.class)
            .subagent("check_fraud", "Checks an order for fraud.")
            .build();
    var model =
        new ScriptedModel(context ->
            context.activeTurn().exchanges().isEmpty()
                ? Samples.calls(
                    context.activeTurn().input().toString().contains("first")
                        ? check("a", "A1")
                        : check("b", "B2"))
                : Samples.answer("done"));
    var harness = parent(server, model, child);

    harness.tell(agent, "first");
    turns.atLeast(1);
    harness.tell(agent, "second");
    turns.atLeast(2);

    assertThat(childModel.shown).hasSize(2);
    var second = childModel.shown.getLast();
    assertThat(second.history()).isEmpty();
    assertThat(second.state())
        .containsExactly(new Section("knowledge", new Seen.Order("B2").toString()));
    childTurns.atLeast(2);
    assertThat(childTurns.agents).hasSize(2).doesNotHaveDuplicates().doesNotContain(agent);
  }

  @Test
  void the_parents_approver_is_asked_about_the_call_and_sees_the_harness_enrichers_evidence() {
    var server = start();
    var childModel = new ScriptedModel(_ -> Samples.answer("clean"));
    var seen = new CopyOnWriteArrayList<ApprovalRequest>();
    var harness =
        server
            .factory
            .harness(parentType.value())
            .input(String.class)
            .instructions("You handle returns.")
            .inference(calling(ASK_A1), OPTIONS)
            .enricher(request -> request.evidence("limit", "500"))
            .tool(
                child(server, childModel),
                request -> {
                  seen.add(request);
                  return Awaited.ready(ApprovalResult.deniedBy("not this one", "rules"));
                })
            .listener(turns.of(server.factory, parentType))
            .build();

    harness.tell(agent, "one");

    assertThat(results()).hasSize(1).allMatch(ToolResult::failed);
    assertThat(seen).hasSize(1);
    assertThat(seen.getFirst().toolName().value()).isEqualTo("check_fraud");
    assertThat(seen.getFirst().evidence().get("limit").asString()).isEqualTo("500");
    assertThat(childModel.shown).isEmpty();
    assertThat(openCalls()).isZero();
  }

  @Test
  void a_type_with_outcomes_still_to_be_delivered_can_only_be_a_subagent_again() {
    var first = start();
    parent(first, calling(ASK_A1), asking(first)).tell(agent, "one");
    await().atMost(LIMIT).until(() -> !inbox.isEmpty() && owed() == 1);
    stop(first);
    var second = start();
    var told =
        second
            .factory
            .harness(childType.value())
            .input(Check.class)
            .instructions("You check for fraud.")
            .inference(calling(), OPTIONS);

    assertThatThrownBy(told::build)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("1 outcome");
    assertThat(asking(second)).isNotNull();
  }

  /** As if a server died after the outcome was given and before its task was done. */
  @Test
  void an_outcome_that_is_delivered_again_changes_nothing() {
    var server = start();
    var held = gate();
    var child =
        child(
            server,
            _ -> {
              pass(held);
              return Samples.answer("clean");
            });
    var harness = parent(server, calling(ASK_A1), child);
    harness.tell(agent, "one");
    await().atMost(LIMIT).until(() -> openCalls() == 1 && owed() == 1);
    var childId = owingChild();
    var turn =
        new TurnId(
            database()
                .sql("SELECT turn FROM nessy_owed WHERE agent_type = ?")
                .param(childType.value())
                .query(Long.class)
                .single());
    var again = UUID.randomUUID();
    int added =
        database()
            .sql(
                """
                INSERT INTO pawl_task
                  (id, state_machine, instance_id, position, body, max_attempts,
                   attempt_timeout_ms, backoff_ms, backoff_multiplier, max_backoff_ms, created_at,
                   first_due_at, deadline, status, attempts_made, actionable_at)
                SELECT ?, state_machine, instance_id, position, ?, 100,
                   attempt_timeout_ms, backoff_ms, backoff_multiplier, max_backoff_ms, created_at,
                   first_due_at, now() + interval '2 days', 'PENDING', 0, now() + interval '1 day'
                FROM pawl_task WHERE instance_id = ? LIMIT 1
                """)
            .params(
                again,
                StoredJson.CODECS
                    .create(AgentTask.class)
                    .encode(new AgentTask.DeliverOutcome(turn)),
                childId.value().toString())
            .update();
    assertThat(added).isEqualTo(1);
    held.countDown();
    turns.atLeast(1);
    await().atMost(LIMIT).until(() -> owed() == 0 && Harnesses.openTasks(childId) == 1);
    await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);
    var before = history(harness);

    database().sql("UPDATE pawl_task SET actionable_at = now() WHERE id = ?").param(again).update();

    await().atMost(Duration.ofSeconds(5)).until(() -> Harnesses.openTasks(childId) == 0);
    assertThat(history(harness)).isEqualTo(before);
  }

  @Test
  void a_subagent_that_could_not_be_made_leaves_no_answer_shape_to_an_agent_that_is_told() {
    var server = start();
    var model =
        new InferenceProvider() {
          @Override
          public String vendor() {
            return "script";
          }

          @Override
          public void validate(InferenceOptions options) {
            if (options.answerSchema().isPresent()) {
              throw new IllegalArgumentException("this model takes no answer shape");
            }
          }

          @Override
          public InferenceResult infer(InferenceContext context, InferenceOptions options) {
            return Samples.answer("done");
          }

          @Override
          public InferenceResult infer(
              InferenceContext context, InferenceOptions options, InferenceNarrator narrator) {
            return infer(context, options);
          }
        };
    var settings =
        server
            .factory
            .harness(childType.value())
            .input(String.class)
            .instructions("You check for fraud.")
            .inference(model, OPTIONS);
    var subagent = settings.answer(Check.class).subagent("check_fraud", "Checks.");
    assertThatThrownBy(subagent::build).hasMessageContaining("no answer shape");

    assertThatCode(settings::build).doesNotThrowAnyException();
  }

  @Test
  void what_a_subagents_renderer_threw_is_logged_whole() {
    var root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    var level = root.getLevel();
    var logged = new ListAppender<ILoggingEvent>();
    logged.start();
    root.addAppender(logged);
    root.setLevel(Level.DEBUG);
    try {
      var server = start();
      var child =
          server
              .factory
              .harness(childType.value())
              .input(
                  Check.class,
                  input -> {
                    throw new IllegalStateException("cannot show " + input.order());
                  })
              .instructions("You check for fraud.")
              .inference(new ScriptedModel(_ -> Samples.answer("clean")), OPTIONS)
              .answer(String.class)
              .subagent("check_fraud", "Checks an order for fraud.")
              .build();
      parent(server, calling(check("f", "the-secret-order")), child).tell(agent, "one");
      turns.atLeast(1);

      assertThat(logged.list).isNotEmpty();
      assertThat(List.copyOf(logged.list))
          .filteredOn(event -> everything(event).contains("cannot show the-secret-order"))
          .extracting(ILoggingEvent::getLoggerName)
          .contains("org.jwcarman.pawl.TaskRunner");
    } finally {
      root.detachAppender(logged);
      root.setLevel(level);
    }
  }

  @Test
  void a_subagents_parent_hears_of_it_too() {
    var server = start();
    var child =
        server
            .factory
            .harness(childType.value())
            .input(
                Check.class,
                input -> {
                  throw new IllegalStateException("cannot show it");
                })
            .instructions("You check for fraud.")
            .inference(new ScriptedModel(_ -> Samples.answer("clean")), OPTIONS)
            .answer(String.class)
            .subagent("check_fraud", "Checks an order for fraud.")
            .build();

    parent(server, calling(ASK_A1), child).tell(agent, "one");

    assertThat(results())
        .containsExactly(ToolResult.failed(ASK_A1, "The other agent could not be asked."));
    assertThat(owed()).isZero();
    assertThat(openCalls()).isZero();
  }

  @Test
  void an_error_a_subagents_renderer_raises_is_logged_whole() {
    var root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    var level = root.getLevel();
    var logged = new ListAppender<ILoggingEvent>();
    logged.start();
    root.addAppender(logged);
    root.setLevel(Level.DEBUG);
    try {
      var server = start();
      var child =
          server
              .factory
              .harness(childType.value())
              .input(
                  Check.class,
                  input -> {
                    throw new AssertionError("cannot show " + input.order());
                  })
              .instructions("You check for fraud.")
              .inference(new ScriptedModel(_ -> Samples.answer("clean")), OPTIONS)
              .answer(String.class)
              .subagent("check_fraud", "Checks an order for fraud.")
              .build();
      parent(server, calling(check("f", "the-secret-order")), child).tell(agent, "one");
      turns.atLeast(1);

      assertThat(logged.list).isNotEmpty();
      assertThat(List.copyOf(logged.list))
          .filteredOn(event -> everything(event).contains("cannot show the-secret-order"))
          .extracting(ILoggingEvent::getLoggerName)
          .contains("org.jwcarman.pawl.TaskRunner");
    } finally {
      root.detachAppender(logged);
      root.setLevel(level);
    }
  }

  /** Everything an event would print. */
  private static String everything(ILoggingEvent event) {
    var text = new StringBuilder(event.getFormattedMessage());
    for (IThrowableProxy thrown = event.getThrowableProxy();
        thrown != null;
        thrown = thrown.getCause()) {
      text.append(' ').append(thrown.getMessage());
    }
    return text.toString();
  }
}
