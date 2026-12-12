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

import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.block.Block;

/**
 * ChatController.say answers 400 only for an IllegalArgumentException from blocks(); anything else
 * escapes as a 500. These pin that an attachment missing a field is the 400 kind.
 */
class ChatInputTest {

  @Test
  void an_attachment_with_no_media_type_is_refused_as_bad_input() {
    ChatInput input =
        new ChatInput("look", List.of(new ChatInput.Attachment("a.png", null, "AQID")));

    assertThatThrownBy(input::blocks).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void an_attachment_with_no_data_is_refused_as_bad_input() {
    ChatInput input =
        new ChatInput("look", List.of(new ChatInput.Attachment("a.png", "image/png", null)));

    assertThatThrownBy(input::blocks).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void a_null_attachment_is_refused_as_bad_input() {
    List<ChatInput.Attachment> attachments = Collections.singletonList(null);

    assertThatThrownBy(() -> new ChatInput("look", attachments))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void no_attachments_at_all_is_a_text_only_input() {
    assertThat(new ChatInput("look", null).blocks()).containsExactly(new Block.Text("look"));
  }
}
