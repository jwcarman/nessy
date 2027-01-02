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

import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.mimeo.Mimeo;
import org.jwcarman.nessy.test.ScriptedModel;
import org.jwcarman.varve.InferenceProvider;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;

@Tag("container")
class ChatRestartIntegrationTest {

  @TestConfiguration(proxyBeanMethods = false)
  static class ScriptedModelConfiguration {
    @Bean
    InferenceProvider scriptedModels() {
      return ScriptedModel.calls(
              "send_email",
              "{\"to\":\"jim@example.com\",\"subject\":\"Dinner\",\"body\":\"Free?\"}")
          .thenAnswers("Sent.");
    }
  }

  private final Mimeo.Database database = Mimeo.newDatabase();

  private ConfigurableApplicationContext serve() {
    return new SpringApplicationBuilder(ChatWebApplication.class, ScriptedModelConfiguration.class)
        .run(
            "--server.port=0",
            "--chat.provider=scriptedModels",
            "--spring.datasource.url=" + database.url(),
            "--spring.datasource.username=" + database.username(),
            "--spring.datasource.password=" + database.password());
  }

  private static ChatClient chat(ConfigurableApplicationContext server) {
    return new ChatClient(
        server.getEnvironment().getRequiredProperty("local.server.port", Integer.class));
  }

  @Test
  void an_approval_waits_through_a_restart_and_can_be_given() {
    String agentId = UUID.randomUUID().toString();
    ChatClient.Card card;
    try (ConfigurableApplicationContext first = serve()) {
      ChatClient chat = chat(first);
      assertThat(chat.say(agentId, "Email Jim about dinner")).isEqualTo(202);
      await()
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(() -> assertThat(chat.state(agentId).approvals()).isNotEmpty());
      card = chat.state(agentId).approvals().getFirst();
    }

    try (ConfigurableApplicationContext second = serve()) {
      ChatClient chat = chat(second);
      assertThat(chat.state(agentId).approvals()).containsExactly(card);

      assertThat(chat.decide(agentId, card.id(), "approve", "")).isEqualTo(202);

      await()
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(() -> {
            assertThat(chat.state(agentId).texts()).contains("Sent.");
            assertThat(chat.state(agentId).working()).isFalse();
          });
      assertThat(second.getBean(ChatTools.Email.class).sent()).hasSize(1);
    }
  }

  /** The tests of Spring pause an application that they keep for later, and so may others. */
  @Test
  void a_paused_application_carries_on() {
    try (ConfigurableApplicationContext server = serve()) {
      server.pause();
      server.restart();
      ChatClient chat = chat(server);
      String agentId = UUID.randomUUID().toString();

      assertThat(chat.say(agentId, "Email Jim about dinner")).isEqualTo(202);

      await()
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(() -> assertThat(chat.state(agentId).approvals()).isNotEmpty());
    }
  }
}
