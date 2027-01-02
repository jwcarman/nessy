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
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.mimeo.MimeoDatabase;
import org.jwcarman.nessy.test.ScriptedModel;
import org.jwcarman.varve.InferenceProvider;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;

/**
 * A turn that ends without an answer ends in a system line in the state, and that line is how the
 * page tells such a turn from one still going when it reads the state after a reconnect.
 */
@Tag("container")
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "chat.provider=endingModels")
@MimeoDatabase
class ChatTurnEndingsIntegrationTest {

  @TestConfiguration(proxyBeanMethods = false)
  static class EndingModelConfiguration {
    @Bean
    InferenceProvider endingModels() {
      return ScriptedModel.of(context -> {
        String said = Scripts.said(context);
        if (said.contains("refuse")) {
          return ScriptedModel.refuses("policy");
        }
        if (said.contains("fail")) {
          return ScriptedModel.fails("the model is down");
        }
        return ScriptedModel.answers("Noted.");
      });
    }
  }

  @LocalServerPort private int port;

  private static Map<String, Object> lastLine(ChatClient.PageState state) {
    return state.transcript().getLast();
  }

  @Test
  void a_refused_turn_ends_in_a_system_line_and_no_answer() {
    ChatClient chat = new ChatClient(port);
    String agentId = UUID.randomUUID().toString();

    assertThat(chat.say(agentId, "please refuse")).isEqualTo(202);

    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() -> assertThat(chat.state(agentId).working()).isFalse());
    ChatClient.PageState state = chat.state(agentId);
    assertThat(state.texts()).containsExactly("please refuse", "the agent declined to answer");
    assertThat(lastLine(state)).containsEntry("role", "system");
  }

  @Test
  void a_failed_turn_ends_in_a_system_line_and_no_answer() {
    ChatClient chat = new ChatClient(port);
    String agentId = UUID.randomUUID().toString();

    assertThat(chat.say(agentId, "please fail")).isEqualTo(202);

    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() -> assertThat(chat.state(agentId).working()).isFalse());
    ChatClient.PageState state = chat.state(agentId);
    assertThat(state.texts()).hasSize(2).first().isEqualTo("please fail");
    // A turn that failed keeps no reason that an application can read.
    assertThat(state.texts().getLast()).isEqualTo("the agent could not answer");
    assertThat(lastLine(state)).containsEntry("role", "system");
  }
}
