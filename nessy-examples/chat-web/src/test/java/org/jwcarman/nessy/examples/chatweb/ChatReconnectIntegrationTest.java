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

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "chat.provider=reconnectModels")
@MimeoDatabase
class ChatReconnectIntegrationTest {

  @TestConfiguration(proxyBeanMethods = false)
  static class ScriptedModelConfiguration {
    @Bean
    InferenceProvider reconnectModels() {
      return ScriptedModel.calls(
              "send_email",
              "{\"to\":\"jim@example.com\",\"subject\":\"Dinner\",\"body\":\"Free?\"}")
          .thenAnswers("Sent.");
    }
  }

  @LocalServerPort private int port;
  @Autowired private ChatTools.Email email;

  /** Reads frames until the named event, and returns "event id" pairs. */
  private List<String[]> readUntil(String agentId, String lastEventId, String last, Runnable then)
      throws Exception {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/api/agents/" + agentId + "/events"))
            .timeout(Duration.ofSeconds(30))
            .header("Accept", "text/event-stream");
    if (lastEventId != null) {
      request.header("Last-Event-ID", lastEventId);
    }
    List<String[]> seen = new ArrayList<>();
    try (HttpClient client = HttpClient.newHttpClient();
        ExecutorService pool = Executors.newSingleThreadExecutor()) {
      var response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
      then.run();
      BufferedReader lines =
          new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
      Future<?> reading =
          pool.submit(() -> {
            String id = null;
            String event = null;
            String line;
            while ((line = lines.readLine()) != null) {
              if (line.startsWith("id:")) {
                id = line.substring(3).trim();
              } else if (line.startsWith("event:")) {
                event = line.substring(6).trim();
              } else if (line.isEmpty() && event != null) {
                seen.add(new String[] {event, id});
                if (event.equals(last)) {
                  return null;
                }
                event = null;
              }
            }
            return null;
          });
      try {
        reading.get(30, java.util.concurrent.TimeUnit.SECONDS);
      } finally {
        response.body().close();
      }
    }
    return seen;
  }

  @Test
  void a_page_that_reconnects_hears_what_it_missed() throws Exception {
    ChatClient chat = new ChatClient(port);
    String agentId = UUID.randomUUID().toString();
    List<String[]> first =
        readUntil(
            agentId, null, "approval-requested", () -> chat.say(agentId, "Email Jim about dinner"));
    String lastSeen = first.getLast()[1];
    String card = chat.state(agentId).approvals().getFirst().id();
    assertThat(chat.decide(agentId, card, "approve", "")).isEqualTo(202);
    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() -> assertThat(chat.state(agentId).working()).isFalse());

    List<String[]> missed = readUntil(agentId, lastSeen, "turn-ended", () -> {});

    assertThat(missed.stream().map(frame -> frame[0]))
        .contains("tool-call-completed", "turn-ended")
        .doesNotContain("turn-started", "approval-requested");
  }

  @Test
  void a_key_of_another_agent_is_a_409_and_two_approvals_send_one_email() throws Exception {
    ChatClient chat = new ChatClient(port);
    String agentId = UUID.randomUUID().toString();
    assertThat(chat.say(agentId, "Email Jim about dinner")).isEqualTo(202);
    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() -> assertThat(chat.state(agentId).approvals()).isNotEmpty());
    String card = chat.state(agentId).approvals().getFirst().id();
    int before = email.sent().size();

    assertThat(chat.decide(UUID.randomUUID().toString(), card, "approve", "")).isEqualTo(409);
    assertThat(chat.state(agentId).approvals()).isNotEmpty();
    assertThat(email.sent()).hasSize(before);

    CyclicBarrier together = new CyclicBarrier(2);
    List<Integer> statuses = new ArrayList<>();
    try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
      List<Future<Integer>> answers = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        answers.add(
            pool.submit(() -> {
              together.await();
              return chat.decide(agentId, card, "approve", "");
            }));
      }
      for (Future<Integer> answer : answers) {
        statuses.add(answer.get());
      }
    }
    assertThat(statuses).containsExactlyInAnyOrder(202, 409);
    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() -> assertThat(chat.state(agentId).texts()).contains("Sent."));
    assertThat(email.sent()).hasSize(before + 1);
  }
}
