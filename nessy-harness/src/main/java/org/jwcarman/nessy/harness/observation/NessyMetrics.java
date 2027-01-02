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
package org.jwcarman.nessy.harness.observation;

import io.micrometer.common.KeyValue;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.observation.MeterObservationHandler;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import java.time.Duration;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * Times each turn that is over and counts its model and tool calls, with the names and buckets that
 * OpenTelemetry's conventions have for an agent, and times each approval a person was waited for.
 * Micrometer's own handler would only know how long it took to report the turn.
 *
 * <p>Register it ahead of Micrometer's {@code DefaultMeterObservationHandler}, in the same {@link
 * ObservationHandler.FirstMatchingCompositeObservationHandler}. It leaves every observation that is
 * not Nessy's to that.
 */
public final class NessyMetrics implements MeterObservationHandler<Observation.Context> {

  private static final String AGENT = "gen_ai.invoke_agent.";

  private static final Duration[] TIMES =
      Stream.of(
              100L,
              250L,
              500L,
              1_000L,
              2_500L,
              5_000L,
              10_000L,
              30_000L,
              60_000L,
              120_000L,
              300_000L,
              600_000L,
              1_800_000L,
              3_600_000L,
              7_200_000L,
              21_600_000L,
              43_200_000L,
              86_400_000L)
          .map(Duration::ofMillis)
          .toArray(Duration[]::new);

  private static final double[] CALLS = {1, 2, 4, 8, 16, 32, 64, 128};

  private final MeterRegistry meters;

  public NessyMetrics(MeterRegistry meters) {
    this.meters = Objects.requireNonNull(meters, "meters");
  }

  @Override
  public boolean supportsContext(Observation.Context context) {
    return TurnContext.isTurn(context);
  }

  @Override
  public void onStop(Observation.Context context) {
    var tags = tags(context.getLowCardinalityKeyValues().stream());
    time(
        AGENT + "duration",
        tags,
        Duration.between(TurnContext.started(context), TurnContext.ended(context)));
    // The conventions do not have how the turn ended on the counts.
    var calls =
        tags(
            context.getLowCardinalityKeyValues().stream()
                .filter(it -> !it.getKey().equals("error.type")));
    count(AGENT + "inference_calls", TurnContext.inferenceCalls(context), calls);
    count(AGENT + "tool_calls", TurnContext.toolCalls(context), calls);
    TurnContext.approvals(context)
        .forEach(it -> time("nessy.approval", tags(it.getKey().stream()), it.getValue()));
  }

  private static Tags tags(Stream<KeyValue> values) {
    return Tags.of(values.map(it -> Tag.of(it.getKey(), it.getValue())).toList());
  }

  private void time(String name, Tags tags, Duration took) {
    Timer.builder(name).serviceLevelObjectives(TIMES).tags(tags).register(meters).record(took);
  }

  /**
   * With no base unit: the conventions' {@code {inference_call}} and {@code {tool_call}} annotate a
   * plain count, and as a base unit they would be part of the name that a Prometheus scrape shows.
   */
  private void count(String name, long calls, Tags tags) {
    DistributionSummary.builder(name)
        .serviceLevelObjectives(CALLS)
        .tags(tags)
        .register(meters)
        .record(calls);
  }
}
