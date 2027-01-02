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
package org.jwcarman.nessy.harness;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Stringifier;
import org.slf4j.LoggerFactory;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class InputLabelsTest {

  private static final AgentType TYPE = new AgentType("desk");
  private static final String SECRET = "the-secret-input";
  private static final AgentId AGENT = AgentId.random();

  private final Logger logger = (Logger) LoggerFactory.getLogger(InputLabels.class);
  private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

  @BeforeEach
  void listen() {
    logged.start();
    logger.addAppender(logged);
  }

  @AfterEach
  void forget() {
    logger.detachAppender(logged);
  }

  private static <I> InputLabels<I> labelled(Stringifier<I> label) {
    return new InputLabels<>(TYPE, Optional.of(label));
  }

  /** The one warning there is, as it is printed, with nothing thrown beside it. */
  private String warning() {
    assertThat(logged.list).hasSize(1);
    var event = logged.list.getFirst();
    assertThat(event.getLevel()).isEqualTo(Level.WARN);
    assertThat(event.getThrowableProxy()).isNull();
    return event.getFormattedMessage();
  }

  @Nested
  class With_no_label_given {

    @Test
    void an_input_is_called_by_its_simple_class_name_and_nothing_is_said() {
      var labels = new InputLabels<Object>(TYPE, Optional.empty());

      assertThat(labels.of(AGENT, "hello")).isEqualTo("String");
      assertThat(logged.list).isEmpty();
    }

    @Test
    void an_anonymous_class_is_called_by_its_full_name() {
      Object anonymous = new Object() {};
      var labels = new InputLabels<Object>(TYPE, Optional.empty());

      assertThat(labels.of(AGENT, anonymous))
          .isNotBlank()
          .isEqualTo(anonymous.getClass().getName());
    }
  }

  @Nested
  class With_a_label_given {

    @Test
    void its_text_is_the_label() {
      InputLabels<String> labels = labelled(said -> "greeting");

      assertThat(labels.of(AGENT, "hello")).isEqualTo("greeting");
      assertThat(logged.list).isEmpty();
    }

    @Test
    void two_lines_become_one() {
      InputLabels<String> labels = labelled(said -> "invoice:\n  price-variance");

      assertThat(labels.of(AGENT, "hello")).isEqualTo("invoice: price-variance");
    }

    @Test
    void three_hundred_characters_become_the_first_253_and_dots() {
      InputLabels<String> labels = labelled(said -> "x".repeat(300));

      assertThat(labels.of(AGENT, "hello")).isEqualTo("x".repeat(253) + "...");
    }

    @Test
    void one_that_throws_gives_the_class_name_and_warns_with_what_was_thrown() {
      InputLabels<String> labels =
          labelled(said -> {
            throw new IllegalStateException("cannot label " + said);
          });

      assertThat(labels.of(AGENT, SECRET)).isEqualTo("String");
      assertThat(logged.list)
          .singleElement()
          .satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage())
                .contains("desk", AGENT.value().toString())
                .doesNotContain(SECRET);
            assertThat(event.getThrowableProxy().getMessage()).isEqualTo("cannot label " + SECRET);
          });
    }

    @Test
    void one_that_says_null_gives_the_class_name_and_a_warning() {
      InputLabels<String> labels = labelled(said -> null);

      assertThat(labels.of(AGENT, SECRET)).isEqualTo("String");
      assertThat(warning()).contains("desk", AGENT.value().toString()).doesNotContain(SECRET);
    }

    @Test
    void one_that_says_blank_gives_the_class_name_and_a_warning() {
      InputLabels<String> labels = labelled(said -> " \n ");

      assertThat(labels.of(AGENT, SECRET)).isEqualTo("String");
      assertThat(warning()).contains("desk", AGENT.value().toString()).doesNotContain(SECRET);
    }
  }
}
