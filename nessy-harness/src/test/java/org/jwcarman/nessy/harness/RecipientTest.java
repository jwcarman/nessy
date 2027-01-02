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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** What an ask may name as who hears how it turned out. */
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class RecipientTest {

  record Email(String address) {}

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface Channel {
    @JsonTypeName("mail")
    record Mail(String address) implements Channel {}

    @JsonTypeName("ticket")
    record Ticket(int number) implements Channel {}
  }

  interface Open {}

  sealed interface Layered {
    sealed interface Inner extends Layered {}

    record Leaf() implements Inner {}
  }

  abstract static sealed class Abstract {
    static final class Only extends Abstract {}
  }

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface Doubled {}

  static final class First {
    @JsonTypeName("same")
    record Same() implements Doubled {}
  }

  static final class Second {
    @JsonTypeName("same")
    record Same() implements Doubled {}
  }

  record Bytes(byte[] value) {}

  @Nested
  class A_type {

    /** Nothing is listening here, and naming a recipient type reaches for nothing. */
    private final DataSource nothing =
        new DriverManagerDataSource("jdbc:postgresql://localhost:1/none", "x", "x");

    private final HarnessFactory factory =
        HarnessFactory.of(nothing, new DataSourceTransactionManager(nothing));

    private final HarnessBuilder.Settings<String, Void> settings =
        factory.harness("clerk").input(String.class).instructions("Hi.");

    @AfterEach
    void close() {
      factory.close();
    }

    private <R> void assertRefused(Class<R> type, String message) {
      assertThatThrownBy(() -> settings.deliver(type, (recipient, outcome) -> {}))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(message);
    }

    @Test
    void a_record_or_a_sealed_interface_of_records_can_be_a_recipient() {
      assertThatCode(
              () -> {
                settings.deliver(Email.class, (recipient, outcome) -> {});
                settings.deliver(Channel.class, (recipient, outcome) -> {});
                settings.answer(Email.class).deliver(Email.class, (recipient, outcome) -> {});
              })
          .doesNotThrowAnyException();
    }

    @Test
    void anything_else_is_refused_by_deliver() {
      assertRefused(String.class, "String");
      assertRefused(Open.class, "Open");
      assertRefused(Abstract.class, "Abstract");
      assertRefused(Layered.class, "Inner");
      assertRefused(Doubled.class, "Same");
    }
  }

  @Nested
  @Tag("container")
  class An_ask {

    private final HarnessFactory factory = Harnesses.factory();
    private final ScriptedModel model = new ScriptedModel(_ -> Samples.answer("done"));
    private final AgentId agent = AgentId.random();
    private final String type = Harnesses.freshType().value();

    @AfterEach
    void close() {
      factory.close();
    }

    private <R> AskHarness<String, String, R> asked(Class<R> recipient) {
      return factory
          .harness(type)
          .input(String.class)
          .instructions("You answer.")
          .inference(model, OPTIONS)
          .deliver(recipient, (to, outcome) -> {})
          .build();
    }

    private void assertNothingSaved() {
      for (var table : new String[] {"nessy_backlog", "nessy_owed"}) {
        assertThat(
                JdbcClient.create(Harnesses.dataSource())
                    .sql("SELECT count(*) FROM " + table + " WHERE agent_type = ?")
                    .param(type)
                    .query(Integer.class)
                    .single())
            .isZero();
      }
      assertThat(Harnesses.openTasks(agent)).isZero();
      assertThat(model.shown).isEmpty();
    }

    @Test
    void a_recipient_that_does_not_read_back_equal_is_refused_by_ask_and_nothing_is_saved() {
      var harness = asked(Bytes.class);
      var bytes = new Bytes(new byte[] {1, 2});

      assertThatThrownBy(() -> harness.ask(agent, "one", bytes))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Bytes");

      assertNothingSaved();
    }

    @Test
    void no_recipient_is_refused_by_ask_and_nothing_is_saved() {
      var harness = asked(Email.class);

      assertThatThrownBy(() -> harness.ask(agent, "one", null))
          .isInstanceOf(NullPointerException.class);

      assertNothingSaved();
    }
  }
}
