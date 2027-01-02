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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.mimeo.MimeoDatabase;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.api.tool.ReplyOutcome;
import org.jwcarman.nessy.harness.HarnessFactory;
import org.jwcarman.varve.InferenceProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;

@Tag("container")
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "chat.provider=edgeModels")
@MimeoDatabase
class ChatApprovalEdgesIntegrationTest {

  private static final String EMAIL =
      "{\"to\":\"jim@example.com\",\"subject\":\"Dinner\",\"body\":\"Free?\"}";

  @TestConfiguration(proxyBeanMethods = false)
  static class EdgeConfiguration {
    /** Asks for the email in a turn whose input says "Email"; answers all else "Noted.". */
    @Bean
    InferenceProvider edgeModels() {
      return new ScriptedProvider(context -> {
        boolean wantsEmail = ScriptedProvider.said(context).contains("Email");
        if (wantsEmail && context.activeTurn().exchanges().isEmpty()) {
          return ScriptedProvider.asking("call-1", "send_email", EMAIL);
        }
        return ScriptedProvider.answer(wantsEmail ? "Sent." : "Noted.");
      });
    }
  }

  @LocalServerPort private int port;
  @Autowired private DataSourceProperties database;

  private ChatClient.Card asked(ChatClient chat, String agentId) {
    assertThat(chat.say(agentId, "Email Jim about dinner")).isEqualTo(202);
    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() -> assertThat(chat.state(agentId).approvals()).isNotEmpty());
    return chat.state(agentId).approvals().getFirst();
  }

  @Test
  void three_messages_sent_while_a_turn_waits_on_a_card_run_as_one_turn_after_the_answer() {
    ChatClient chat = new ChatClient(port);
    String agentId = UUID.randomUUID().toString();
    ChatClient.Card card = asked(chat, agentId);

    assertThat(chat.say(agentId, "alpha")).isEqualTo(202);
    assertThat(chat.say(agentId, "beta")).isEqualTo(202);
    assertThat(chat.say(agentId, "gamma")).isEqualTo(202);
    assertThat(chat.state(agentId).texts()).doesNotContain("alpha");
    assertThat(chat.decide(agentId, card.id(), "approve", "")).isEqualTo(202);

    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() ->
            assertThat(chat.state(agentId).texts())
                .containsSubsequence(
                    "Email Jim about dinner", "Sent.", "alpha\n\nbeta\n\ngamma", "Noted."));
    long userLines =
        chat.state(agentId).transcript().stream()
            .filter(line -> "user".equals(line.get("role")))
            .count();
    assertThat(userLines).isEqualTo(2);
    assertThat(chat.state(agentId).approvals()).isEmpty();
  }

  @Test
  void a_card_can_be_answered_from_a_second_application_context() {
    ChatClient chat = new ChatClient(port);
    String agentId = UUID.randomUUID().toString();
    ChatClient.Card card = asked(chat, agentId);

    try (ConfigurableApplicationContext second =
        new SpringApplicationBuilder(ChatWebApplication.class, EdgeConfiguration.class)
            .run(
                "--spring.main.web-application-type=none",
                "--chat.provider=edgeModels",
                "--spring.datasource.url=" + database.getUrl(),
                "--spring.datasource.username=" + database.getUsername(),
                "--spring.datasource.password=" + database.getPassword())) {
      HarnessFactory factory = second.getBean(HarnessFactory.class);

      ReplyOutcome outcome =
          factory
              .replies()
              .approve(
                  ChatConfiguration.TYPE,
                  new AgentId(UUID.fromString(agentId)),
                  IdempotencyKey.of(UUID.fromString(card.id())),
                  ApprovalResult.approved());

      assertThat(outcome).isInstanceOf(ReplyOutcome.Applied.class);
      await()
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(() -> assertThat(chat.state(agentId).texts()).contains("Sent."));
    }
  }

  @Test
  void two_answers_at_the_same_moment_to_one_card_are_one_202_and_one_409() throws Exception {
    ChatClient chat = new ChatClient(port);
    try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
      for (int round = 0; round < 5; round++) {
        String agentId = UUID.randomUUID().toString();
        ChatClient.Card card = asked(chat, agentId);
        CyclicBarrier together = new CyclicBarrier(2);
        List<Future<Integer>> answers = new ArrayList<>();
        for (String decision : List.of("approve", "deny")) {
          answers.add(
              pool.submit(() -> {
                together.await();
                return chat.decide(agentId, card.id(), decision, "no");
              }));
        }
        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> answer : answers) {
          statuses.add(answer.get());
        }
        statuses.sort(Comparator.naturalOrder());
        assertThat(statuses).containsExactly(202, 409);
        await()
            .atMost(Duration.ofSeconds(30))
            .untilAsserted(() -> assertThat(chat.state(agentId).approvals()).isEmpty());
      }
    }
  }
}
