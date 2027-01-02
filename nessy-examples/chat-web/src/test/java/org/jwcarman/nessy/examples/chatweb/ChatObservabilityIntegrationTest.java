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

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.mimeo.MimeoDatabase;
import org.jwcarman.nessy.test.ScriptedModel;
import org.jwcarman.varve.InferenceProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "chat.provider=scriptedModels")
@MimeoDatabase
class ChatObservabilityIntegrationTest {

  @TestConfiguration(proxyBeanMethods = false)
  static class ScriptedModelConfiguration {
    @Bean
    SpanExporter exported() {
      return new Exported();
    }

    @Bean
    InferenceProvider scriptedModels() {
      return ScriptedModel.answers("Noted.");
    }
  }

  static final class Exported implements SpanExporter {
    final List<SpanData> spans = new CopyOnWriteArrayList<>();

    @Override
    public CompletableResultCode export(Collection<SpanData> batch) {
      spans.addAll(batch);
      return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode flush() {
      return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode shutdown() {
      return CompletableResultCode.ofSuccess();
    }
  }

  @Autowired private Exported exported;
  @LocalServerPort private int port;
  @Autowired private MeterRegistry meters;
  @Autowired private ObservationRegistry observations;

  @Test
  void the_span_of_a_turn_is_written_by_Nessys_handler_ahead_of_Boots() throws Exception {
    assertThat(new ChatClient(port).say(UUID.randomUUID().toString(), "hello")).isEqualTo(202);

    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() -> {
          var turns =
              exported.spans.stream().filter(s -> s.getName().equals("invoke_agent chat")).toList();
          assertThat(turns).isNotEmpty();
          assertThat(turns.getFirst().getAttributes().get(AttributeKey.longKey("nessy.turn.id")))
              .isNotNull();
        });
  }

  @Test
  void a_turn_of_the_chat_is_timed_and_its_calls_counted() throws Exception {
    assertThat(observations.isNoop()).isFalse();

    assertThat(new ChatClient(port).say(UUID.randomUUID().toString(), "hello")).isEqualTo(202);

    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() -> {
          var turns =
              meters.find("gen_ai.invoke_agent.duration").tag("gen_ai.agent.name", "chat").timer();
          assertThat(turns).isNotNull();
          assertThat(turns.count()).isPositive();
        });
    assertThat(meters.find("gen_ai.invoke_agent.inference_calls").summaries()).isNotEmpty();
    assertThat(meters.find("pawl.task").timers()).isNotEmpty();
  }
}
