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
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.QUICK;
import static org.jwcarman.nessy.harness.Harnesses.call;
import static org.jwcarman.nessy.harness.Harnesses.callingThenAnswering;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.CountAtBucket;
import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationHandler.FirstMatchingCompositeObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.micrometer.tracing.handler.PropagatingReceiverTracingObservationHandler;
import io.micrometer.tracing.handler.PropagatingSenderTracingObservationHandler;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelPropagator;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.micrometer.tracing.test.simple.SimpleSpan;
import io.micrometer.tracing.test.simple.SimpleTracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.CallFailure;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnDecision;
import org.jwcarman.nessy.api.TurnPolicy;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.nessy.backend.event.ActionRequest;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.harness.observation.NessyMetrics;
import org.jwcarman.nessy.harness.observation.NessyTracing;
import org.jwcarman.pawl.PawlTracing;
import org.jwcarman.pawl.Recorded;
import org.jwcarman.pawl.TaskContext;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.Usage;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

/** What is reported of each turn that is over, to an application's metrics and traces. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class TurnObservationTest {

  private static final String DURATION = "gen_ai.invoke_agent.duration";
  private static final String INFERENCE_CALLS = "gen_ai.invoke_agent.inference_calls";
  private static final String TOOL_CALLS = "gen_ai.invoke_agent.tool_calls";
  private static final String APPROVAL = "nessy.approval";

  /** The turn's row, as far as a span says what it says. */
  private record Row(Instant startedAt, Instant endedAt, String hash, boolean novel, long turn) {}

  private final HarnessFactory factory = Harnesses.factory();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final SimpleTracer tracer = new SimpleTracer();
  private final Harnesses.Turns turns = new Harnesses.Turns();
  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();

  @AfterEach
  void close() {
    factory.close();
  }

  private ObservationRegistry nessys() {
    var registry = ObservationRegistry.create();
    registry
        .observationConfig()
        .observationHandler(
            new FirstMatchingCompositeObservationHandler(
                new NessyTracing(tracer), new DefaultTracingObservationHandler(tracer)))
        .observationHandler(
            new FirstMatchingCompositeObservationHandler(
                new NessyMetrics(meters), DefaultMeterObservationHandler.builder(meters).build()));
    return registry;
  }

  private TellHarness<String> harness(HarnessFactory made, ScriptedModel model, Approver approver) {
    return harness(made, model, approver, TurnPolicy.calls(20, 25));
  }

  private TellHarness<String> harness(
      HarnessFactory made, ScriptedModel model, Approver approver, TurnPolicy policy) {
    return made.harness(type.value())
        .input(String.class)
        .instructions("You help.")
        .inference(model, OPTIONS)
        .tool(Harnesses.echo("lookup"), approver)
        .turnPolicy(policy)
        .listener(turns.of(made, type))
        .build();
  }

  private static Usage spent(int input, int output) {
    var none = OptionalInt.empty();
    return new Usage("some-model", OptionalInt.of(input), OptionalInt.of(output), none, none, none);
  }

  private static ScriptedModel looking() {
    return new ScriptedModel(callingThenAnswering(call("1", "lookup")));
  }

  /** Tells an agent, on a factory that reports, and waits for the turn to be reported. */
  private void takeATurn(ScriptedModel model, Approver approver, TurnPolicy policy) {
    factory.observations(nessys());
    harness(factory, model, approver, policy).tell(agent, "go");
    awaitReported(1);
  }

  private void awaitReported(int count) {
    await()
        .atMost(LIMIT)
        .until(() -> {
          var timers = meters.find(DURATION).tag("gen_ai.agent.name", type.value()).timers();
          return timers.stream().mapToLong(Timer::count).sum() >= count;
        });
  }

  private List<SimpleSpan> turnSpans() {
    return tracer.getSpans().stream()
        .filter(span -> ("invoke_agent " + type.value()).equals(span.getName()))
        .toList();
  }

  private List<Row> rows() {
    return JdbcClient.create(Harnesses.dataSource())
        .sql("SELECT * FROM nessy_agent_turn WHERE agent_type = ? ORDER BY turn_id")
        .param(type.value())
        .query((row, n) ->
            new Row(
                row.getObject("started_at", OffsetDateTime.class).toInstant(),
                row.getObject("ended_at", OffsetDateTime.class).toInstant(),
                row.getString("trajectory_hash"),
                row.getBoolean("novel"),
                row.getLong("turn_id")))
        .list();
  }

  private static Map<String, String> tags(Meter meter) {
    return meter.getId().getTags().stream()
        .collect(
            Collectors.toMap(
                io.micrometer.core.instrument.Tag::getKey,
                io.micrometer.core.instrument.Tag::getValue));
  }

  private Timer duration() {
    return meters.find(DURATION).tag("gen_ai.agent.name", type.value()).timer();
  }

  private DistributionSummary summary(String name) {
    return meters.find(name).tag("gen_ai.agent.name", type.value()).summary();
  }

  private static List<Double> seconds(Timer timer) {
    return Arrays.stream(timer.takeSnapshot().histogramCounts())
        .map(bucket -> bucket.bucket(TimeUnit.SECONDS))
        .toList();
  }

  private static final List<Double> TURN_SECONDS =
      List.of(
          0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0, 30.0, 60.0, 120.0, 300.0, 600.0, 1800.0, 3600.0,
          7200.0, 21600.0, 43200.0, 86400.0);

  @Nested
  class An_answered_turn {

    @Test
    void reports_how_long_it_took_and_what_it_called() {
      takeATurn(looking(), Approver.allow(), TurnPolicy.calls(20, 25));

      var row = rows().getFirst();
      var timer = duration();
      assertThat(tags(timer))
          .containsExactlyInAnyOrderEntriesOf(
              Map.of("gen_ai.operation.name", "invoke_agent", "gen_ai.agent.name", type.value()));
      assertThat(timer.count()).isOne();
      assertThat(timer.totalTime(TimeUnit.MICROSECONDS))
          .isEqualTo((double) ChronoUnit.MICROS.between(row.startedAt(), row.endedAt()));
      assertThat(seconds(timer)).containsExactlyElementsOf(TURN_SECONDS);

      var inferences = summary(INFERENCE_CALLS);
      var tools = summary(TOOL_CALLS);
      assertThat(inferences.totalAmount()).isEqualTo(2);
      assertThat(tools.totalAmount()).isEqualTo(1);
      assertThat(inferences.getId().getBaseUnit()).isNull();
      assertThat(tools.getId().getBaseUnit()).isNull();
      assertThat(
              Arrays.stream(tools.takeSnapshot().histogramCounts())
                  .map(CountAtBucket::bucket)
                  .toList())
          .containsExactly(1.0, 2.0, 4.0, 8.0, 16.0, 32.0, 64.0, 128.0);
      var expected =
          Map.of("gen_ai.operation.name", "invoke_agent", "gen_ai.agent.name", type.value());
      assertThat(tags(inferences)).containsExactlyInAnyOrderEntriesOf(expected);
      assertThat(tags(tools)).containsExactlyInAnyOrderEntriesOf(expected);
      assertThat(meters.find(APPROVAL).meters()).isEmpty();
    }

    @Test
    void has_no_usage_on_any_metric() {
      takeATurn(
          new ScriptedModel(
              _ -> new InferenceResult.Answer(List.of(new Block.Text("done")), spent(100, 10))),
          Approver.allow(),
          TurnPolicy.calls(20, 25));

      assertThat(meters.getMeters())
          .isNotEmpty()
          .noneMatch(meter -> meter.getId().getName().contains("usage"))
          .allSatisfy(
              meter -> assertThat(tags(meter).keySet()).noneMatch(key -> key.contains("usage")));
    }

    @Test
    void has_a_span_with_the_times_and_the_path_of_its_row() {
      takeATurn(looking(), Approver.allow(), TurnPolicy.calls(20, 25));

      var row = rows().getFirst();
      assertThat(turnSpans())
          .singleElement()
          .satisfies(span -> {
            assertThat(span.getKind()).isNull();
            assertThat(span.getStartTimestamp())
                .isEqualTo(row.startedAt().truncatedTo(ChronoUnit.MILLIS));
            assertThat(span.getTags())
                .containsEntry("gen_ai.operation.name", "invoke_agent")
                .containsEntry("gen_ai.agent.name", type.value())
                .containsEntry("gen_ai.conversation.id", agent.value().toString())
                .containsEntry("nessy.turn.id", String.valueOf(row.turn()))
                .containsEntry("nessy.turn.label", "String")
                .containsEntry("nessy.turn.outcome", "ANSWERED")
                .containsEntry("nessy.turn.rounds", "1")
                .containsEntry("nessy.trajectory.hash", row.hash())
                .containsEntry("nessy.trajectory.version", "1")
                .containsEntry("nessy.trajectory.novel", String.valueOf(row.novel()))
                .doesNotContainKey("error.type");
          });
    }

    @Test
    void on_a_path_taken_before_is_not_novel() {
      factory.observations(nessys());
      var harness = harness(factory, looking(), Approver.allow());
      harness.tell(agent, "go");
      awaitReported(1);
      harness.tell(agent, "again");
      awaitReported(2);

      assertThat(turnSpans())
          .extracting(span -> span.getTags().get("nessy.trajectory.novel"))
          .containsExactly("true", "false");
    }
  }

  @Nested
  class A_turn_that_did_not_answer {

    private void endsWith(String errorType, int inferenceCalls) {
      assertThat(tags(duration())).containsEntry("error.type", errorType);
      assertThat(tags(summary(INFERENCE_CALLS))).doesNotContainKey("error.type");
      assertThat(tags(summary(TOOL_CALLS))).doesNotContainKey("error.type");
      assertThat(summary(INFERENCE_CALLS).totalAmount()).isEqualTo(inferenceCalls);
      assertThat(turnSpans())
          .singleElement()
          .satisfies(span -> assertThat(span.getTags()).containsEntry("error.type", errorType));
    }

    private void takeATurn(ScriptedModel model) {
      TurnObservationTest.this.takeATurn(model, Approver.allow(), TurnPolicy.calls(20, 25));
    }

    @Test
    void was_refused() {
      takeATurn(new ScriptedModel(_ -> Samples.refusal()));

      endsWith("refused", 1);
      assertThat(summary(TOOL_CALLS).count()).isOne();
      assertThat(summary(TOOL_CALLS).totalAmount()).isZero();
    }

    @Test
    void failed_for_good() {
      takeATurn(new ScriptedModel(_ -> Samples.failure(InferenceResult.Failure.Kind.PERMANENT)));

      endsWith("permanent", 1);
    }

    @Test
    void failed_each_time_it_was_tried() {
      takeATurn(new ScriptedModel(_ -> Samples.failure(InferenceResult.Failure.Kind.TRANSIENT)));

      endsWith("transient", 3);
    }

    @Test
    void failed_in_a_way_nobody_knows() {
      takeATurn(new ScriptedModel(_ -> Samples.failure(InferenceResult.Failure.Kind.UNKNOWN)));

      endsWith("unknown", 3);
    }

    @Test
    void was_stopped() {
      TurnObservationTest.this.takeATurn(
          looking(), Approver.allow(), (stats, now) -> new TurnDecision.FailTurn("enough"));

      endsWith("stopped", 1);
    }
  }

  @Nested
  class A_turn_saved_again {

    /** As when Pawl performs the task once more, after the row was saved. */
    @Test
    void is_not_reported_again() {
      var history =
          List.of(
              new Recorded<AgentEvent>(1, Stories.NOW, Stories.started()),
              new Recorded<AgentEvent>(
                  2,
                  Stories.NOW.plusSeconds(2),
                  new AgentEvent.InferenceRefused(
                      Seq.of(2), Stories.TURN, "no", Stories.USAGE, Optional.empty())));
      var tasks = tasksWith(history);
      var task = new AgentTask.RecordTurn(Stories.TURN);
      var context =
          new TaskContext(agent.value().toString(), UUID.randomUUID().toString(), 1, Instant.MAX);

      tasks.perform(task, context);
      tasks.perform(task, context);

      assertThat(duration().count()).isOne();
      assertThat(duration().totalTime(TimeUnit.SECONDS)).isEqualTo(2);
      assertThat(summary(INFERENCE_CALLS).count()).isOne();
      assertThat(summary(TOOL_CALLS).count()).isOne();
      assertThat(turnSpans()).hasSize(1);
    }

    private AgentTasks tasksWith(List<Recorded<AgentEvent>> history) {
      var config =
          new BuilderSteps.Chosen<String, Void>().instructions("Hi.").inference(looking(), OPTIONS);
      var bindings = Bindings.of(config.offers());
      var jdbc = new JdbcTemplate(Harnesses.dataSource());
      var transactions = Harnesses.transactions();
      var codecs = Codecs.plain(type);
      var backlog = new Backlog(jdbc, codecs);
      return new AgentTasks(
          type,
          config,
          bindings,
          QUICK,
          new Tables(
              backlog,
              new Contents(jdbc, codecs, transactions),
              new ApprovalTasks(jdbc, codecs, transactions),
              new Owed(jdbc, codecs),
              new TurnRows(jdbc, type, transactions)),
          AgentKnowledge.of(config, null, bindings, jdbc, codecs),
          new SubagentCalls(jdbc, type, transactions, backlog, Map.of(), id -> null),
          new Agents(
              id -> null,
              id -> history,
              id -> {},
              (id, command, ifRecorded) -> {},
              id -> {},
              (id, turn) -> {}),
          new Audience(type, List.of()),
          transactions,
          nessys());
    }
  }

  @Nested
  class An_approval_a_person_was_waited_for {

    private final List<ApprovalRequest> asked = new CopyOnWriteArrayList<>();

    private final Approver deferring =
        request -> {
          asked.add(request);
          return Awaited.deferred();
        };

    private void waitedFor(Consumer<ApprovalRequest> reply) {
      factory.observations(nessys());
      harness(factory, looking(), deferring).tell(agent, "go");
      await().atMost(LIMIT).until(() -> !asked.isEmpty());
      reply.accept(asked.getFirst());
      awaitReported(1);
    }

    private Timer approval(String answer) {
      return meters.find(APPROVAL).tag("nessy.approval.answer", answer).timer();
    }

    private void answered(ApprovalRequest request, ApprovalResult result) {
      factory.replies().approve(type, agent, request.idempotencyKey(), result);
    }

    private void wasReported(String answer) {
      var timer = approval(answer);
      assertThat(timer.count()).isOne();
      assertThat(tags(timer))
          .containsExactlyInAnyOrderEntriesOf(
              Map.of(
                  "gen_ai.agent.name",
                  type.value(),
                  "gen_ai.tool.name",
                  "lookup",
                  "nessy.approval.answer",
                  answer));
      assertThat(seconds(timer)).containsExactlyElementsOf(TURN_SECONDS);
      assertThat(timer.totalTime(TimeUnit.NANOSECONDS))
          .isPositive()
          .isLessThanOrEqualTo(duration().totalTime(TimeUnit.NANOSECONDS));
      assertThat(meters.find(APPROVAL).meters()).hasSize(1);
      assertThat(tracer.getSpans()).extracting(SimpleSpan::getName).doesNotContain(APPROVAL);
    }

    @Test
    void and_approved() {
      waitedFor(request -> answered(request, ApprovalResult.approved()));

      wasReported("approved");
    }

    @Test
    void and_denied() {
      waitedFor(request -> answered(request, ApprovalResult.denied("No.")));

      wasReported("denied");
    }

    @Test
    void and_never_answered() {
      var impatient =
          new Timing(
              QUICK.attempt(), Duration.ofSeconds(2), QUICK.retryPauses(), QUICK.pollEvery());
      try (var server = Harnesses.server(impatient)) {
        server.factory.observations(nessys());
        harness(server.factory, looking(), deferring).tell(agent, "go");
        awaitReported(1);
      }

      wasReported("failed");
      assertThat(approval("failed").totalTime(TimeUnit.SECONDS)).isGreaterThan(1);
    }
  }

  @Nested
  class Several_approvals_in_one_turn {

    private Recorded<AgentEvent> at(long seconds, AgentEvent event) {
      return new Recorded<>(
          Math.toIntExact(event.seq().value()), Stories.NOW.plusSeconds(seconds), event);
    }

    @Test
    void are_each_timed_from_when_first_put_off() {
      var first = CallId.of("call-0");
      var second = CallId.of("call-1");
      var unknown = CallId.of("call-2");
      var turn = Stories.TURN;
      var keys =
          List.of(
              IdempotencyKey.of(new UUID(1, 1)),
              IdempotencyKey.of(new UUID(1, 2)),
              IdempotencyKey.of(new UUID(1, 3)),
              IdempotencyKey.of(new UUID(1, 4)));
      List<ActionRequest> asked =
          List.of(
              new ActionRequest.ToolCall(first, ToolName.of("lookup"), "Look", keys.get(0)),
              new ActionRequest.ToolCall(second, ToolName.of("lookup"), "Look", keys.get(1)),
              new ActionRequest.ToolCall(unknown, ToolName.of("made_up"), "Make", keys.get(2)));
      var until = Stories.NOW.plusSeconds(1000);
      var none = Optional.<String>empty();
      var history =
          List.of(
              at(0, Stories.started()),
              at(
                  1,
                  new AgentEvent.ActionsRequested(
                      Seq.of(2), turn, Stories.ANSWER, asked, Stories.USAGE, Optional.empty())),
              at(
                  10,
                  new AgentEvent.ApprovalDeferred(
                      Seq.of(3), turn, first, until, Stories.evidence(), keys.get(0))),
              at(
                  11,
                  new AgentEvent.ApprovalDeferred(
                      Seq.of(4), turn, second, until, Stories.evidence(), keys.get(1))),
              at(
                  12,
                  new AgentEvent.ApprovalDeferred(
                      Seq.of(5), turn, unknown, until, Stories.evidence(), keys.get(2))),
              // Asked again.
              at(
                  20,
                  new AgentEvent.ApprovalDeferred(
                      Seq.of(6), turn, first, until, Stories.evidence(), keys.get(0))),
              at(
                  40,
                  new AgentEvent.ToolApproved(
                      Seq.of(7), turn, first, none, Stories.evidence(), keys.get(0))),
              at(
                  61,
                  new AgentEvent.ToolDenied(
                      Seq.of(8), turn, second, "no", none, Stories.evidence(), keys.get(1))),
              at(
                  70,
                  new AgentEvent.ToolFailed(
                      Seq.of(9),
                      turn,
                      unknown,
                      CallFailure.PAST_DEADLINE,
                      "late",
                      Optional.empty(),
                      Stories.evidence(),
                      keys.get(2))),
              at(
                  75,
                  new AgentEvent.ToolSucceeded(
                      Seq.of(10), turn, first, Stories.ANSWER, "ok", keys.get(0))),
              // A later request may use a call id again.
              at(
                  76,
                  new AgentEvent.ActionsRequested(
                      Seq.of(11),
                      turn,
                      Stories.ANSWER,
                      List.of(
                          new ActionRequest.ToolCall(
                              first, ToolName.of("lookup"), "Look", keys.get(3))),
                      Stories.USAGE,
                      Optional.empty())),
              at(
                  80,
                  new AgentEvent.ApprovalDeferred(
                      Seq.of(12), turn, first, until, Stories.evidence(), keys.get(3))),
              at(
                  380,
                  new AgentEvent.ToolFailed(
                      Seq.of(13),
                      turn,
                      first,
                      CallFailure.NOT_AUTHORISED,
                      "late",
                      Optional.empty(),
                      Stories.evidence(),
                      keys.get(3))),
              at(
                  400,
                  new AgentEvent.InferenceAnswered(
                      Seq.of(14), turn, Stories.ANSWER, false, Stories.USAGE, Optional.empty())));

      tasksWith(history)
          .perform(
              new AgentTask.RecordTurn(turn),
              new TaskContext(
                  agent.value().toString(), UUID.randomUUID().toString(), 1, Instant.MAX));

      assertThat(meters.find(APPROVAL).timers())
          .extracting(
              t -> t.getId().getTag("gen_ai.tool.name"),
              t -> t.getId().getTag("nessy.approval.answer"),
              Timer::count,
              t -> t.totalTime(TimeUnit.SECONDS))
          .containsExactlyInAnyOrder(
              tuple("lookup", "approved", 1L, 30.0),
              tuple("lookup", "denied", 1L, 50.0),
              tuple("lookup", "failed", 1L, 300.0));
    }

    private AgentTasks tasksWith(List<Recorded<AgentEvent>> history) {
      var config =
          new BuilderSteps.Chosen<String, Void>().instructions("Hi.").inference(looking(), OPTIONS);
      config.tool(Harnesses.echo("lookup"), Approver.allow());
      var bindings = Bindings.of(config.offers());
      var jdbc = new JdbcTemplate(Harnesses.dataSource());
      var transactions = Harnesses.transactions();
      var codecs = Codecs.plain(type);
      var backlog = new Backlog(jdbc, codecs);
      return new AgentTasks(
          type,
          config,
          bindings,
          QUICK,
          new Tables(
              backlog,
              new Contents(jdbc, codecs, transactions),
              new ApprovalTasks(jdbc, codecs, transactions),
              new Owed(jdbc, codecs),
              new TurnRows(jdbc, type, transactions)),
          AgentKnowledge.of(config, null, bindings, jdbc, codecs),
          new SubagentCalls(jdbc, type, transactions, backlog, Map.of(), id -> null),
          new Agents(
              id -> null,
              id -> history,
              id -> {},
              (id, command, ifRecorded) -> {},
              id -> {},
              (id, turn) -> {}),
          new Audience(type, List.of()),
          transactions,
          nessys());
    }
  }

  @Nested
  class Without_Nessys_handlers {

    @Test
    void a_turn_ends_with_its_answer_with_Micrometers_own() {
      var registry = ObservationRegistry.create();
      registry
          .observationConfig()
          .observationHandler(new DefaultTracingObservationHandler(tracer))
          .observationHandler(DefaultMeterObservationHandler.builder(meters).build());
      factory.observations(registry);

      harness(factory, looking(), Approver.allow()).tell(agent, "go");

      assertThat(turns.atLeast(1).getFirst().exchanges()).hasSize(1);
      await().atMost(LIMIT).until(() -> meters.find("invoke_agent").timer() != null);
      assertThat(meters.find(DURATION).meters()).isEmpty();
    }

    @Test
    void a_turn_ends_with_its_answer_with_no_registry() {
      harness(factory, looking(), Approver.allow()).tell(agent, "go");

      assertThat(turns.atLeast(1).getFirst().exchanges()).hasSize(1);
      await().atMost(LIMIT).until(() -> !rows().isEmpty());
    }
  }

  @Nested
  class What_OpenTelemetry_gets {

    private final List<SpanData> ended = new CopyOnWriteArrayList<>();

    private record Ended(List<SpanData> spans) implements SpanProcessor {

      @Override
      public void onStart(Context parent, ReadWriteSpan span) {
        // Only its end matters.
      }

      @Override
      public boolean isStartRequired() {
        return false;
      }

      @Override
      public void onEnd(ReadableSpan span) {
        spans.add(span.toSpanData());
      }

      @Override
      public boolean isEndRequired() {
        return true;
      }
    }

    /** The handlers of an application that traces with OpenTelemetry. */
    private ObservationRegistry openTelemetry(SdkTracerProvider provider) {
      var otel = provider.get("nessy");
      var bridge = new OtelTracer(otel, new OtelCurrentTraceContext(), _ -> {});
      var propagator =
          new OtelPropagator(
              ContextPropagators.create(W3CTraceContextPropagator.getInstance()), otel);
      var tracing = ObservationRegistry.create();
      tracing
          .observationConfig()
          .observationHandler(
              new FirstMatchingCompositeObservationHandler(
                  new PawlTracing(bridge, propagator),
                  new NessyTracing(bridge),
                  new PropagatingReceiverTracingObservationHandler<>(bridge, propagator),
                  new PropagatingSenderTracingObservationHandler<>(bridge, propagator),
                  new DefaultTracingObservationHandler(bridge)));
      return tracing;
    }

    private SpanData named(String name) {
      return ended.stream().filter(span -> span.getName().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void has_the_status_of_an_error_when_the_turn_did_not_answer() {
      try (var provider = SdkTracerProvider.builder().addSpanProcessor(new Ended(ended)).build()) {
        factory.observations(openTelemetry(provider));
        harness(factory, new ScriptedModel(_ -> Samples.refusal()), Approver.allow())
            .tell(agent, "go");
        var name = "invoke_agent " + type.value();
        await()
            .atMost(LIMIT)
            .until(() -> ended.stream().anyMatch(span -> span.getName().equals(name)));

        assertThat(named(name).getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
      }
    }

    private List<SpanData> turnsOf(ScriptedModel model, int turns) {
      var harness = harness(factory, model, Approver.allow());
      var name = "invoke_agent " + type.value();
      for (var turn = 1; turn <= turns; turn++) {
        harness.tell(agent, "go");
        var wanted = turn;
        await()
            .atMost(LIMIT)
            .until(
                () -> ended.stream().filter(span -> span.getName().equals(name)).count() >= wanted);
      }
      return ended.stream().filter(span -> span.getName().equals(name)).toList();
    }

    @Test
    void has_the_usage_of_its_own_calls_the_failed_ones_too() {
      var none = OptionalInt.empty();
      var results =
          new ConcurrentLinkedQueue<InferenceResult>(
              List.of(
                  new InferenceResult.Failure(
                      InferenceResult.Failure.Kind.TRANSIENT, "down", spent(100, 10)),
                  new InferenceResult.ToolCalls(List.of(call("1", "lookup")), spent(200, 20)),
                  // Says how much it read and not how much it wrote.
                  new InferenceResult.Answer(
                      List.of(new Block.Text("done")),
                      new Usage("some-model", OptionalInt.of(5), none, none, none, none)),
                  new InferenceResult.Answer(List.of(new Block.Text("done")), spent(7, 3)),
                  Samples.answer("done")));
      try (var provider = SdkTracerProvider.builder().addSpanProcessor(new Ended(ended)).build()) {
        factory.observations(openTelemetry(provider));

        var turns = turnsOf(new ScriptedModel(_ -> results.remove()), 3);

        var input = AttributeKey.longKey("gen_ai.usage.input_tokens");
        var output = AttributeKey.longKey("gen_ai.usage.output_tokens");
        assertThat(turns)
            .extracting(
                turn -> turn.getAttributes().get(input), turn -> turn.getAttributes().get(output))
            .containsExactly(tuple(305L, 30L), tuple(7L, 3L), tuple(null, null));
        assertThat(turns.getLast().getAttributes().asMap().keySet())
            .isNotEmpty()
            .noneMatch(key -> key.getKey().startsWith("gen_ai.usage."));
        assertThat(turns.getFirst().getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
      }
    }

    @Test
    void says_nothing_of_why_in_the_status_of_an_error() {
      try (var provider = SdkTracerProvider.builder().addSpanProcessor(new Ended(ended)).build()) {
        factory.observations(openTelemetry(provider));

        var turn = turnsOf(new ScriptedModel(_ -> Samples.refusal()), 1).getFirst();

        assertThat(turn.getStatus().getDescription()).isEmpty();
        assertThat(turn.getEvents())
            .singleElement()
            .satisfies(event ->
                assertThat(event.getAttributes().get(AttributeKey.stringKey("exception.message")))
                    .isNull());
      }
    }

    @Test
    void is_a_span_in_the_trace_of_the_turns_calls_with_numbers_as_numbers() {
      try (var provider = SdkTracerProvider.builder().addSpanProcessor(new Ended(ended)).build()) {
        factory.observations(openTelemetry(provider));
        harness(factory, looking(), Approver.allow()).tell(agent, "go");
        var name = "invoke_agent " + type.value();
        await()
            .atMost(LIMIT)
            .until(() -> ended.stream().anyMatch(span -> span.getName().equals(name)));

        var row = rows().getFirst();
        var turn = named(name);
        assertThat(turn.getKind()).isEqualTo(SpanKind.INTERNAL);
        assertThat(turn.getStartEpochNanos())
            .isEqualTo(ChronoUnit.NANOS.between(Instant.EPOCH, row.startedAt()));
        assertThat(turn.getEndEpochNanos())
            .isEqualTo(ChronoUnit.NANOS.between(Instant.EPOCH, row.endedAt()));
        var attributes = turn.getAttributes();
        assertThat(attributes.get(AttributeKey.longKey("nessy.turn.id"))).isEqualTo(row.turn());
        assertThat(attributes.get(AttributeKey.longKey("nessy.turn.rounds"))).isEqualTo(1);
        assertThat(attributes.get(AttributeKey.longKey("nessy.trajectory.version"))).isEqualTo(1);
        assertThat(attributes.get(AttributeKey.booleanKey("nessy.trajectory.novel")))
            .isEqualTo(row.novel());
        assertThat(turn.getTraceId()).isEqualTo(named("execute_tool lookup").getTraceId());
        assertThat(ended.stream().filter(span -> span.getSpanId().equals(turn.getParentSpanId())))
            .singleElement()
            .extracting(SpanData::getName)
            .isEqualTo("perform RecordTurn");
      }
    }
  }
}
