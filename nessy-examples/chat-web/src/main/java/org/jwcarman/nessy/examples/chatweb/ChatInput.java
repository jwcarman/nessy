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

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jwcarman.nessy.api.block.Block;

/**
 * What a person says to the chat agent: some text, and any files they attached. An attachment's
 * {@code data} is base64, which is what the page's data URL carries after its comma.
 */
public record ChatInput(String text, List<Attachment> attachments) {

  /** One attached file; a blank or missing {@code name} means the file has none. */
  public record Attachment(String name, String mediaType, String data) {}

  public ChatInput {
    attachments = attachments == null ? List.of() : copyOfAttachments(attachments);
  }

  private static List<Attachment> copyOfAttachments(List<Attachment> attachments) {
    if (attachments.stream().anyMatch(Objects::isNull)) {
      throw new IllegalArgumentException("an attachment may not be null");
    }
    return List.copyOf(attachments);
  }

  /**
   * The text, then one media block per attachment. {@code Media} refuses what it cannot carry (a
   * bad media type, bad base64, a name that is too long) with an {@link IllegalArgumentException}.
   */
  List<Block.InputContent> blocks() {
    List<Block.InputContent> blocks = new ArrayList<>();
    blocks.add(new Block.Text(text));
    for (Attachment attachment : attachments) {
      if (attachment.mediaType() == null) {
        throw new IllegalArgumentException("an attachment needs a mediaType");
      }
      if (attachment.data() == null) {
        throw new IllegalArgumentException("an attachment needs data");
      }
      Optional<String> name =
          attachment.name() == null || attachment.name().isBlank()
              ? Optional.empty()
              : Optional.of(attachment.name());
      blocks.add(new Block.Media(attachment.mediaType(), attachment.data(), name));
    }
    return blocks;
  }
}
