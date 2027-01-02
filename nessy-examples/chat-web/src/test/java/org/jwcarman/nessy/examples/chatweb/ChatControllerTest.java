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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.UUID;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentStatus;
import org.jwcarman.nessy.api.AgentStatus.Activity;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.harness.TellHarness;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Turn;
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

  /** The status is read first and the turns after it, so the two can disagree. */
  @Nested
  class Whether_the_agent_is_working {

    private final TurnId turn = TurnId.of(1);

    private AgentStatus status(Activity activity, int queued, TurnId named) {
      return new AgentStatus(activity, queued, Optional.ofNullable(named), List.of(), 0);
    }

    private SequencedMap<TurnId, Turn> turns(Turn one) {
      return new LinkedHashMap<>(Map.of(turn, one));
    }

    private Turn unfinished() {
      return Turn.of("hello");
    }

    private Turn answered() {
      return unfinished().ended(new Turn.Result.Answered(List.of(new Block.Text("Hi."))));
    }

    @Test
    void a_turn_with_no_result_yet_is_work() {
      assertThat(ChatController.working(status(Activity.WORKING, 0, turn), turns(unfinished())))
          .isTrue();
      assertThat(ChatController.working(status(Activity.WAITING, 0, turn), turns(unfinished())))
          .isTrue();
    }

    @Test
    void a_turn_that_ended_after_the_status_was_read_is_not_work() {
      assertThat(ChatController.working(status(Activity.WORKING, 0, turn), turns(answered())))
          .isFalse();
    }

    @Test
    void an_ended_turn_with_more_waiting_behind_it_is_still_work() {
      assertThat(ChatController.working(status(Activity.WORKING, 1, turn), turns(answered())))
          .isTrue();
    }

    @Test
    void a_turn_that_started_after_the_status_was_read_is_left_for_the_page_to_follow() {
      assertThat(ChatController.working(status(Activity.IDLE, 0, null), turns(unfinished())))
          .isFalse();
    }
  }
}
