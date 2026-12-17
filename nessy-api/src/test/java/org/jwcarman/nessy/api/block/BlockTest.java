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
package org.jwcarman.nessy.api.block;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.Codec;
import org.jwcarman.codec.jackson.JacksonCodecFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * The grammar's two jobs, tested where they are actually kept: what a block refuses to be, and what
 * it looks like once it is written down.
 *
 * <p>The positions themselves need no test. {@code Text} being legal in an input and {@code
 * ToolCall} not being legal in an answer are compile-time facts, and a test that asserted them
 * could only assert what had already compiled.
 */
class BlockTest {

  private final Codec<Block> codec =
      new JacksonCodecFactory(JsonMapper.builder().build()).create(Block.class);

  @Test
  void aCallWithoutAnIdCanNeverBeDischarged() {
    assertThatThrownBy(() -> new Block.ToolCall(" ", "lookup", "{}"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("id");
  }

  @Test
  void aCallWithoutANameNamesNothingToRun() {
    assertThatThrownBy(() -> new Block.ToolCall("call_1", "", "{}"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("name");
  }

  /**
   * Models emit broken JSON routinely, and that is a tool failure the model can be told about and
   * retry. A block that refused to exist would instead fail the whole turn in the adapter decoding
   * the response, which is the one place with no way to report it.
   */
  @Test
  void argumentsAreNotParsedSoMalformedOnesSurviveToBeReported() {
    Block.ToolCall call = new Block.ToolCall("call_1", "lookup", "{\"q\": ");
    assertThat(call.arguments()).isEqualTo("{\"q\": ");
  }

  /** Zero-argument tools are ordinary. Nothing here demands a property. */
  @Test
  void aCallWithNoArgumentsIsAnEmptyObject() {
    assertThat(new Block.ToolCall("call_1", "tell-me-a-joke", "{}").arguments()).isEqualTo("{}");
  }

  /**
   * The discriminator is a stored format: transcripts already on disk name it, so changing this
   * string is a migration and this assertion is the thing that says so out loud.
   */
  @Test
  void aCallIsStoredUnderItsOwnDiscriminator() {
    String json =
        new String(
            codec.encode(new Block.ToolCall("call_1", "lookup", "{\"q\":\"x\"}")),
            StandardCharsets.UTF_8);
    assertThat(json).contains("\"type\":\"tool-call\"");
  }

  @Test
  void aCallRoundTripsThroughStorageUnchanged() {
    Block.ToolCall call = new Block.ToolCall("call_1", "lookup", "{\"q\":\"x\"}");
    assertThat(codec.decode(codec.encode(call))).isEqualTo(call);
  }

  @Nested
  class Media {

    @Test
    void of_round_trips_bytes() {
      byte[] bytes = {1, 2, 3};
      assertThat(Block.Media.of("image/png", bytes).bytes()).isEqualTo(bytes);
    }

    @Test
    void data_is_standard_padded_base64() {
      assertThat(Block.Media.of("image/png", new byte[] {1, 2, 3, 4}).data()).isEqualTo("AQIDBA==");
    }

    @Test
    void two_medias_with_the_same_content_are_equal() {
      Block.Media first = Block.Media.of("image/png", new byte[] {1, 2, 3}, "x");
      Block.Media second = Block.Media.of("image/png", new byte[] {1, 2, 3}, "x");
      assertThat(first).isEqualTo(second).hasSameHashCodeAs(second);
    }

    @Test
    void bytes_returns_a_fresh_array() {
      Block.Media media = Block.Media.of("image/png", new byte[] {1, 2, 3});
      byte[] first = media.bytes();
      first[0] = 9;
      assertThat(media.bytes()).containsExactly(1, 2, 3);
    }

    @Test
    void the_media_type_is_lowercased() {
      assertThat(Block.Media.of("image/PNG", new byte[] {1}).mediaType()).isEqualTo("image/png");
    }

    @Test
    void a_media_type_must_be_type_slash_subtype() {
      for (String bad :
          new String[] {"png", "image/", "/png", "text/plain; charset=utf-8", " image/png"}) {
        assertThatThrownBy(() -> Block.Media.of(bad, new byte[] {1}))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("mediaType");
      }
    }

    @Test
    void a_null_media_type_or_data_or_name_is_refused() {
      assertThatThrownBy(() -> new Block.Media(null, "AQID", Optional.empty()))
          .isInstanceOf(NullPointerException.class)
          .hasMessageContaining("mediaType");
      assertThatThrownBy(() -> new Block.Media("image/png", null, Optional.empty()))
          .isInstanceOf(NullPointerException.class)
          .hasMessageContaining("data");
      assertThatThrownBy(() -> new Block.Media("image/png", "AQID", null))
          .isInstanceOf(NullPointerException.class)
          .hasMessageContaining("name");
    }

    @Test
    void data_must_be_non_empty_valid_padded_base64() {
      for (String bad : new String[] {"", "AQI", "AQ=D", "AQ\nID", "AQ-_", "A===", "AQID=AQI"}) {
        assertThatThrownBy(() -> new Block.Media("image/png", bad, Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("data");
      }
    }

    @Test
    void data_over_75_million_characters_is_refused() {
      String tooBig = "A".repeat(75_000_004);
      String biggestAllowed = "A".repeat(75_000_000);
      assertThatThrownBy(() -> new Block.Media("image/png", tooBig, Optional.empty()))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("data");
      assertThat(new Block.Media("image/png", biggestAllowed, Optional.empty()).data())
          .hasSize(75_000_000);
    }

    @Test
    void a_name_when_present_is_non_blank_and_at_most_200_characters() {
      String tooLong = "n".repeat(201);
      assertThatThrownBy(() -> Block.Media.of("image/png", new byte[] {1}, " "))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("name");
      assertThatThrownBy(() -> Block.Media.of("image/png", new byte[] {1}, tooLong))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("name");
      assertThat(Block.Media.of("image/png", new byte[] {1}, "n".repeat(200)).name()).isPresent();
      assertThat(Block.Media.of("image/png", new byte[] {1}).name()).isEmpty();
    }

    @Test
    void to_string_never_prints_the_data() {
      assertThat(Block.Media.of("application/pdf", new byte[2048], "q3-report").toString())
          .isEqualTo("Media[application/pdf \"q3-report\", 2048 bytes]");
      assertThat(Block.Media.of("image/png", new byte[] {1, 2, 3}).toString())
          .isEqualTo("Media[image/png, 3 bytes]");
    }

    @Test
    void to_string_sizes_data_with_two_padding_characters() {
      assertThat(Block.Media.of("image/png", new byte[] {1}).toString())
          .isEqualTo("Media[image/png, 1 bytes]");
    }

    @Test
    void media_is_stored_under_its_own_discriminator() {
      Block.Media named = Block.Media.of("image/png", new byte[] {1, 2, 3}, "x");
      Block.Media unnamed = Block.Media.of("image/png", new byte[] {1, 2, 3});
      String json = new String(codec.encode(named), StandardCharsets.UTF_8);
      assertThat(json)
          .contains("\"type\":\"media\"")
          .contains("\"mediaType\":\"image/png\"")
          .contains("\"data\":\"AQID\"")
          .contains("\"name\":\"x\"");
      assertThat(codec.decode(codec.encode(named))).isEqualTo(named);
      assertThat(codec.decode(codec.encode(unnamed))).isEqualTo(unnamed);
      assertThat(((Block.Media) codec.decode(codec.encode(unnamed))).name()).isEmpty();
    }

    @Test
    void a_stored_media_with_no_name_field_reads_back_unnamed() {
      byte[] json =
          "{\"type\":\"media\",\"mediaType\":\"image/png\",\"data\":\"AQID\"}"
              .getBytes(StandardCharsets.UTF_8);

      assertThat(codec.decode(json))
          .isEqualTo(new Block.Media("image/png", "AQID", Optional.empty()));
    }
  }
}
