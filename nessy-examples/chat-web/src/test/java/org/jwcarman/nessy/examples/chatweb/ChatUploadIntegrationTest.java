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
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.mimeo.MimeoDatabase;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.harness.HarnessFactory;
import org.jwcarman.varve.InferenceProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;

@Tag("container")
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "chat.provider=uploadModels")
@MimeoDatabase
class ChatUploadIntegrationTest {

  /** A 1x1 PNG, as the browser's data URL carries it after the comma. */
  private static final String PIXEL =
      "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==";

  /** Opens while a test lets a held turn go. */
  static final CountDownLatch RELEASE = new CountDownLatch(1);

  @TestConfiguration(proxyBeanMethods = false)
  static class ScriptedModelConfiguration {
    @Bean
    InferenceProvider uploadModels() {
      return ScriptedProvider.holding(Map.of("hold", RELEASE), "Noted.");
    }
  }

  @LocalServerPort private int port;
  @Autowired private HarnessFactory factory;

  private ChatClient chat() {
    return new ChatClient(port);
  }

  private static ChatInput.Attachment pixel(String name) {
    return new ChatInput.Attachment(name, "image/png", PIXEL);
  }

  @Nested
  class An_upload {

    @Test
    void an_upload_reaches_the_story_as_media() {
      ChatClient chat = chat();
      String agentId = UUID.randomUUID().toString();

      int status = chat.say(agentId, "what is this?", List.of(pixel("pixel.png")));

      assertThat(status).isEqualTo(202);
      await()
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(() ->
              assertThat(chat.state(agentId).texts())
                  .containsExactly("what is this?[image/png \"pixel.png\"]", "Noted."));
    }

    @Test
    void a_blank_file_name_is_no_name() {
      ChatClient chat = chat();
      String agentId = UUID.randomUUID().toString();

      int status = chat.say(agentId, "look", List.of(pixel("  ")));

      assertThat(status).isEqualTo(202);
      await()
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(() ->
              assertThat(chat.state(agentId).texts()).containsExactly("look[image/png]", "Noted."));
    }

    @Test
    void a_missing_file_name_is_no_name() {
      ChatClient chat = chat();
      String agentId = UUID.randomUUID().toString();

      int status = chat.say(agentId, "look", List.of(pixel(null)));

      assertThat(status).isEqualTo(202);
      await()
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(() ->
              assertThat(chat.state(agentId).texts()).containsExactly("look[image/png]", "Noted."));
    }

    @Test
    void an_attachment_media_refuses_is_a_bad_request_and_nothing_is_queued() {
      ChatClient chat = chat();
      String agentId = UUID.randomUUID().toString();
      ChatInput.Attachment bad = new ChatInput.Attachment("pixel.png", "png", PIXEL);

      int status = chat.say(agentId, "what is this?", List.of(bad));

      assertThat(status).isEqualTo(400);
      assertThat(chat.state(agentId).transcript()).isEmpty();
    }

    @Test
    void a_null_attachment_or_a_missing_field_is_a_bad_request_and_nothing_is_queued() {
      ChatClient chat = chat();
      String agentId = UUID.randomUUID().toString();

      int nullElement = chat.say(agentId, "look", Collections.singletonList(null));
      int noData =
          chat.say(agentId, "look", List.of(new ChatInput.Attachment("a.png", "image/png", null)));

      assertThat(nullElement).isEqualTo(400);
      assertThat(noData).isEqualTo(400);
      assertThat(chat.state(agentId).transcript()).isEmpty();
    }

    @Test
    void a_message_with_only_an_attachment_and_no_text_is_still_a_bad_request() {
      ChatClient chat = chat();

      int status = chat.say(UUID.randomUUID().toString(), "  ", List.of(pixel("pixel.png")));

      assertThat(status).isEqualTo(400);
    }
  }

  @Nested
  class Uploads_sent_while_the_agent_is_busy {

    @Test
    void are_batched_with_their_texts_joined_and_their_attachments_kept_in_order() {
      ChatClient chat = chat();
      String agentId = UUID.randomUUID().toString();
      assertThat(chat.say(agentId, "hold this")).isEqualTo(202);
      await()
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(() ->
              assertThat(
                      factory
                          .work()
                          .status(ChatConfiguration.TYPE, new AgentId(UUID.fromString(agentId)))
                          .turn())
                  .isPresent());

      assertThat(chat.say(agentId, "first", List.of(pixel("a.png")))).isEqualTo(202);
      assertThat(chat.say(agentId, "second", List.of(pixel("b.png")))).isEqualTo(202);
      RELEASE.countDown();

      await()
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(() ->
              assertThat(chat.state(agentId).texts())
                  .containsExactly(
                      "hold this",
                      "Noted.",
                      "first\n\nsecond[image/png \"a.png\"][image/png \"b.png\"]",
                      "Noted."));
    }
  }
}
