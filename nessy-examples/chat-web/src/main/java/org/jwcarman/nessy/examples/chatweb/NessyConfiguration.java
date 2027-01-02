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
package org.jwcarman.nessy.examples.chatweb;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.time.Duration;
import javax.sql.DataSource;
import org.jwcarman.codec.CodecFactory;
import org.jwcarman.codec.jackson.JacksonCodecFactory;
import org.jwcarman.nessy.harness.HarnessFactory;
import org.jwcarman.nessy.harness.observation.NessyMetrics;
import org.jwcarman.nessy.harness.observation.NessyTracing;
import org.jwcarman.nessy.narration.odyssey.AgentStreams;
import org.jwcarman.odyssey.core.Odyssey;
import org.jwcarman.odyssey.core.TtlPolicy;
import org.jwcarman.pawl.PawlTracing;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

/**
 * What a Nessy Spring Boot starter would supply: the harness factory, its metrics and traces, and
 * the agents' streams.
 */
@Configuration(proxyBeanMethods = false)
class NessyConfiguration {

  /** Ahead of Spring Boot's handlers, which are at 1000, because only one handler gets each. */
  private static final int BEFORE_SPRING_BOOT = 500;

  /**
   * A stream is kept for a day after its last event, so that a conversation can be picked up the
   * next morning.
   */
  private static final TtlPolicy KEPT =
      new TtlPolicy(Duration.ofDays(1), Duration.ofDays(1), Duration.ofHours(1));

  /** What the streams, and the agent's notes and plans, are written with. */
  @Bean
  CodecFactory codecs(JsonMapper mapper) {
    return new JacksonCodecFactory(mapper);
  }

  /**
   * The registry is the application's, which reports the agents' commands, tasks, tool calls and
   * turns. Varve's starter gives it to the providers, which report the model calls.
   */
  @Bean
  HarnessFactory harnessFactory(
      DataSource dataSource,
      PlatformTransactionManager transactions,
      ObservationRegistry observations) {
    return HarnessFactory.of(dataSource, transactions).observations(observations);
  }

  @Bean
  @Order(BEFORE_SPRING_BOOT)
  NessyMetrics nessyMetrics(MeterRegistry meters) {
    return new NessyMetrics(meters);
  }

  @Bean
  @Order(BEFORE_SPRING_BOOT)
  NessyTracing nessyTracing(Tracer tracer) {
    return new NessyTracing(tracer);
  }

  /** Links the traces of the agents' work. Varve's starter declares its own handlers. */
  @Bean
  @Order(BEFORE_SPRING_BOOT)
  PawlTracing pawlTracing(Tracer tracer, Propagator propagator) {
    return new PawlTracing(tracer, propagator);
  }

  /**
   * Starts the agents' work once every harness is built and before the web server takes requests,
   * and stops it after the web server has stopped.
   */
  @Bean
  SmartLifecycle harnessFactoryLifecycle(HarnessFactory factory) {
    return new FactoryLifecycle(factory);
  }

  @Bean
  AgentStreams agentStreams(Odyssey odyssey) {
    return new AgentStreams(odyssey, KEPT);
  }

  private static final class FactoryLifecycle implements SmartLifecycle {

    /** Below the web server's phases, so that it starts before them and stops after them. */
    private static final int PHASE = 0;

    private final HarnessFactory factory;
    private volatile boolean running;

    private FactoryLifecycle(HarnessFactory factory) {
      this.factory = factory;
    }

    @Override
    public void start() {
      factory.start();
      running = true;
    }

    @Override
    public void stop() {
      running = false;
      factory.close();
    }

    @Override
    public boolean isRunning() {
      return running;
    }

    @Override
    public int getPhase() {
      return PHASE;
    }

    /** A closed factory cannot start again, so a context that pauses leaves it running. */
    @Override
    public boolean isPauseable() {
      return false;
    }
  }
}
