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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.call;
import static org.jwcarman.nessy.harness.Harnesses.callingThenAnswering;
import static org.jwcarman.nessy.harness.Harnesses.echo;

import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.crypto.KeyGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.BoundCodecFactory;
import org.jwcarman.codec.crypto.EnvelopeCodec;
import org.jwcarman.codec.crypto.JceDataKeyProvider;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.TurnDecision;
import org.jwcarman.nessy.api.TurnPolicy;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.ToolDescriptor;
import org.springframework.jdbc.core.simple.JdbcClient;

/** What a module gives a harness all at once: a customizer of its {@link HarnessConfig}. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class FeaturesTest {

  /** What a subagent is asked. */
  record Check(String order) {}

  private record Heard(AgentId agentId, TurnEvent event) {}

  private final HarnessFactory factory = Harnesses.factory();
  private final Harnesses.Turns turns = new Harnesses.Turns();
  private final AgentId agent = AgentId.random();
  private final AgentType type = Harnesses.freshType();

  @AfterEach
  void close() {
    factory.close();
  }

  private static ScriptedModel answering() {
    return new ScriptedModel(_ -> Samples.answer("done"));
  }

  private HarnessBuilder.Settings<String, Void> settings(AgentType agentType) {
    return factory
        .harness(agentType.value())
        .input(String.class)
        .instructions("You help.")
        .listener(turns.of(factory, agentType));
  }

  private void takeATurn(TellHarness<String> harness, String input) {
    var before = turns.heard.size();
    harness.tell(agent, input);
    turns.atLeast(before + 1);
  }

  private static List<String> toolsShown(ScriptedModel model) {
    assertThat(model.shown).isNotEmpty();
    return model.shown.getFirst().tools().stream().map(ToolDescriptor::name).toList();
  }

  private Subagent checker(AgentType childType, ScriptedModel model) {
    return factory
        .harness(childType.value())
        .input(Check.class)
        .instructions("You check.")
        .inference(model, OPTIONS)
        .answer(String.class)
        .subagent("check_fraud", "Checks an order.")
        .build();
  }

  private static ScriptedModel asking() {
    return new ScriptedModel(
        callingThenAnswering(new Block.ToolCall("s", "check_fraud", "{\"order\":\"A1\"}")));
  }

  private static TurnListener hearing(List<Heard> into) {
    return (agentId, event) -> into.add(new Heard(agentId, event));
  }

  private static long ended(List<Heard> heard) {
    return heard.stream().filter(one -> one.event() instanceof TurnEvent.TurnEnded).count();
  }

  private static List<Heard> wrapped(List<Heard> heard) {
    return heard.stream().filter(one -> one.event() instanceof TurnEvent.SubagentEvent).toList();
  }

  private static BoundCodecFactory<Saved, byte[]> envelope() {
    try {
      var generator = KeyGenerator.getInstance("AES");
      generator.init(256);
      var keys = new JceDataKeyProvider("test", Map.of("test", generator.generateKey()));
      return EnvelopeCodec.builder(keys).buildBoundFactory(Saved::toBytes);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** As given, and says so each time it is used. */
  private static BoundCodecFactory<Saved, byte[]> noted(List<String> used, String by) {
    var real = envelope();
    return saved -> {
      used.add(by);
      return real.create(saved);
    };
  }

  private static HistoryContributor asked(List<String> used, String by) {
    return past -> {
      used.add(by);
      return HistoryContributor.capped(1000).history(past);
    };
  }

  private List<String> savedContent() {
    return JdbcClient.create(Harnesses.anotherDataSource())
        .sql("SELECT body FROM nessy_content WHERE agent_id = ?")
        .param(agent.value())
        .query((row, _) -> new String(row.getBytes("body"), UTF_8))
        .list();
  }

  @Nested
  class A_feature {

    @Test
    void of_the_factory_is_on_every_agent_a_subagent_too() {
      var child = answering();
      var parent = asking();
      var childType = Harnesses.freshType();
      List<Heard> heard = new CopyOnWriteArrayList<>();
      factory.feature(
          config -> config.tool(echo("note"), Approver.allow()).listener(hearing(heard)));
      var harness =
          settings(type)
              .inference(parent, OPTIONS)
              .tool(checker(childType, child), Approver.allow())
              .build();

      takeATurn(harness, "refund it");
      await().atMost(LIMIT).until(() -> ended(heard) == 2);

      assertThat(toolsShown(parent)).contains("note", "check_fraud");
      assertThat(toolsShown(child)).containsExactly("note");
      // It hears the subagent itself, so nothing is wrapped for it.
      assertThat(heard).extracting(Heard::agentId).contains(agent).hasSizeGreaterThan(2);
      assertThat(wrapped(heard)).isEmpty();
    }

    @Test
    void of_one_agent_is_on_no_other() {
      var one = answering();
      var other = answering();
      var first =
          settings(type)
              .inference(one, OPTIONS)
              .feature(config -> config.tool(echo("note"), Approver.allow()))
              .build();
      var second = settings(Harnesses.freshType()).inference(other, OPTIONS).build();

      takeATurn(first, "hello");
      takeATurn(second, "hello");

      assertThat(toolsShown(one)).containsExactly("note");
      assertThat(toolsShown(other)).isEmpty();
    }

    @Test
    void gives_the_model_if_the_agent_names_none() {
      var model = answering();
      factory.feature(config -> config.inference(model, OPTIONS));

      takeATurn(settings(type).build(), "hello");

      assertThat(model.shown).hasSize(1);
    }

    @Test
    void is_told_the_agents_type() {
      List<AgentType> told = new CopyOnWriteArrayList<>();
      var childType = Harnesses.freshType();
      factory.feature(config -> told.add(config.agentType()));
      var child = checker(childType, answering());

      settings(type)
          .inference(answering(), OPTIONS)
          .feature(config -> told.add(config.agentType()))
          .tool(child, Approver.allow())
          .build();

      assertThat(told).containsExactly(childType, type, type);
    }

    @Test
    void of_the_factory_runs_before_the_agents_own() {
      List<String> ran = new CopyOnWriteArrayList<>();
      factory.feature(_ -> ran.add("the factory's"));

      settings(type)
          .feature(_ -> ran.add("first"))
          .feature(_ -> ran.add("second"))
          .inference(answering(), OPTIONS)
          .build();

      assertThat(ran).containsExactly("the factory's", "first", "second");
    }

    @Test
    void encrypts_everything_saved_by_the_agent_it_is_on() {
      var marker = "mark" + UUID.randomUUID().toString().replace("-", "");
      var key = envelope();
      var harness =
          settings(type)
              .inference(answering(), OPTIONS)
              .feature(config -> config.encryption(key))
              .build();

      takeATurn(harness, marker);

      assertThat(savedContent()).isNotEmpty().noneMatch(body -> body.contains(marker));
      assertThat(factory.turns(type, agent).values())
          .singleElement()
          .satisfies(turn -> assertThat(turn.input()).containsExactly(new Block.Text(marker)));
    }

    @Test
    void after_the_first_harness_is_refused() {
      settings(type);
      Customizer<HarnessConfig> late = _ -> {};

      assertThatThrownBy(() -> factory.feature(late))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("before the first harness");
    }

    @Test
    void that_throws_leaves_no_harness_behind() {
      var broken =
          settings(type)
              .inference(answering(), OPTIONS)
              .feature(_ -> {
                throw new UnsupportedOperationException("not today");
              });
      assertThatThrownBy(broken::build).isInstanceOf(UnsupportedOperationException.class);
      assertThatThrownBy(() -> factory.turns(type, agent))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("there is no harness");
      var model = answering();

      takeATurn(settings(type).inference(model, OPTIONS).build(), "hello");

      assertThat(model.shown).hasSize(1);
    }
  }

  @Nested
  class The_agents_own {

    @Test
    void history_model_and_encryption_win_over_a_features() {
      List<String> used = new CopyOnWriteArrayList<>();
      var theirs = answering();
      var own = answering();
      var featuresKey = noted(used, "the feature's key");
      var ownKey = noted(used, "the agent's key");
      factory.feature(config ->
          config
              .inference(theirs, OPTIONS)
              .history(asked(used, "the feature's history"))
              .encryption(featuresKey));
      var harness =
          settings(type)
              .inference(own, OPTIONS)
              .history(asked(used, "the agent's history"))
              .encryption(ownKey)
              .build();

      takeATurn(harness, "one");
      takeATurn(harness, "two");

      assertThat(own.shown).hasSize(2);
      assertThat(theirs.shown).isEmpty();
      assertThat(used).containsOnly("the agent's history", "the agent's key");
      assertThat(used).contains("the agent's history", "the agent's key");
    }

    @Test
    void turn_policy_wins_over_a_features() {
      List<String> used = new CopyOnWriteArrayList<>();
      factory.feature(config -> config.turnPolicy(policy(used, "the feature's")));
      var harness =
          settings(type)
              .inference(new ScriptedModel(callingThenAnswering(call("a", "pay"))), OPTIONS)
              .tool(echo("pay"), Approver.allow())
              .turnPolicy(policy(used, "the agent's"))
              .build();

      takeATurn(harness, "pay it");

      assertThat(used).isNotEmpty().containsOnly("the agent's");
    }

    @Test
    void a_features_turn_policy_holds_where_the_agent_has_none() {
      List<String> used = new CopyOnWriteArrayList<>();
      factory.feature(config -> config.turnPolicy(policy(used, "the feature's")));
      var harness =
          settings(type)
              .inference(new ScriptedModel(callingThenAnswering(call("a", "pay"))), OPTIONS)
              .tool(echo("pay"), Approver.allow())
              .build();

      takeATurn(harness, "pay it");

      assertThat(used).isNotEmpty().containsOnly("the feature's");
    }

    private TurnPolicy policy(List<String> used, String by) {
      return (_, _) -> {
        used.add(by);
        return new TurnDecision.Continue();
      };
    }

    @Test
    void enrichers_run_after_a_features() {
      List<String> ran = new CopyOnWriteArrayList<>();
      factory.feature(config -> config.enricher(_ -> ran.add("the factory's")));
      var harness =
          settings(type)
              .inference(new ScriptedModel(callingThenAnswering(call("a", "pay"))), OPTIONS)
              .tool(echo("pay"), Approver.allow())
              .enricher((_, _) -> ran.add("the agent's"))
              .feature(config -> config.enricher(_ -> ran.add("its feature's")))
              .build();

      takeATurn(harness, "pay it");

      assertThat(ran).containsExactly("the factory's", "its feature's", "the agent's");
    }
  }

  @Nested
  class An_agents_history {

    @Test
    void replaces_a_features_summaries_too() {
      List<String> used = new CopyOnWriteArrayList<>();
      factory.feature(config ->
          config.history(
              asked(used, "the feature's history"),
              new SummariesContributor() {
                @Override
                public List<Section> summaries(PastTurns past) {
                  used.add("the feature's summaries");
                  return List.of();
                }

                @Override
                public void afterTurn(PastTurns past) {
                  used.add("the feature's work after a turn");
                }
              }));
      var harness =
          settings(type)
              .inference(answering(), OPTIONS)
              .history(asked(used, "the agent's history"))
              .build();

      takeATurn(harness, "one");
      takeATurn(harness, "two");

      assertThat(used).isNotEmpty().containsOnly("the agent's history");
    }
  }

  @Nested
  class A_harness_is_refused {

    private void assertRefused(
        HarnessBuilder.Finish<?> finish, Class<? extends Exception> kind, String message) {
      assertThatThrownBy(finish::build).isInstanceOf(kind).hasMessageContaining(message);
    }

    /** Two features, one of every agent and one of this one, that set the same thing. */
    private void assertBothSetting(Customizer<HarnessConfig> setting, String what) {
      factory.feature(setting);
      var path = settings(type).feature(setting);

      assertRefused(
          path.inference(answering(), OPTIONS),
          IllegalArgumentException.class,
          type.value() + ": two features set the " + what);
    }

    @Test
    void when_two_features_both_set_the_history() {
      assertBothSetting(config -> config.history(HistoryContributor.capped(5)), "history");
    }

    @Test
    void when_two_features_both_set_the_model() {
      assertBothSetting(config -> config.inference(answering(), OPTIONS), "model");
    }

    @Test
    void when_two_features_both_set_the_turn_policy() {
      assertBothSetting(config -> config.turnPolicy(TurnPolicy.calls(1, 2)), "turn policy");
    }

    @Test
    void when_two_features_both_set_the_encryption() {
      var key = envelope();

      assertBothSetting(config -> config.encryption(key), "encryption");
    }

    @Test
    void when_a_tool_is_added_by_a_feature_and_by_the_agent() {
      var path =
          settings(type)
              .inference(answering(), OPTIONS)
              .feature(config -> config.tool(echo("pay"), Approver.allow()))
              .tool(echo("pay"), Approver.allow());

      assertRefused(path, IllegalArgumentException.class, "pay");
    }
  }

  @Nested
  class A_features_listener {

    private final AgentType childType = Harnesses.freshType();
    private final List<Heard> heard = new CopyOnWriteArrayList<>();

    @Test
    void on_the_parent_alone_hears_the_subagent_wrapped() {
      var harness =
          settings(type)
              .inference(asking(), OPTIONS)
              .tool(checker(childType, answering()), Approver.allow())
              .feature(config -> config.listener(hearing(heard)))
              .build();

      takeATurn(harness, "refund it");
      await().atMost(LIMIT).until(() -> ended(heard) == 1);

      assertThat(heard).extracting(Heard::agentId).containsOnly(agent);
      assertThat(wrapped(heard)).isNotEmpty().doesNotHaveDuplicates();
    }

    @Test
    void on_the_parent_and_the_subagent_hears_the_subagent_from_both() {
      var listener = hearing(heard);
      Customizer<HarnessConfig> listened = config -> config.listener(listener);
      var child =
          factory
              .harness(childType.value())
              .input(Check.class)
              .instructions("You check.")
              .inference(answering(), OPTIONS)
              .feature(listened)
              .answer(String.class)
              .subagent("check_fraud", "Checks an order.")
              .build();
      var harness =
          settings(type)
              .inference(asking(), OPTIONS)
              .tool(child, Approver.allow())
              .feature(listened)
              .build();

      takeATurn(harness, "refund it");
      await().atMost(LIMIT).until(() -> ended(heard) == 2);

      // From the subagent under its own id, and from the parent under the parent's.
      await().atMost(LIMIT).until(() -> wrapped(heard).size() == 3);
      assertThat(wrapped(heard)).extracting(Heard::agentId).containsOnly(agent);
      assertThat(heard).extracting(Heard::agentId).anyMatch(id -> !id.equals(agent));
    }

    @Test
    void of_the_builder_on_the_parent_and_the_subagent_still_hears_the_subagent_wrapped() {
      var listener = hearing(heard);
      var child =
          factory
              .harness(childType.value())
              .input(Check.class)
              .instructions("You check.")
              .inference(answering(), OPTIONS)
              .listener(listener)
              .answer(String.class)
              .subagent("check_fraud", "Checks an order.")
              .build();
      var harness =
          settings(type)
              .inference(asking(), OPTIONS)
              .tool(child, Approver.allow())
              .listener(listener)
              .build();

      takeATurn(harness, "refund it");
      await().atMost(LIMIT).until(() -> ended(heard) == 2);

      // What the parent's page, which follows the parent's id, is to be shown of the subagent.
      await()
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(
              () -> assertThat(wrapped(heard)).extracting(Heard::agentId).contains(agent));
    }

    @Test
    void that_is_async_and_on_both_hears_the_subagent_from_both() {
      var listener = hearing(heard);
      Customizer<HarnessConfig> listened = config -> config.listener(listener.async());
      var child =
          factory
              .harness(childType.value())
              .input(Check.class)
              .instructions("You check.")
              .inference(answering(), OPTIONS)
              .feature(listened)
              .answer(String.class)
              .subagent("check_fraud", "Checks an order.")
              .build();
      var harness =
          settings(type)
              .inference(asking(), OPTIONS)
              .tool(child, Approver.allow())
              .feature(listened)
              .build();

      takeATurn(harness, "refund it");
      await().atMost(LIMIT).until(() -> ended(heard) == 2);

      await().atMost(LIMIT).until(() -> wrapped(heard).size() == 3);
      assertThat(wrapped(heard)).extracting(Heard::agentId).containsOnly(agent);
      assertThat(heard).extracting(Heard::agentId).anyMatch(id -> !id.equals(agent));
    }
  }
}
