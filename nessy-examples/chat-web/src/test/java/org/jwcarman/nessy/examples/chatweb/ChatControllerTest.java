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

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.harness.TellHarness;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class ChatControllerTest {

  @Test
  void a_fault_of_the_harness_is_not_answered_as_a_bad_request() {
    TellHarness<ChatInput> broken =
        (agentId, input) -> {
          throw new IllegalArgumentException("a fault inside");
        };
    MockMvc mvc = MockMvcBuilders.standaloneSetup(new ChatController(broken, null, null)).build();
    MockHttpServletRequestBuilder message =
        post("/api/agents/{id}/messages", UUID.randomUUID())
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"text\":\"hello\"}");

    // Nothing handles it, so the server answers 500.
    assertThatThrownBy(() -> mvc.perform(message))
        .hasRootCauseInstanceOf(IllegalArgumentException.class);
  }
}
