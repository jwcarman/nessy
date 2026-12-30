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
import static org.jwcarman.nessy.harness.Harnesses.call;
import static org.jwcarman.nessy.harness.Harnesses.callingThenAnswering;
import static org.jwcarman.nessy.harness.Harnesses.running;
import static org.jwcarman.nessy.harness.Harnesses.tool;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.CallFailure;
import org.jwcarman.nessy.api.TellOutcome;
import org.jwcarman.nessy.api.tool.ApprovalEnricher;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.api.tool.ReplyOutcome;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.nessy.harness.ReturnFact.CustomerVerified;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.tool.annotation.AnnotatedTools;
import org.jwcarman.varve.tool.annotation.ToolMethod;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class ApprovalTest {

  private static final Block.ToolCall PAY = call("a", "pay");

  private final Turns turns = new Turns();
  private final AgentId agent = AgentId.random();
  private final AgentType type = Harnesses.freshType();
  private final AtomicInteger paid = new AtomicInteger();
  private final List<ApprovalRequest> inbox = new CopyOnWriteArrayList<>();

  /** Asks to pay when told to, and answers anything else. */
  private final ScriptedModel model =
      new ScriptedModel(context ->
          context.activeTurn().input().equals(List.of(new Block.Text("pay it")))
              ? callingThenAnswering(PAY).apply(context)
              : Samples.answer("done"));

  private TellHarnessFactory factory;

  @AfterEach
  void close() {
    factory.close();
  }

  private TellHarness<String> harness(Timing timing, Approver approver) {
    return harness(timing, approver, _ -> {});
  }

  private TellHarness<String> harness(Timing timing, Approver approver, ApprovalEnricher enricher) {
    factory = Harnesses.factory(timing);
    var pay =
        tool(
            "pay",
            it -> {
              paid.incrementAndGet();
              return ToolResult.of(it, "paid");
            });
    return factory.create(
        type,
        String.class,
        config ->
            config
                .instructions("You pay bills.")
                .inference(model, OPTIONS)
                .tools(pay, approver)
                .enricher(enricher)
                .whenTurnEnds(turns));
  }

  private TellHarness<String> harness(Approver approver) {
    return harness(QUICK, approver);
  }

  /** Puts the request where a person will see it. */
  private Approver askingAPerson() {
    return request -> {
      inbox.add(request);
      return Awaited.deferred();
    };
  }

  private ApprovalRequest theRequest() {
    await().atMost(LIMIT).until(() -> !inbox.isEmpty());
    return inbox.getFirst();
  }

  private ReplyOutcome answer(ApprovalRequest request, ApprovalResult result) {
    return factory.replies().approve(type, agent, request.idempotencyKey(), result);
  }

  private List<ToolResult> resultsOfTheTurn() {
    return turns.atLeast(1).getFirst().exchanges().getLast().results();
  }

  @Test
  void a_denied_call_never_runs_and_the_model_is_told_why() {
    var harness =
        harness(request -> Awaited.ready(ApprovalResult.deniedBy("Too expensive.", "dana")));

    harness.tell(agent, "pay it");

    assertThat(resultsOfTheTurn())
        .containsExactly(ToolResult.failed(PAY, "Not done: Too expensive."));
    assertThat(model.shown.getLast().activeTurn().exchanges().getLast().results())
        .containsExactly(ToolResult.failed(PAY, "Not done: Too expensive."));
    assertThat(paid).hasValue(0);
  }

  @Test
  void a_deferred_approval_waits_for_the_answer() {
    var harness = harness(askingAPerson());

    harness.tell(agent, "pay it");
    var request = theRequest();

    assertThat(request.agentType()).isEqualTo(type);
    assertThat(request.agentId()).isEqualTo(agent);
    assertThat(request.toolName()).isEqualTo(ToolName.of("pay"));
    assertThat(request.callId().value()).isEqualTo("a");
    assertThat(request.arguments()).isEqualTo("{}");
    assertThat(request.action()).isEqualTo("pay({})");
    assertThat(running(harness).state(agent)).isInstanceOf(AgentState.AwaitingActions.class);
    assertThat(paid).hasValue(0);
    assertThat(answer(request, ApprovalResult.approvedBy("dana")))
        .isEqualTo(new ReplyOutcome.Applied());
    assertThat(resultsOfTheTurn()).containsExactly(ToolResult.of(PAY, "paid"));
    assertThat(paid).hasValue(1);
  }

  @Test
  void a_second_answer_is_ignored() {
    var harness = harness(askingAPerson());

    harness.tell(agent, "pay it");
    var request = theRequest();
    answer(request, ApprovalResult.approved());

    assertThat(answer(request, ApprovalResult.approved())).isEqualTo(new ReplyOutcome.Ignored());
    turns.atLeast(1);
    assertThat(answer(request, ApprovalResult.approved())).isEqualTo(new ReplyOutcome.Ignored());
    assertThat(paid).hasValue(1);
  }

  @Test
  void nobody_answering_is_a_denial() {
    var impatient =
        new Timing(QUICK.attempt(), Duration.ofSeconds(2), QUICK.retryPauses(), QUICK.pollEvery());
    var harness = harness(impatient, askingAPerson());

    harness.tell(agent, "pay it");
    var request = theRequest();

    assertThat(resultsOfTheTurn()).containsExactly(ToolResult.failed(PAY, "Nobody approved it."));
    assertThat(answer(request, ApprovalResult.approved())).isEqualTo(new ReplyOutcome.Ignored());
    assertThat(paid).hasValue(0);
  }

  @Test
  void an_approver_that_fails_is_asked_again() {
    var asked = new AtomicInteger();
    var harness =
        harness(request -> {
          if (asked.incrementAndGet() == 1) {
            throw new IllegalStateException("the policy server is down");
          }
          return Awaited.ready(ApprovalResult.approved());
        });

    harness.tell(agent, "pay it");

    assertThat(resultsOfTheTurn()).containsExactly(ToolResult.of(PAY, "paid"));
    assertThat(asked).hasValue(2);
  }

  @Test
  void an_unknown_tool_is_denied() {
    factory = Harnesses.factory();
    var harness =
        factory.create(
            type,
            String.class,
            config ->
                config
                    .instructions("You pay bills.")
                    .inference(model, OPTIONS)
                    .whenTurnEnds(turns));

    harness.tell(agent, "pay it");

    assertThat(resultsOfTheTurn())
        .containsExactly(ToolResult.failed(PAY, "there is no tool named 'pay'"));
  }

  @Test
  void an_answer_in_a_transaction_that_rolls_back_was_never_given() {
    var harness = harness(askingAPerson());

    harness.tell(agent, "pay it");
    var request = theRequest();
    Harnesses.transactions()
        .executeWithoutResult(status -> {
          assertThat(answer(request, ApprovalResult.approved()))
              .isEqualTo(new ReplyOutcome.Applied());
          status.setRollbackOnly();
        });

    assertThat(running(harness).state(agent)).isInstanceOf(AgentState.AwaitingActions.class);
    assertThat(paid).hasValue(0);
    assertThat(answer(request, ApprovalResult.denied("No."))).isEqualTo(new ReplyOutcome.Applied());
    assertThat(turns.atLeast(1).getFirst().result())
        .contains(new Turn.Result.Answered(Samples.answer("done").content()));
    assertThat(paid).hasValue(0);
  }

  @Test
  void an_unknown_agent_type_is_refused() {
    harness(Approver.allow());
    var replies = factory.replies();
    var stranger = Harnesses.freshType();
    var result = ApprovalResult.approved();
    var key = IdempotencyKey.of(UUID.randomUUID());

    assertThatThrownBy(() -> replies.approve(stranger, agent, key, result))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void an_answer_after_the_deadline_is_ignored_even_before_the_expiry_is_noticed() {
    var seldom =
        new Timing(
            QUICK.attempt(), Duration.ofMillis(500), QUICK.retryPauses(), Duration.ofHours(1));
    var harness = harness(seldom, askingAPerson());

    harness.tell(agent, "pay it");
    var request = theRequest();
    await().atMost(LIMIT).until(() -> Instant.now().isAfter(request.deadline()));

    assertThat(answer(request, ApprovalResult.approved())).isEqualTo(new ReplyOutcome.Ignored());
    assertThat(paid).hasValue(0);
  }

  @Test
  void an_answered_approval_leaves_nothing_waiting() {
    var harness = harness(askingAPerson());

    harness.tell(agent, "pay it");
    var request = theRequest();
    await().atMost(LIMIT).until(() -> approvalDeferrals(harness) == 1);
    answer(request, ApprovalResult.approved());
    turns.atLeast(1);

    await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);
    assertThat(Harnesses.approvalTasks(agent)).isZero();
  }

  @Test
  void an_approval_answered_at_once_is_forgotten() {
    var harness = harness(Approver.allow());

    harness.tell(agent, "pay it");
    turns.atLeast(1);

    assertThat(Harnesses.approvalTasks(agent)).isZero();
  }

  @Test
  void an_approval_nobody_answers_is_forgotten() {
    var impatient =
        new Timing(QUICK.attempt(), Duration.ofSeconds(1), QUICK.retryPauses(), QUICK.pollEvery());
    var harness = harness(impatient, askingAPerson());

    harness.tell(agent, "pay it");
    turns.atLeast(1);

    assertThat(Harnesses.approvalTasks(agent)).isZero();
    assertThat(running(harness).events(agent))
        .filteredOn(AgentEvent.ToolFailed.class::isInstance)
        .extracting(event -> ((AgentEvent.ToolFailed) event).kind())
        .containsExactly(CallFailure.NOT_AUTHORISED);
  }

  @Test
  void an_answer_given_by_the_approver_before_it_says_it_will_come_later_is_applied() {
    var outcomes = new CopyOnWriteArrayList<ReplyOutcome>();
    var harness =
        harness(request -> {
          outcomes.add(answer(request, ApprovalResult.approved()));
          return Awaited.deferred();
        });

    harness.tell(agent, "pay it");

    assertThat(resultsOfTheTurn()).containsExactly(ToolResult.of(PAY, "paid"));
    await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);
    assertThat(outcomes).containsExactly(new ReplyOutcome.Applied());
    assertThat(paid).hasValue(1);
    assertThat(Harnesses.approvalTasks(agent)).isZero();
    assertThat(running(harness).events(agent))
        .noneMatch(AgentEvent.ApprovalDeferred.class::isInstance);
  }

  @Test
  void the_evidence_an_approver_was_shown_is_on_the_events() {
    var harness = harness(QUICK, askingAPerson(), request -> request.evidence("limit", "500"));

    harness.tell(agent, "pay it");
    var request = theRequest();
    await().atMost(LIMIT).until(() -> approvalDeferrals(harness) == 1);
    answer(request, ApprovalResult.approved());
    turns.atLeast(1);

    assertThat(running(harness).events(agent))
        .filteredOn(AgentEvent.ApprovalDeferred.class::isInstance)
        .extracting(
            event -> ((AgentEvent.ApprovalDeferred) event).evidence().get("limit").asString())
        .containsExactly("500");
    assertThat(running(harness).events(agent))
        .filteredOn(AgentEvent.ToolApproved.class::isInstance)
        .extracting(event -> ((AgentEvent.ToolApproved) event).evidence().get("limit").asString())
        .containsExactly("500");
  }

  @Test
  void the_evidence_of_an_approver_that_answers_at_once_is_on_the_event() {
    var harness = harness(QUICK, Approver.allow(), request -> request.evidence("limit", "500"));

    harness.tell(agent, "pay it");
    turns.atLeast(1);

    assertThat(running(harness).events(agent))
        .filteredOn(AgentEvent.ToolApproved.class::isInstance)
        .extracting(event -> ((AgentEvent.ToolApproved) event).evidence().get("limit").asString())
        .containsExactly("500");
  }

  @Test
  void an_approval_task_that_cannot_be_read_does_not_hold_up_the_turn_for_good() {
    var go = new CountDownLatch(1);
    var patience =
        new Timing(QUICK.attempt(), Duration.ofSeconds(2), QUICK.retryPauses(), QUICK.pollEvery());
    factory = Harnesses.factory(patience);
    var both = new ScriptedModel(callingThenAnswering(PAY, call("b", "read")));
    var slow =
        tool(
            "read",
            it -> {
              try {
                go.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return ToolResult.of(it, "found");
            });
    var harness =
        factory.create(
            type,
            String.class,
            config ->
                config
                    .instructions("You pay bills.")
                    .inference(both, OPTIONS)
                    .tools(Harnesses.echo("pay"), askingAPerson())
                    .tools(slow, Approver.allow())
                    .whenTurnEnds(turns));

    harness.tell(agent, "pay it");
    theRequest();
    await().atMost(LIMIT).until(() -> approvalDeferrals(harness) == 1);
    int spoiled =
        JdbcClient.create(Harnesses.anotherDataSource())
            .sql(
                "UPDATE pawl_task SET body = 'x' WHERE id IN"
                    + " (SELECT task_id FROM nessy_approval_task WHERE agent_id = ?)")
            .param(agent.value())
            .update();
    assertThat(spoiled).isEqualTo(1);
    await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 1);
    go.countDown();

    assertThat(resultsOfTheTurn()).hasSize(2);
    assertThat(running(harness).events(agent))
        .filteredOn(AgentEvent.ToolFailed.class::isInstance)
        .extracting(event -> ((AgentEvent.ToolFailed) event).kind())
        .containsExactly(CallFailure.NOT_AUTHORISED);
    assertThat(Harnesses.approvalTasks(agent)).isZero();
  }

  @Test
  void a_deferred_approval_can_be_answered_on_a_pool_whose_connections_do_not_commit() {
    try (var pool = Harnesses.pool()) {
      pool.setAutoCommit(false);
      factory = TellHarnessFactory.of(pool, new DataSourceTransactionManager(pool), QUICK);
      var harness =
          factory.create(
              type,
              String.class,
              config ->
                  config
                      .instructions("You pay bills.")
                      .inference(model, OPTIONS)
                      .tools(Harnesses.echo("pay"), askingAPerson())
                      .whenTurnEnds(turns));

      harness.tell(agent, "pay it");
      var request = theRequest();

      assertThat(answer(request, ApprovalResult.approved())).isEqualTo(new ReplyOutcome.Applied());
      assertThat(resultsOfTheTurn()).containsExactly(ToolResult.of(PAY, "pay done"));
      factory.close();
    }
  }

  @Test
  void one_transaction_can_approve_and_then_tell_while_another_thread_tells_the_same_agent() {
    var harness = harness(askingAPerson());
    harness.tell(agent, "pay it");
    var request = theRequest();
    var watcher = JdbcClient.create(Harnesses.anotherDataSource());

    try (ExecutorService elsewhere = Executors.newSingleThreadExecutor()) {
      var other =
          Harnesses.transactions()
              .execute(status -> {
                assertThat(answer(request, ApprovalResult.approved()))
                    .isEqualTo(new ReplyOutcome.Applied());
                var theirs =
                    CompletableFuture.supplyAsync(() -> harness.tell(agent, "two"), elsewhere);
                await()
                    .atMost(LIMIT)
                    .until(() ->
                        watcher
                                .sql(
                                    "SELECT count(*) FROM pg_locks"
                                        + " WHERE locktype = 'advisory' AND NOT granted")
                                .query(Integer.class)
                                .single()
                            > 0);
                assertThat(harness.tell(agent, "three")).isEqualTo(new TellOutcome.Accepted());
                return theirs;
              });

      assertThat(other).succeedsWithin(LIMIT).isEqualTo(new TellOutcome.Accepted());
    }
    assertThat(turns.atLeast(3)).hasSize(3);
    assertThat(paid).hasValue(1);
  }

  @Test
  void plain_enrichers_run_before_typed_ones() {
    var ran = new CopyOnWriteArrayList<String>();
    var enriched = new CopyOnWriteArrayList<ApprovalRequest>();
    var seen = new CopyOnWriteArrayList<AgentContext<ReturnFact>>();
    factory = Harnesses.factory();
    var harness =
        factory.create(
            type,
            String.class,
            config ->
                config
                    .instructions("You pay bills.")
                    .inference(model, OPTIONS)
                    .tools(Harnesses.echo("pay"), askingAPerson())
                    .whenTurnEnds(turns)
                    .enricher(request -> ran.add("first plain"))
                    .knowledge(
                        ReturnFact.class,
                        facts ->
                            facts
                                .factsFromInput(
                                    (input, context) -> context.establish(new CustomerVerified()))
                                .enricher((request, context) -> {
                                  ran.add("first typed");
                                  enriched.add(request);
                                  seen.add(context);
                                })
                                .enricher((request, context) -> ran.add("second typed")))
                    .enricher(request -> ran.add("second plain")));

    harness.tell(agent, "pay it");
    var request = theRequest();

    assertThat(ran).containsExactly("first plain", "second plain", "first typed", "second typed");
    assertThat(enriched).hasSize(1);
    assertThat(enriched.getFirst().idempotencyKey()).isEqualTo(request.idempotencyKey());
    var context = seen.getFirst();
    assertThat(context.agentId()).isEqualTo(agent);
    assertThat(context.turn()).isEqualTo(request.turn());
    assertThat(context.knowledge().all()).containsExactly(new CustomerVerified());
  }

  @Test
  void the_enrichers_of_a_tool_run_last_and_for_that_tool_alone() {
    var ran = new CopyOnWriteArrayList<String>();
    factory = Harnesses.factory();
    var both = new ScriptedModel(callingThenAnswering(PAY, call("b", "read")));
    var harness =
        factory.create(
            type,
            String.class,
            config ->
                config
                    .instructions("You pay bills.")
                    .inference(both, OPTIONS)
                    .tools(
                        Harnesses.echo("pay"),
                        Approver.allow(),
                        tools ->
                            tools
                                .enricher(request -> ran.add(request.toolName() + " first of pay"))
                                .enricher(
                                    request -> ran.add(request.toolName() + " second of pay")))
                    .tools(Harnesses.echo("read"), Approver.allow())
                    .whenTurnEnds(turns)
                    .knowledge(
                        ReturnFact.class,
                        facts ->
                            facts.enricher(
                                (request, context) -> ran.add(request.toolName() + " typed")))
                    .enricher(request -> ran.add(request.toolName() + " plain")));

    harness.tell(agent, "pay it");
    turns.atLeast(1);

    assertThat(ran)
        .filteredOn(line -> line.startsWith("pay"))
        .containsExactly("pay plain", "pay typed", "pay first of pay", "pay second of pay");
    assertThat(ran)
        .filteredOn(line -> line.startsWith("read"))
        .containsExactly("read plain", "read typed");
  }

  /** Works out a verdict from the evidence, and then acts on it, as a policy does. */
  private static final class Limit implements ApprovalEnricher, Approver {

    @Override
    public void enrich(ApprovalRequest request) {
      var risk = request.evidence("risk").orElseThrow().asString();
      request.evidence("limit.verdict", risk.equals("high") ? "ask" : "allow");
    }

    @Override
    public Awaited<ApprovalResult> approve(ApprovalRequest request) {
      return request
          .evidence("limit.verdict")
          .filter(verdict -> verdict.asString().equals("allow"))
          .map(_ -> Awaited.ready(ApprovalResult.approved()))
          .orElseGet(() -> Awaited.ready(ApprovalResult.denied("over the limit")));
    }
  }

  @Test
  void an_approver_that_is_also_an_enricher_of_its_tools_decides_on_what_it_worked_out() {
    var limit = new Limit();
    factory = Harnesses.factory();
    var harness =
        factory.create(
            type,
            String.class,
            config ->
                config
                    .instructions("You pay bills.")
                    .inference(model, OPTIONS)
                    .tools(
                        Harnesses.echo("pay"),
                        limit,
                        tools ->
                            tools
                                .enricher(request -> request.evidence("risk", "high"))
                                .enricher(limit))
                    .whenTurnEnds(turns));

    harness.tell(agent, "pay it");

    assertThat(resultsOfTheTurn())
        .containsExactly(ToolResult.failed(PAY, "Not done: over the limit"));
    assertThat(running(harness).events(agent))
        .filteredOn(AgentEvent.ToolDenied.class::isInstance)
        .extracting(
            event -> ((AgentEvent.ToolDenied) event).evidence().path("limit.verdict").asString())
        .containsExactly("ask");
  }

  @Test
  void an_enricher_that_keeps_failing_leaves_the_call_unapproved_and_the_approver_unasked() {
    var tried = new AtomicInteger();
    factory = Harnesses.factory();
    var harness =
        factory.create(
            type,
            String.class,
            config ->
                config
                    .instructions("You pay bills.")
                    .inference(model, OPTIONS)
                    .tools(Harnesses.echo("pay"), askingAPerson())
                    .whenTurnEnds(turns)
                    .enricher(request -> {
                      tried.incrementAndGet();
                      throw new IllegalStateException("the risk service is down");
                    }));

    harness.tell(agent, "pay it");

    assertThat(resultsOfTheTurn()).containsExactly(ToolResult.failed(PAY, "Nobody approved it."));
    assertThat(tried).hasValue(3);
    assertThat(inbox).isEmpty();
    assertThat(running(harness).events(agent))
        .filteredOn(AgentEvent.ToolFailed.class::isInstance)
        .extracting(event -> ((AgentEvent.ToolFailed) event).kind())
        .containsExactly(CallFailure.NOT_AUTHORISED);
    assertThat(Harnesses.approvalTasks(agent)).isZero();
  }

  @Test
  void a_typed_enricher_is_not_run_on_facts_that_cannot_be_read() {
    var enriched = new AtomicInteger();
    factory = Harnesses.factory();
    var harness =
        factory.create(
            type,
            String.class,
            config ->
                config
                    .instructions("You pay bills.")
                    .inference(model, OPTIONS)
                    .tools(Harnesses.echo("pay"), askingAPerson())
                    .whenTurnEnds(turns)
                    .knowledge(
                        ReturnFact.class,
                        facts -> facts.enricher((request, context) -> enriched.incrementAndGet())));
    JdbcClient.create(Harnesses.dataSource())
        .sql(
            "INSERT INTO nessy_fact (agent_type, agent_id, fact_type, body, turn,"
                + " established_at) VALUES (?, ?, 'Gone', ?, 1, 1)")
        .params(type.value(), agent.value(), "{}".getBytes(StandardCharsets.UTF_8))
        .update();

    harness.tell(agent, "pay it");

    assertThat(resultsOfTheTurn()).containsExactly(ToolResult.failed(PAY, "Nobody approved it."));
    assertThat(enriched).hasValue(0);
    assertThat(inbox).isEmpty();
  }

  /** What a customer said, and what was looked up. */
  sealed interface OrderFact {
    record OrderClaimed(String order) implements OrderFact {}

    record OrderConfirmed(String order) implements OrderFact {}
  }

  public static final class Orders {
    @ToolMethod("Finds an order by its number")
    public String find_order(ToolContext<OrderFact> context) {
      context.establish(new OrderFact.OrderConfirmed("A-1"));
      return "found A-1";
    }
  }

  @Test
  void a_return_is_denied_until_the_order_the_customer_claims_is_confirmed() {
    var refused = call("r1", "create_return");
    var lookUp = call("f", "find_order");
    var accepted = call("r2", "create_return");
    var returns =
        new ScriptedModel(context -> {
          var input = context.activeTurn().input();
          var wanted =
              input.equals(List.of(new Block.Text("return A-1")))
                  ? refused
                  : input.equals(List.of(new Block.Text("look it up"))) ? lookUp : accepted;
          return callingThenAnswering(wanted).apply(context);
        });
    Approver confirmedOnly =
        request ->
            Awaited.ready(
                request.evidence("order.confirmed").isPresent()
                    ? ApprovalResult.approved()
                    : ApprovalResult.denied("The order is not confirmed."));
    factory = Harnesses.factory();
    var harness =
        factory.create(
            type,
            String.class,
            config ->
                config
                    .instructions("You take returns.")
                    .inference(returns, OPTIONS)
                    .whenTurnEnds(turns)
                    .tools(Harnesses.echo("create_return"), confirmedOnly)
                    .tools(
                        AnnotatedTools.of(
                            new Orders(), tools -> tools.resolver(ToolContexts.resolver())),
                        Approver.allow())
                    .knowledge(
                        OrderFact.class,
                        facts ->
                            facts
                                .factsFromInput((input, context) -> {
                                  if (input.startsWith("return ")) {
                                    context.establish(
                                        new OrderFact.OrderClaimed(input.substring(7)));
                                  }
                                })
                                .enricher((request, context) -> {
                                  context
                                      .knowledge()
                                      .latest(OrderFact.OrderClaimed.class)
                                      .ifPresent(
                                          fact -> request.evidence("order.claimed", fact.order()));
                                  context
                                      .knowledge()
                                      .latest(OrderFact.OrderConfirmed.class)
                                      .ifPresent(fact ->
                                          request.evidence("order.confirmed", fact.order()));
                                })));

    harness.tell(agent, "return A-1");
    turns.atLeast(1);
    harness.tell(agent, "look it up");
    turns.atLeast(2);
    harness.tell(agent, "return it now");
    turns.atLeast(3);

    var denied =
        running(harness).events(agent).stream()
            .filter(AgentEvent.ToolDenied.class::isInstance)
            .map(AgentEvent.ToolDenied.class::cast)
            .toList();
    assertThat(denied).hasSize(1);
    assertThat(denied.getFirst().callId()).isEqualTo(CallId.of("r1"));
    assertThat(denied.getFirst().evidence().get("order.claimed").asString()).isEqualTo("A-1");
    assertThat(denied.getFirst().evidence().has("order.confirmed")).isFalse();
    var approved =
        running(harness).events(agent).stream()
            .filter(AgentEvent.ToolApproved.class::isInstance)
            .map(AgentEvent.ToolApproved.class::cast)
            .filter(event -> event.callId().equals(CallId.of("r2")))
            .toList();
    assertThat(approved).hasSize(1);
    assertThat(approved.getFirst().evidence().get("order.confirmed").asString()).isEqualTo("A-1");
  }

  @Test
  void an_answer_given_before_the_approver_returns_keeps_the_evidence() {
    factory = Harnesses.factory();
    Approver answersItself =
        request -> {
          factory
              .replies()
              .approve(type, agent, request.idempotencyKey(), ApprovalResult.approved());
          return Awaited.deferred();
        };
    var harness =
        factory.create(
            type,
            String.class,
            config ->
                config
                    .instructions("You pay bills.")
                    .inference(model, OPTIONS)
                    .tools(Harnesses.echo("pay"), answersItself)
                    .whenTurnEnds(turns)
                    .enricher(request -> request.evidence("risk", "high")));

    harness.tell(agent, "pay it");
    turns.atLeast(1);

    var approved =
        running(harness).events(agent).stream()
            .filter(AgentEvent.ToolApproved.class::isInstance)
            .map(AgentEvent.ToolApproved.class::cast)
            .toList();
    assertThat(approved).hasSize(1);
    assertThat(approved.getFirst().evidence().path("risk").asString()).isEqualTo("high");
  }

  @Test
  void a_retry_asks_with_the_evidence_that_was_gathered_first() {
    var gathered = new AtomicInteger();
    var harness =
        harness(
            QUICK,
            request -> {
              inbox.add(request);
              if (inbox.size() == 1) {
                throw new IllegalStateException("sent, then lost");
              }
              return Awaited.deferred();
            },
            request -> request.evidence("gathered", "no. " + gathered.incrementAndGet()));

    harness.tell(agent, "pay it");
    await().atMost(LIMIT).until(() -> approvalDeferrals(harness) == 1);
    answer(theRequest(), ApprovalResult.approved());
    turns.atLeast(1);

    assertThat(inbox)
        .extracting(request -> request.evidence("gathered").orElseThrow().asString())
        .containsExactly("no. 1", "no. 1");
    assertThat(evidenceOfTheApproval(harness).path("gathered").asString()).isEqualTo("no. 1");
    assertThat(gathered).hasValue(1);
  }

  @Test
  void the_evidence_is_on_the_failure_of_an_approver_that_keeps_failing() {
    var harness =
        harness(
            QUICK,
            _ -> {
              throw new IllegalStateException("the desk is closed");
            },
            request -> request.evidence("limit", "500"));

    harness.tell(agent, "pay it");
    turns.atLeast(1);

    assertThat(running(harness).events(agent))
        .filteredOn(AgentEvent.ToolFailed.class::isInstance)
        .extracting(event -> ((AgentEvent.ToolFailed) event).evidence().path("limit").asString())
        .containsExactly("500");
    assertThat(Harnesses.approvalTasks(agent)).isZero();
  }

  @Test
  void the_evidence_is_on_the_failure_of_an_approval_nobody_answers() {
    var impatient =
        new Timing(QUICK.attempt(), Duration.ofSeconds(2), QUICK.retryPauses(), QUICK.pollEvery());
    var harness = harness(impatient, askingAPerson(), request -> request.evidence("limit", "500"));

    harness.tell(agent, "pay it");
    turns.atLeast(1);

    assertThat(running(harness).events(agent))
        .filteredOn(AgentEvent.ToolFailed.class::isInstance)
        .extracting(event -> ((AgentEvent.ToolFailed) event).evidence().path("limit").asString())
        .containsExactly("500");
  }

  @Test
  void an_approver_cannot_add_evidence() {
    var refusals = new CopyOnWriteArrayList<RuntimeException>();
    var harness =
        harness(
            QUICK,
            request -> {
              try {
                request.evidence("mine", "yes");
              } catch (UnsupportedOperationException e) {
                refusals.add(e);
              }
              return Awaited.ready(ApprovalResult.approved());
            },
            request -> request.evidence("limit", "500"));

    harness.tell(agent, "pay it");
    turns.atLeast(1);

    assertThat(refusals).hasSize(1);
    assertThat(refusals.getFirst()).hasMessageContaining("ApprovalEnricher");
    assertThat(evidenceOfTheApproval(harness).propertyNames()).containsExactly("limit");
  }

  @Test
  void what_an_approver_does_to_a_part_of_the_evidence_is_not_saved() {
    var harness =
        harness(
            QUICK,
            request -> {
              ((ObjectNode) request.evidence("order").orElseThrow()).put("total", 1);
              return Awaited.ready(ApprovalResult.approved());
            },
            request ->
                request.evidence("order", JsonNodeFactory.instance.objectNode().put("total", 500)));

    harness.tell(agent, "pay it");
    turns.atLeast(1);

    assertThat(evidenceOfTheApproval(harness).path("order").path("total").asInt()).isEqualTo(500);
  }

  @Test
  void an_attempt_that_took_too_long_to_gather_asks_with_the_evidence_already_saved() {
    var first = new SlowFirst();
    var harness = harness(IMPATIENT, askingAPerson(), first);

    harness.tell(agent, "pay it");
    await().atMost(LIMIT).until(() -> approvalDeferrals(harness) == 1);
    first.finish();
    answer(theRequest(), ApprovalResult.approved());
    turns.atLeast(1);

    assertThat(inbox)
        .isNotEmpty()
        .allSatisfy(request ->
            assertThat(request.evidence("gathered").orElseThrow().asString()).isEqualTo("no. 2"));
    assertThat(evidenceOfTheApproval(harness).path("gathered").asString()).isEqualTo("no. 2");
  }

  @Test
  void an_attempt_that_took_too_long_to_gather_does_not_ask_about_a_decided_call() {
    var first = new SlowFirst();
    var harness = harness(IMPATIENT, askingAPerson(), first);

    harness.tell(agent, "pay it");
    await().atMost(LIMIT).until(() -> approvalDeferrals(harness) == 1);
    answer(theRequest(), ApprovalResult.approved());
    turns.atLeast(1);
    first.finish();

    await()
        .during(Duration.ofSeconds(1))
        .atMost(LIMIT)
        .until(() -> inbox.size() == 1 && Harnesses.approvalTasks(agent) == 0);
  }

  @Test
  void amounts_reach_the_approver_and_the_record_as_the_enricher_wrote_them() {
    var harness =
        harness(
            QUICK,
            askingAPerson(),
            request ->
                request
                    .evidence(
                        "large",
                        JsonNodeFactory.instance.numberNode(new BigDecimal("12345678901234567.89")))
                    .evidence(
                        "plain", JsonNodeFactory.instance.numberNode(new BigDecimal("500.00"))));

    harness.tell(agent, "pay it");
    var request = theRequest();
    answer(request, ApprovalResult.approved());
    turns.atLeast(1);

    assertThat(List.of(request.evidence(), evidenceOfTheApproval(harness)))
        .allSatisfy(evidence -> {
          assertThat(evidence.path("large").asString()).isEqualTo("12345678901234567.89");
          assertThat(evidence.path("plain").asString()).isEqualTo("500.00");
        });
  }

  private static final Timing IMPATIENT =
      new Timing(
          Duration.ofMillis(500), QUICK.approvalPatience(), QUICK.retryPauses(), QUICK.pollEvery());

  /** Gathers evidence, and the first time does not stop until it is told to. */
  private static final class SlowFirst implements ApprovalEnricher {

    private final AtomicInteger gathered = new AtomicInteger();
    private final CountDownLatch go = new CountDownLatch(1);
    private final CountDownLatch gone = new CountDownLatch(1);

    @Override
    public void enrich(ApprovalRequest request) {
      int time = gathered.incrementAndGet();
      if (time == 1) {
        waitWhateverHappens();
      }
      request.evidence("gathered", "no. " + time);
      if (time == 1) {
        gone.countDown();
      }
    }

    /** Pawl interrupts an attempt that has taken too long, and not everything stops for that. */
    private void waitWhateverHappens() {
      while (go.getCount() > 0) {
        try {
          go.await();
        } catch (InterruptedException _) {
          // Still waiting.
        }
      }
    }

    void finish() {
      go.countDown();
      await().atMost(LIMIT).until(() -> gone.getCount() == 0);
    }
  }

  private ObjectNode evidenceOfTheApproval(TellHarness<String> harness) {
    var approved =
        running(harness).events(agent).stream()
            .filter(AgentEvent.ToolApproved.class::isInstance)
            .map(AgentEvent.ToolApproved.class::cast)
            .toList();
    assertThat(approved).hasSize(1);
    return approved.getFirst().evidence();
  }

  private long approvalDeferrals(TellHarness<String> harness) {
    return running(harness).events(agent).stream()
        .filter(AgentEvent.ApprovalDeferred.class::isInstance)
        .count();
  }
}
