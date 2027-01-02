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
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.mimeo.MimeoDatabase;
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
    InferenceProvider scriptedModels() {
      return ScriptedProvider.holding(Map.of(), "Noted.");
    }
  }

  @LocalServerPort private int port;
  @Autowired private MeterRegistry meters;
  @Autowired private ObservationRegistry observations;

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
