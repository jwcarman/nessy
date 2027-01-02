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
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.mimeo.MimeoDatabase;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.harness.HarnessFactory;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.ToolDescriptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;

@Tag("container")
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "chat.provider=scriptedModels")
@MimeoDatabase
class ChatTurnsIntegrationTest {

  /** Each opens when a test lets its held turn go. */
  static final CountDownLatch RELEASE = new CountDownLatch(1);

  static final CountDownLatch BUSY = new CountDownLatch(1);

  /** Every context the model was shown, in the order it was asked. */
  static final List<InferenceContext> SHOWN = new CopyOnWriteArrayList<>();

  @TestConfiguration(proxyBeanMethods = false)
  static class ScriptedModelConfiguration {
    @Bean
    InferenceProvider scriptedModels() {
      InferenceProvider scripted =
          ScriptedProvider.holding(Map.of("hold this", RELEASE, "stay busy", BUSY), "Noted.");
      return new ScriptedProvider(context -> {
        SHOWN.add(context);
        return scripted.infer(context, null);
      });
    }
  }

  @LocalServerPort private int port;
  @Autowired private HarnessFactory factory;

  private ChatClient chat() {
    return new ChatClient(port);
  }

  private static long userLines(ChatClient.PageState state) {
    return state.transcript().stream().filter(line -> "user".equals(line.get("role"))).count();
  }

  private void awaitATurnOf(String agentId) {
    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() ->
            assertThat(factory.work().status(ChatConfiguration.TYPE, agentIdOf(agentId)).turn())
                .isPresent());
  }

  @Test
  void a_message_is_accepted_at_once_and_answered_on_the_stream_and_in_the_transcript()
      throws Exception {
    ChatClient chat = chat();
    String agentId = UUID.randomUUID().toString();
    List<String> seen = new CopyOnWriteArrayList<>();
    HttpResponse<InputStream> stream =
        HttpClient.newHttpClient()
            .send(
                HttpRequest.newBuilder(
                        URI.create(
                            "http://localhost:" + port + "/api/agents/" + agentId + "/events"))
                    .header("Accept", "text/event-stream")
                    .build(),
                HttpResponse.BodyHandlers.ofInputStream());
    Thread reader =
        Thread.ofVirtual()
            .start(() -> {
              try (BufferedReader lines =
                  new BufferedReader(
                      new InputStreamReader(stream.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = lines.readLine()) != null) {
                  if (line.startsWith("event:")) {
                    seen.add(line.substring("event:".length()).trim());
                  }
                }
              } catch (IOException _) {
                // The test is over and the stream was closed under the reader.
              }
            });

    assertThat(chat.say(agentId, "hello")).isEqualTo(202);

    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() -> assertThat(seen).contains("turn-ended"));
    assertThat(seen).contains("turn-started");
    assertThat(chat.state(agentId).texts()).containsExactly("hello", "Noted.");
    stream.body().close();
    reader.join(Duration.ofSeconds(5));
  }

  @Test
  void the_notebook_and_plan_tools_are_offered_once_each() {
    ChatClient chat = chat();
    String agentId = UUID.randomUUID().toString();
    assertThat(chat.say(agentId, "what can you do")).isEqualTo(202);
    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() -> assertThat(chat.state(agentId).texts()).contains("Noted."));

    InferenceContext asked =
        SHOWN.stream()
            .filter(context -> "what can you do".equals(ScriptedProvider.said(context)))
            .findFirst()
            .orElseThrow();

    assertThat(asked.tools())
        .extracting(ToolDescriptor::name)
        .containsOnlyOnce("remember", "revise", "recall", "forget", "update_plan", "days_until");
  }

  @Test
  void messages_sent_during_a_turn_are_batched_into_one_turn_in_the_order_they_arrived() {
    ChatClient chat = chat();
    String agentId = UUID.randomUUID().toString();
    assertThat(chat.say(agentId, "hold this")).isEqualTo(202);
    awaitATurnOf(agentId);

    assertThat(chat.say(agentId, "first extra")).isEqualTo(202);
    assertThat(chat.say(agentId, "second extra")).isEqualTo(202);
    RELEASE.countDown();

    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() ->
            assertThat(chat.state(agentId).texts())
                .containsExactly("hold this", "Noted.", "first extra\n\nsecond extra", "Noted."));
    assertThat(userLines(chat.state(agentId))).isEqualTo(2);
    assertThat(chat.state(agentId).transcript().stream().map(line -> line.get("turn")).distinct())
        .hasSize(2);
  }

  @Test
  void messages_sent_while_it_works_are_one_turn() {
    ChatClient chat = chat();
    String agentId = UUID.randomUUID().toString();
    assertThat(chat.say(agentId, "stay busy")).isEqualTo(202);
    awaitATurnOf(agentId);
    int shownBefore = SHOWN.size();

    assertThat(chat.say(agentId, "one more")).isEqualTo(202);
    assertThat(chat.say(agentId, "and another")).isEqualTo(202);
    assertThat(chat.say(agentId, "and a third")).isEqualTo(202);
    BUSY.countDown();

    String together = "one more\n\nand another\n\nand a third";
    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() ->
            assertThat(chat.state(agentId).texts())
                .containsExactly("stay busy", "Noted.", together, "Noted."));
    assertThat(SHOWN.stream().skip(shownBefore).map(ScriptedProvider::said))
        .filteredOn(said -> said.contains("one more"))
        .containsExactly(together);
  }

  @Test
  void a_message_sent_to_an_idle_agent_starts_its_own_turn() {
    ChatClient chat = chat();
    String agentId = UUID.randomUUID().toString();
    assertThat(chat.say(agentId, "one")).isEqualTo(202);
    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() -> assertThat(chat.state(agentId).texts()).contains("Noted."));

    assertThat(chat.say(agentId, "two")).isEqualTo(202);

    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() ->
            assertThat(chat.state(agentId).texts())
                .containsExactly("one", "Noted.", "two", "Noted."));
    assertThat(userLines(chat.state(agentId))).isEqualTo(2);
  }

  private static AgentId agentIdOf(String id) {
    return new AgentId(UUID.fromString(id));
  }

  @Test
  void the_tools_are_offered_once_each() {
    ChatClient chat = chat();
    String agentId = UUID.randomUUID().toString();
    assertThat(chat.say(agentId, "hello")).isEqualTo(202);
    await().atMost(Duration.ofSeconds(30)).until(() -> !SHOWN.isEmpty());

    List<String> offered = SHOWN.getFirst().tools().stream().map(ToolDescriptor::name).toList();

    assertThat(offered).isNotEmpty().containsOnlyOnce("days_until", "send_email");
  }

  @Test
  void a_message_with_no_text_is_a_400() {
    ChatClient chat = chat();

    int status = chat.say(UUID.randomUUID().toString(), null);

    assertThat(status).isEqualTo(400);
  }

  @Test
  void a_message_of_only_blanks_is_a_400() {
    ChatClient chat = chat();

    int status = chat.say(UUID.randomUUID().toString(), "   ");

    assertThat(status).isEqualTo(400);
  }

  @Test
  void an_id_that_is_not_one_is_a_400() {
    assertThat(chat().get("/api/agents/not-a-uuid")).isEqualTo(400);
  }

  @Test
  void no_approvals_stream_endpoint_remains() {
    // The path still reads as an approval key for a POST, so a GET is a 405 rather than a 404;
    // what matters is that nothing answers it with a stream.
    assertThat(chat().get("/api/agents/" + UUID.randomUUID() + "/approvals/events")).isEqualTo(405);
  }
}
