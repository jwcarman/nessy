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

import io.micrometer.common.KeyValues;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Tokens;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.nessy.backend.event.ActionRequest;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.inference.Failure;
import org.jwcarman.pawl.Recorded;

/**
 * Reports a turn that is over to the application's registry, as one observation with the turn's own
 * times. It says what happened and nothing of what was said.
 *
 * <p>The names it puts in the observation's context are those that {@code NessyMetrics} and {@code
 * NessyTracing} read.
 */
final class TurnReport {

  private static final String AGENT_NAME = "gen_ai.agent.name";

  private final AgentType type;
  private final Bindings<?> bindings;
  private final ObservationRegistry registry;

  TurnReport(AgentType type, Bindings<?> bindings, ObservationRegistry registry) {
    this.type = type;
    this.bindings = bindings;
    this.registry = registry;
  }

  /**
   * @param turn a turn whose row has just been saved
   * @param history the agent's events, the turn's among them
   * @param novel whether the turn took a path that none had taken before
   */
  void report(AgentId agentId, EndedTurn turn, List<Recorded<AgentEvent>> history, boolean novel) {
    if (registry.isNoop()) {
      return;
    }
    var trajectory = turn.trajectory();
    var context = new Observation.Context();
    context.put("nessy.observation.turn.started", turn.startedAt());
    context.put("nessy.observation.turn.ended", turn.endedAt());
    context.put("nessy.observation.turn.inference_calls", Long.valueOf(turn.modelCalls()));
    context.put(
        "nessy.observation.turn.tool_calls",
        trajectory.rounds().stream().mapToLong(round -> round.calls().size()).sum());
    context.put("nessy.observation.turn.approvals", approvals(turn.turn(), history));
    var observation =
        Observation.createNotStarted("invoke_agent", () -> context, registry)
            .contextualName("invoke_agent " + type.value())
            .lowCardinalityKeyValue("gen_ai.operation.name", "invoke_agent")
            .lowCardinalityKeyValue(AGENT_NAME, type.value())
            .highCardinalityKeyValue("gen_ai.conversation.id", agentId.value().toString())
            .highCardinalityKeyValue("nessy.turn.outcome", trajectory.outcome().name())
            .highCardinalityKeyValue("nessy.trajectory.hash", trajectory.fingerprint().hash());
    errorType(turn, history)
        .ifPresent(error -> observation.lowCardinalityKeyValue("error.type", error));
    if (!turn.label().isBlank()) {
      observation.highCardinalityKeyValue("nessy.turn.label", turn.label());
    }
    typed(observation, context, "nessy.turn.id", turn.turn().value());
    typed(observation, context, "nessy.turn.rounds", (long) trajectory.rounds().size());
    typed(
        observation,
        context,
        "nessy.trajectory.version",
        (long) trajectory.fingerprint().version());
    typed(observation, context, "nessy.trajectory.novel", novel);
    var usage = usage(turn.turn(), history);
    sum(usage, Usage::inputTokens)
        .ifPresent(tokens -> typed(observation, context, "gen_ai.usage.input_tokens", tokens));
    sum(usage, Usage::outputTokens)
        .ifPresent(tokens -> typed(observation, context, "gen_ai.usage.output_tokens", tokens));
    observation.start().stop();
  }

  /** As text for whoever reads key values, and as it is for the span. */
  private static void typed(
      Observation observation, Observation.Context context, String name, Object value) {
    context.put(name, value);
    observation.highCardinalityKeyValue(name, String.valueOf(value));
  }

  /** What each of the turn's own model calls used, the failed and the retried ones too. */
  private static List<Usage> usage(TurnId turn, List<Recorded<AgentEvent>> history) {
    return history.stream()
        .map(Recorded::event)
        .<Usage>mapMulti((event, used) -> {
          switch (event) {
            case AgentEvent.InferenceAnswered e when e.turn().equals(turn) ->
                used.accept(e.usage());
            case AgentEvent.InferenceRefused e when e.turn().equals(turn) -> used.accept(e.usage());
            case AgentEvent.InferenceFailed e when e.turn().equals(turn) -> used.accept(e.usage());
            case AgentEvent.InferenceAttempted e when e.turn().equals(turn) ->
                used.accept(e.usage());
            case AgentEvent.ActionsRequested e when e.turn().equals(turn) -> used.accept(e.usage());
            default -> {
              // No model call of this turn.
            }
          }
        })
        .toList();
  }

  /** The sum of the counts that were reported, and none if no call reported one. */
  private static OptionalLong sum(List<Usage> usage, Function<Usage, Tokens> which) {
    return usage.stream()
        .map(which)
        .filter(Tokens::counted)
        .mapToLong(Tokens::orZero)
        .reduce(Long::sum);
  }

  /** A few words for why a turn did not answer, and none if it did. */
  private static Optional<String> errorType(EndedTurn turn, List<Recorded<AgentEvent>> history) {
    return history.stream()
        .map(Recorded::event)
        .filter(event -> event.seq().equals(turn.endingSeq()))
        .findFirst()
        .flatMap(TurnReport::errorType);
  }

  private static Optional<String> errorType(AgentEvent ending) {
    return switch (ending) {
      case AgentEvent.InferenceRefused _ -> Optional.of("refused");
      case AgentEvent.TurnStopped _ -> Optional.of("stopped");
      case AgentEvent.InferenceFailed failed ->
          Optional.of(
              switch (failed.failure()) {
                case Failure.Permanent _, Failure.Rejected _ -> "permanent";
                case Failure.Transient _ -> "transient";
                case Failure.Unknown _ -> "unknown";
              });
      default -> Optional.empty();
    };
  }

  /**
   * Each approval of the turn that was put off, from then to its decision. One of a tool that the
   * agent does not have is left out, so that only the agent's own tools are ever a tag.
   */
  private List<Map.Entry<KeyValues, Duration>> approvals(
      TurnId turn, List<Recorded<AgentEvent>> history) {
    var tools = new HashMap<CallId, ToolName>();
    var since = new HashMap<CallId, Instant>();
    var waited = new ArrayList<Map.Entry<KeyValues, Duration>>();
    for (Recorded<AgentEvent> recorded : history) {
      switch (recorded.event()) {
        case AgentEvent.ActionsRequested requested when requested.turn().equals(turn) ->
            requested.actions().stream()
                .map(ActionRequest.ToolCall.class::cast)
                .forEach(call -> tools.put(call.id(), call.name()));
        case AgentEvent.ApprovalDeferred deferred when deferred.turn().equals(turn) ->
            since.putIfAbsent(deferred.callId(), recorded.at());
        case AgentEvent.ToolApproved approved when approved.turn().equals(turn) ->
            decided(waited, tools, since, approved.callId(), "approved", recorded.at());
        case AgentEvent.ToolDenied denied when denied.turn().equals(turn) ->
            decided(waited, tools, since, denied.callId(), "denied", recorded.at());
        case AgentEvent.ToolFailed failed when failed.turn().equals(turn) ->
            decided(waited, tools, since, failed.callId(), "failed", recorded.at());
        default -> {
          // Nothing else says anything of an approval.
        }
      }
    }
    return waited;
  }

  private void decided(
      List<Map.Entry<KeyValues, Duration>> waited,
      Map<CallId, ToolName> tools,
      Map<CallId, Instant> since,
      CallId call,
      String answer,
      Instant at) {
    var from = since.remove(call);
    if (from == null || bindings.find(tools.get(call).value()).isEmpty()) {
      return;
    }
    var tags =
        KeyValues.of(
            AGENT_NAME,
            type.value(),
            "gen_ai.tool.name",
            tools.get(call).value(),
            "nessy.approval.answer",
            answer);
    waited.add(Map.entry(tags, Duration.between(from, at)));
  }
}
