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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.echo;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.TellOutcome;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceNarrator;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.tool.ToolSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class HarnessConfigTest {

  private static final AgentType TYPE = new AgentType("clerk");

  private final ScriptedModel model = new ScriptedModel(context -> Samples.answer("done"));

  /** Nothing is listening here, so anything that reaches for the database fails. */
  private static DataSource nothing() {
    return new DriverManagerDataSource("jdbc:postgresql://localhost:1/none", "x", "x");
  }

  private static void assertRefused(
      Customizer<HarnessConfig<String, Void>> customizer, String message) {
    var source = nothing();
    try (var factory = HarnessFactory.of(source, new DataSourceTransactionManager(source))) {
      factory.start();

      assertThatThrownBy(() -> factory.create(TYPE, String.class, customizer))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(message);
    }
  }

  @Nested
  class A_harness_is_refused {

    @Test
    void without_instructions() {
      assertRefused(config -> config.inference(model, OPTIONS), "instructions");
    }

    @Test
    void with_blank_instructions() {
      assertRefused(config -> config.instructions("  ").inference(model, OPTIONS), "instructions");
    }

    @Test
    void without_a_model() {
      assertRefused(config -> config.instructions("Hi."), "inference");
    }

    @Test
    void with_options_its_model_will_not_take() {
      var fussy = new Fussy();

      assertRefused(
          config -> config.instructions("Hi.").inference(fussy, OPTIONS), "not that model");
    }

    @Test
    void with_two_tools_of_one_name() {
      assertRefused(
          config ->
              config
                  .instructions("Hi.")
                  .inference(model, OPTIONS)
                  .tools(echo("pay"), Approver.allow())
                  .tools(echo("pay"), Approver.allow()),
          "pay");
    }
  }

  @Test
  void the_history_is_capped_at_100_000_tokens_unless_told_otherwise() {
    assertThat(new HarnessConfig<String, Void>().chosenHistory())
        .hasToString("HistoryContributor.capped(100000)");
  }

  @Nested
  class A_history_is_refused {

    private final HistoryContributor first = HistoryContributor.capped(5);
    private final HistoryContributor second = HistoryContributor.capped(7);
    private final SummariesContributor summaries = past -> List.of();

    private void assertBothNamed(ThrowingCallable settingTheSecond) {
      assertThatThrownBy(settingTheSecond)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(first.toString())
          .hasMessageContaining(second.toString());
    }

    @Test
    void when_one_is_set_twice() {
      var config = new HarnessConfig<String, Void>().history(first);

      assertBothNamed(() -> config.history(second));
    }

    @Test
    void when_one_with_summaries_follows_another() {
      var config = new HarnessConfig<String, Void>().history(first);

      assertBothNamed(() -> config.history(second, summaries));
    }

    @Test
    void when_one_follows_another_with_summaries() {
      var config = new HarnessConfig<String, Void>().history(first, summaries);

      assertBothNamed(() -> config.history(second));
    }
  }

  @Nested
  class Knowledge_is_refused {

    @Test
    void of_a_family_that_is_not_sealed() {
      try (var factory = Harnesses.factory()) {
        Customizer<HarnessConfig<String, Runnable>> customizer =
            config -> config.instructions("Hi.").inference(model, OPTIONS);

        assertThatThrownBy(() -> factory.create(TYPE, String.class, Runnable.class, customizer))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("not sealed");
      }
    }

    @Test
    void from_input_without_a_type_of_facts() {
      assertRefused(
          config ->
              config
                  .instructions("Hi.")
                  .inference(model, OPTIONS)
                  .factsFromInput((input, context) -> {}),
          "names no type of facts");
    }

    @Test
    void shown_without_a_type_of_facts() {
      assertRefused(
          config ->
              config
                  .instructions("Hi.")
                  .inference(model, OPTIONS)
                  .knowledgeRenderer((known, refuted) -> "nothing"),
          "names no type of facts");
    }
  }

  @Nested
  class An_agent_type {

    @Test
    void is_not_blank() {
      assertThatThrownBy(() -> new AgentType(" ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void is_at_most_64_characters() {
      var longest = "a".repeat(64);
      var tooLong = longest + "a";

      assertThat(new AgentType(longest).value()).isEqualTo(longest);
      assertThatThrownBy(() -> new AgentType(tooLong)).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Nested
  @Tag("container")
  class A_factory_on_a_database {

    private final HarnessFactory factory = Harnesses.factory();

    @AfterEach
    void close() {
      factory.close();
    }

    @Test
    void makes_one_harness_for_each_type() {
      var type = Harnesses.freshType();
      Customizer<HarnessConfig<String, Void>> customizer =
          config -> config.instructions("Hi.").inference(model, OPTIONS);
      factory.create(type, String.class, customizer);

      assertThatThrownBy(() -> factory.create(type, String.class, customizer))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(type.value());
    }

    @Test
    void asks_each_source_for_its_tools_once() {
      var asked = new AtomicInteger();
      ToolSource source =
          () -> {
            asked.incrementAndGet();
            return List.of(echo("read"), echo("pay"));
          };

      factory.create(
          Harnesses.freshType(),
          String.class,
          config ->
              config.instructions("Hi.").inference(model, OPTIONS).tools(source, Approver.allow()));

      assertThat(asked).hasValue(1);
    }

    @Test
    void saves_an_input_through_a_data_source_that_knows_of_transactions() {
      var agent = AgentId.random();
      try (var pool = Harnesses.pool()) {
        var source = new TransactionAwareDataSourceProxy(pool);
        try (var wrapped =
            HarnessFactory.of(source, new DataSourceTransactionManager(source), Harnesses.QUICK)) {
          wrapped.start();
          var harness =
              wrapped.create(
                  Harnesses.freshType(),
                  String.class,
                  config -> config.instructions("Hi.").inference(model, OPTIONS));

          assertThat(harness.tell(agent, "one")).isEqualTo(new TellOutcome.Accepted());
        }
      }
    }

    @Test
    void turns_away_an_input_that_nothing_would_commit() {
      var agent = AgentId.random();
      try (var pool = Harnesses.pool()) {
        pool.setAutoCommit(false);
        try (var mismatched =
            HarnessFactory.of(
                pool,
                new DataSourceTransactionManager(Harnesses.anotherDataSource()),
                Harnesses.QUICK)) {
          mismatched.start();
          var harness =
              mismatched.create(
                  Harnesses.freshType(),
                  String.class,
                  config -> config.instructions("Hi.").inference(model, OPTIONS));

          assertThatThrownBy(() -> harness.tell(agent, "one"))
              .isInstanceOf(IllegalStateException.class)
              .hasMessageContaining("transaction manager");
        }
      }

      assertThat(Harnesses.rowsWaiting(agent)).isZero();
    }

    @Test
    void saves_nothing_with_a_transaction_manager_for_another_data_source() {
      var agent = AgentId.random();
      try (var mismatched =
          HarnessFactory.of(
              Harnesses.dataSource(),
              new DataSourceTransactionManager(Harnesses.anotherDataSource()),
              Harnesses.QUICK)) {
        mismatched.start();
        var harness =
            mismatched.create(
                Harnesses.freshType(),
                String.class,
                config -> config.instructions("Hi.").inference(model, OPTIONS));

        assertThatThrownBy(() -> harness.tell(agent, "one"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("transaction manager");
      }

      assertThat(Harnesses.rowsWaiting(agent)).isZero();
    }
  }

  private static final class Fussy implements InferenceProvider {
    @Override
    public String vendor() {
      return "fussy";
    }

    @Override
    public void validate(InferenceOptions options) {
      throw new IllegalArgumentException("not that model");
    }

    @Override
    public InferenceResult infer(InferenceContext context, InferenceOptions options) {
      throw new UnsupportedOperationException();
    }

    @Override
    public InferenceResult infer(
        InferenceContext context, InferenceOptions options, InferenceNarrator narrator) {
      throw new UnsupportedOperationException();
    }
  }
}
