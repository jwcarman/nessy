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

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler.FirstMatchingCompositeObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.micrometer.tracing.test.simple.SimpleTracer;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class ForeignObservationTest {

  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final SimpleTracer tracer = new SimpleTracer();

  /** Another library may well use the name that an agent's turn has. */
  private static Observation.Context foreign() {
    var context = new Observation.Context();
    context.setName("invoke_agent");
    return context;
  }

  @Test
  void neither_handler_takes_an_observation_that_is_not_Nessys() {
    assertThat(new NessyMetrics(meters).supportsContext(foreign())).isFalse();
    assertThat(new NessyTracing(tracer).supportsContext(foreign())).isFalse();
  }

  @Test
  void it_is_left_to_Micrometers_own() {
    var registry = ObservationRegistry.create();
    registry
        .observationConfig()
        .observationHandler(
            new FirstMatchingCompositeObservationHandler(
                new NessyTracing(tracer), new DefaultTracingObservationHandler(tracer)))
        .observationHandler(
            new FirstMatchingCompositeObservationHandler(
                new NessyMetrics(meters), DefaultMeterObservationHandler.builder(meters).build()));

    Observation.createNotStarted("invoke_agent", registry).start().stop();

    assertThat(meters.find("invoke_agent").timer()).isNotNull();
    assertThat(meters.find("gen_ai.invoke_agent.duration").meters()).isEmpty();
    assertThat(tracer.onlySpan().getName()).isEqualTo("invoke_agent");
  }
}
