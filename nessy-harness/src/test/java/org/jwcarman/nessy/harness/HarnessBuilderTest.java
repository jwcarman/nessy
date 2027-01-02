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
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Section;
import org.springframework.jdbc.core.simple.JdbcClient;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class HarnessBuilderTest {

  private record Note(String body) {}

  private record Claim(String what, String reason) {}

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  private sealed interface ClaimFact {
    @JsonTypeName("reason-given")
    record ReasonGiven(String reason) implements ClaimFact {}
  }

  private final ScriptedModel model = new ScriptedModel(context -> Samples.answer("done"));
  private final HarnessFactory factory = Harnesses.factory();
  private final Harnesses.Turns turns = new Harnesses.Turns();
  private final AgentId agent = AgentId.random();
  private final String name = Harnesses.freshType().value();

  @AfterEach
  void close() {
    factory.close();
  }

  @Test
  void an_agent_with_only_a_name_an_input_instructions_and_a_model_takes_its_turn() {
    var harness =
        factory
            .harness(name)
            .input(String.class)
            .instructions("You answer.")
            .inference(model, OPTIONS)
            .build();

    harness.tell(agent, "hello");

    await().atMost(Harnesses.LIMIT).until(() -> !model.shown.isEmpty());
    assertThat(model.shown.getFirst().activeTurn().input())
        .containsExactly(new Block.Text("hello"));
  }

  @Test
  void an_input_is_shown_as_text_by_a_function() {
    var harness =
        factory
            .harness(name)
            .input(Note.class, InputRenderer.text(Note::body))
            .instructions("You take notes.")
            .inference(model, OPTIONS)
            .listener(turns.of(factory, new AgentType(name)))
            .build();

    harness.tell(agent, new Note("buy milk"));
    turns.atLeast(1);

    assertThat(model.shown.getFirst().activeTurn().input())
        .containsExactly(new Block.Text("buy milk"));
  }

  @Test
  void an_input_is_shown_with_a_picture() {
    var picture = Block.Media.of("image/png", new byte[] {1, 2, 3});
    var harness =
        factory
            .harness(name)
            .input(Note.class, note -> List.of(new Block.Text(note.body()), picture))
            .instructions("You look.")
            .inference(model, OPTIONS)
            .listener(turns.of(factory, new AgentType(name)))
            .build();

    harness.tell(agent, new Note("what is this?"));
    turns.atLeast(1);

    assertThat(model.shown.getFirst().activeTurn().input())
        .containsExactly(new Block.Text("what is this?"), picture);
  }

  @Test
  void facts_from_the_input_are_shown_and_reach_an_enricher() {
    var evidence = new CopyOnWriteArrayList<String>();
    var calling = new ScriptedModel(Harnesses.callingThenAnswering(Harnesses.call("a", "pay")));
    var harness =
        factory
            .harness(name)
            .input(Claim.class, InputRenderer.text(Claim::what))
            .facts(
                ClaimFact.class,
                facts ->
                    facts
                        .fromInput((claim, context) ->
                            context.establish(new ClaimFact.ReasonGiven(claim.reason())))
                        .shownAs(KnowledgeRenderer.eachFact(Object::toString)))
            .instructions("You settle claims.")
            .inference(calling, OPTIONS)
            .tool(Harnesses.echo("pay"), Approver.allow())
            .enricher((request, context) ->
                context
                    .knowledge()
                    .latest(ClaimFact.ReasonGiven.class)
                    .ifPresent(fact -> evidence.add(fact.reason())))
            .listener(turns.of(factory, new AgentType(name)))
            .build();

    harness.tell(agent, new Claim("a broken cup", "it was dropped"));
    turns.atLeast(1);

    assertThat(evidence).containsExactly("it was dropped");
    assertThat(calling.shown.getFirst().state())
        .containsExactly(
            new Section("knowledge", new ClaimFact.ReasonGiven("it was dropped").toString()));
  }

  @Test
  void an_input_label_of_null_is_refused() {
    var path = factory.harness(name).input(String.class).instructions("You answer.");

    assertThatThrownBy(() -> path.inputLabel(null))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("label");
  }

  @Test
  void the_last_input_label_given_is_the_one_used() {
    factory
        .harness(name)
        .input(String.class)
        .instructions("You answer.")
        .inference(model, OPTIONS)
        .inputLabel(said -> "first")
        .inputLabel(said -> "last")
        .build()
        .tell(agent, "hello");

    var labels =
        JdbcClient.create(Harnesses.dataSource())
            .sql("SELECT label FROM nessy_agent_turn WHERE agent_type = ?")
            .param(name)
            .query(String.class);
    await().atMost(Harnesses.LIMIT).until(() -> !labels.list().isEmpty());
    assertThat(labels.list()).containsExactly("last");
  }

  @Test
  void nothing_exists_until_it_is_built() {
    var unfinished =
        factory
            .harness(name)
            .input(String.class)
            .instructions("You wait.")
            .inference(model, OPTIONS);
    var type = new AgentType(name);
    assertThatThrownBy(() -> factory.knowledge(type, agent, ClaimFact.class))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("there is no harness");

    var finished =
        factory
            .harness(name)
            .input(String.class)
            .instructions("You answer.")
            .inference(model, OPTIONS)
            .build();

    assertThat(finished).isNotNull();
    assertThat(unfinished).isNotNull();
  }

  @Test
  void building_twice_is_refused_because_the_name_is_taken() {
    var path =
        factory
            .harness(name)
            .input(String.class)
            .instructions("You answer.")
            .inference(model, OPTIONS);
    path.build();

    assertThatThrownBy(path::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("already a harness for " + name);
  }

  @Test
  void blank_instructions_are_refused_by_build() {
    var path =
        factory.harness(name).input(String.class).instructions("  ").inference(model, OPTIONS);

    assertThatThrownBy(path::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("needs instructions");
  }

  @Test
  void a_missing_model_is_refused_by_build() {
    var path = factory.harness(name).input(String.class).instructions("You answer.");

    assertThatThrownBy(path::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("needs a model");
  }

  @Test
  void settings_kept_after_build_do_not_change_the_harness() {
    var path =
        factory
            .harness(name)
            .input(String.class)
            .instructions("You answer.")
            .inference(model, OPTIONS)
            .listener(turns.of(factory, new AgentType(name)));
    var harness = path.build();
    var later = new ScriptedModel(context -> Samples.answer("done"));
    path.inference(later, OPTIONS);

    harness.tell(agent, "hello");
    turns.atLeast(1);

    assertThat(later.shown).isEmpty();
    assertThat(model.shown).hasSize(1);
  }

  @Test
  void each_use_of_the_instructions_step_has_settings_of_its_own() {
    var step =
        factory.harness(name).input(String.class).facts(ClaimFact.class, Customizer.withDefaults());
    var first = step.instructions("You answer.").inference(model, OPTIONS);
    step.instructions("  ");

    assertThat(first.build()).isNotNull();
  }
}
