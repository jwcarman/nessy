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
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.ask;
import static org.jwcarman.nessy.harness.Harnesses.call;
import static org.jwcarman.nessy.harness.Harnesses.callingThenAnswering;
import static org.jwcarman.nessy.harness.Harnesses.running;

import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.Narrated;
import org.jwcarman.nessy.api.Narration;
import org.jwcarman.nessy.api.NarrationListener;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.engine.core.StoryEvents;
import org.jwcarman.nessy.harness.Harnesses.Outcomes;
import org.jwcarman.nessy.harness.Harnesses.Ref;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceResult;
import org.springframework.jdbc.core.simple.JdbcClient;

/** What listeners hear of what an agent does. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class ListenerTest {

  private static final Block.ToolCall PAY = call("a", "pay");

  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final List<Narrated> heard = new CopyOnWriteArrayList<>();
  private final Turns turns = new Turns();
  private final CountDownLatch gate = new CountDownLatch(1);

  private HarnessFactory factory;
  private Harnesses.Server server;

  @AfterEach
  void close() {
    gate.countDown();
    if (factory != null) {
      factory.close();
    }
    if (server != null) {
      server.close();
    }
  }

  private static ScriptedModel answering() {
    return new ScriptedModel(_ -> Samples.answer("done"));
  }

  private static ScriptedModel paying() {
    return new ScriptedModel(callingThenAnswering(PAY));
  }

  private TellHarness<String> told(
      ScriptedModel model, Customizer<HarnessBuilder.Settings<String, Void>> more) {
    factory = Harnesses.factory();
    var settings =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You pay bills.")
            .inference(model, OPTIONS)
            .whenTurnEnds(turns)
            .tool(Harnesses.echo("pay"), Approver.allow());
    more.customize(settings);
    return settings.build();
  }

  private TellHarness<String> listened(ScriptedModel model) {
    return told(model, config -> config.listener(heard::add));
  }

  private static List<String> kinds(List<Narrated> narrated) {
    return narrated.stream().map(one -> one.event().getClass().getSimpleName()).toList();
  }

  private List<Narrated> story() {
    return heard.stream()
        .filter(narrated -> narrated.position().isPresent())
        .sorted(Comparator.comparing(narrated -> narrated.position().orElseThrow().seq()))
        .toList();
  }

  private void awaitStory(int events) {
    await().atMost(LIMIT).until(() -> story().size() >= events);
  }

  @Nested
  class What_is_saved {

    @Test
    void a_turn_is_told_from_start_to_end() {
      listened(paying()).tell(agent, "pay it");

      awaitStory(5);
      assertThat(kinds(story()))
          .containsExactly(
              "TurnStarted", "ActionsRequested", "CallApproved", "CallFinished", "Answered");
      assertThat(story())
          .extracting(narrated -> narrated.position().orElseThrow().seq().value())
          .containsExactly(1L, 2L, 3L, 4L, 5L);
      assertThat(story())
          .allSatisfy(narrated -> {
            assertThat(narrated.agentType()).isEqualTo(type);
            assertThat(narrated.agentId()).isEqualTo(agent);
          });
    }

    @Test
    void a_saved_event_carries_the_number_and_the_time_it_was_saved_with() {
      var harness = listened(paying());

      harness.tell(agent, "pay it");

      awaitStory(5);
      var saved =
          running(harness).history(agent).stream()
              .map(recorded ->
                  Narrated.story(
                      type,
                      agent,
                      StoryEvents.of(recorded.event()),
                      recorded.event().seq(),
                      recorded.at()))
              .toList();
      assertThat(story()).isEqualTo(saved);
    }

    @Test
    void a_step_that_rolled_back_is_not_told() {
      var harness = listened(answering());

      Harnesses.transactions()
          .executeWithoutResult(status -> {
            harness.tell(agent, "never");
            status.setRollbackOnly();
          });
      harness.tell(agent, "once");

      turns.atLeast(1);
      await().atMost(LIMIT).until(() -> Harnesses.openTasks(agent) == 0);
      awaitStory(2);
      assertThat(kinds(story())).containsExactly("TurnStarted", "Answered");
    }
  }

  @Nested
  class What_happens_on_the_way {

    @Test
    void the_model_is_heard_while_it_writes() {
      var model =
          answering()
              .writing(narrator -> {
                narrator.thinking("hm");
                narrator.text("do");
                narrator.text("ne");
              });

      listened(model).tell(agent, "pay it");

      await().atMost(LIMIT).until(() -> kinds(heard).contains("Answered"));
      assertThat(heard)
          .extracting(Narrated::event)
          .filteredOn(event -> !(event instanceof Narration.TurnStarted))
          .filteredOn(event -> !(event instanceof Narration.Answered))
          .containsExactly(
              new Narration.Thinking(),
              new Narration.ThinkingDelta("hm"),
              new Narration.ContentDelta("do"),
              new Narration.ContentDelta("ne"));
      assertThat(kinds(heard)).endsWith("ContentDelta", "Answered");
    }

    @Test
    void commentary_and_a_question_to_an_approver_are_told() {
      var model =
          new ScriptedModel((InferenceContext context) ->
              context.activeTurn().exchanges().isEmpty()
                  ? new InferenceResult.ToolCalls(
                      List.of(new Block.Commentary("Let me pay."), PAY), Samples.USAGE)
                  : Samples.answer("done"));

      listened(model).tell(agent, "pay it");

      awaitStory(5);
      assertThat(heard)
          .extracting(Narrated::event)
          .contains(
              new Narration.Commentary("Let me pay."),
              new Narration.ApprovalSought(CallId.of("a"), "pay({})"));
    }
  }

  @Nested
  class A_listener {

    @Test
    void that_throws_disturbs_nothing() {
      NarrationListener broken =
          narrated -> {
            throw new IllegalStateException("broken");
          };
      var harness = told(answering(), config -> config.listener(broken).listener(heard::add));

      harness.tell(agent, "pay it");

      assertThat(turns.atLeast(1)).hasSize(1);
      await().atMost(LIMIT).until(() -> heard.size() >= 3);
      assertThat(kinds(heard)).containsExactlyInAnyOrder("TurnStarted", "Thinking", "Answered");
    }

    @Test
    void that_is_slow_does_not_hold_up_the_agent() {
      var held = new CountDownLatch(1);
      NarrationListener slow =
          narrated -> {
            held.countDown();
            try {
              gate.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          };
      var harness = told(answering(), config -> config.listener(slow));

      for (int i = 0; i < 20; i++) {
        harness.tell(AgentId.random(), "pay it");
      }

      assertThat(turns.atLeast(20)).hasSize(20);
      assertThat(held.getCount()).isZero();
      assertThat(gate.getCount()).isOne();
    }
  }

  @Nested
  class With_nobody_listening {

    private List<String> savedByTelling(TellHarness<String> harness) {
      return Harnesses.transactions()
          .execute(_ -> {
            harness.tell(agent, "pay it");
            // Read before the commit, so that none of it has been performed yet.
            return JdbcClient.create(Harnesses.dataSource())
                .sql(
                    "SELECT convert_from(body, 'UTF8') FROM pawl_task"
                        + " WHERE instance_id = ? ORDER BY position")
                .param(agent.value().toString())
                .query(String.class)
                .list();
          });
    }

    @Test
    void no_task_to_tell_is_saved() {
      var harness = told(answering(), _ -> {});

      assertThat(savedByTelling(harness)).hasSize(1).noneMatch(task -> task.contains("narrate"));
    }

    @Test
    void a_task_to_tell_is_saved_when_somebody_listens() {
      var harness = listened(answering());

      var saved = savedByTelling(harness);

      assertThat(saved).hasSize(2);
      assertThat(saved.getFirst()).contains("narrate");
    }

    @Test
    void a_model_is_asked_with_its_words_streamed_though_nobody_listens() {
      var model =
          answering()
              .writing(narrator -> {
                narrator.thinking("hm");
                narrator.text("done");
              });
      var harness = told(model, _ -> {});

      harness.tell(agent, "pay it");

      assertThat(turns.atLeast(1)).hasSize(1);
      assertThat(model.shown).hasSize(1);
      assertThat(model.narrators).hasSize(1);
    }

    @Test
    void adding_a_narrator_does_not_change_what_the_provider_is_given() {
      var model = answering();
      var silent = told(model, _ -> {});
      var narratedSettings =
          factory
              .harness(Harnesses.freshType().value())
              .input(String.class)
              .instructions("You pay bills.")
              .inference(model, OPTIONS)
              .whenTurnEnds(turns)
              .tool(Harnesses.echo("pay"), Approver.allow());
      narratedSettings.listener(heard::add);
      var narrated = narratedSettings.build();

      silent.tell(agent, "pay it");
      turns.atLeast(1);
      narrated.tell(AgentId.random(), "pay it");
      turns.atLeast(2);

      assertThat(model.narrators).hasSize(2);
      assertThat(model.shown).hasSize(2);
      assertThat(model.shown.getLast()).isEqualTo(model.shown.getFirst());
      assertThat(model.asked.getLast()).isEqualTo(model.asked.getFirst());
    }
  }

  @Nested
  class An_asked_agent {

    @Test
    void is_heard_too() {
      server = Harnesses.server();
      var outcomes = new Outcomes<String>();
      var harness =
          server
              .factory
              .harness(type.value())
              .input(String.class)
              .instructions("You answer.")
              .inference(answering(), OPTIONS)
              .listener(heard::add)
              .deliver(Ref.class, outcomes)
              .build();

      var recipient = ask(harness, agent, "what is it");

      assertThat(outcomes.of(recipient)).isInstanceOf(AskOutcome.Answered.class);
      await().atMost(LIMIT).until(() -> heard.size() >= 3);
      assertThat(kinds(heard)).containsExactlyInAnyOrder("TurnStarted", "Thinking", "Answered");
    }
  }
}
