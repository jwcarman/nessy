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
package org.jwcarman.nessy.planning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.jwcarman.nessy.planning.Chat.said;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.ToolResult;

@Tag("container")
@DisplayName("The plan a model works with")
class PlanToolsTest {

  // Fresh per test: the database is shared by the whole JVM, and an agent is the unit of isolation.
  private final AgentId thisAgent = Calls.agent();
  private final AgentType type = Chat.freshType();

  private Plans plans;
  private Chat chat;

  @BeforeEach
  void fresh() {
    plans = new JdbcPlans(Calls.database(), type, Calls.codecs());
    chat = new Chat(type, PlanTools.feature(plans));
  }

  @AfterEach
  void close() {
    chat.close();
  }

  private static String sending(String... tasks) {
    return Stream.of(tasks).collect(Collectors.joining(",", "{\"tasks\":[", "]}"));
  }

  private static String task(String title, Plan.Status status) {
    return "{\"title\":\"" + title + "\",\"status\":\"" + status + "\"}";
  }

  private ToolResult update(String arguments) {
    return chat.call(thisAgent, "update_plan", arguments);
  }

  private static Chat.Ask updating(String... tasks) {
    return new Chat.Ask("update_plan", sending(tasks));
  }

  @Nested
  @DisplayName("the update_plan tool")
  class Updating {

    @Test
    void records_the_list_the_model_sent() {
      update(
          sending(
              task("Read the spec", Plan.Status.DONE),
              task("Write the code", Plan.Status.IN_PROGRESS)));

      assertThat(plans.find(thisAgent).orElseThrow().tasks())
          .containsExactly(
              new Plan.Task("Read the spec", Plan.Status.DONE),
              new Plan.Task("Write the code", Plan.Status.IN_PROGRESS));
    }

    @Test
    @DisplayName("a second call replaces the plan whole, which is the contract")
    void the_latest_call_is_the_whole_plan() {
      update(sending(task("First", Plan.Status.PENDING)));

      update(sending(task("Second", Plan.Status.DONE)));

      assertThat(plans.find(thisAgent).orElseThrow().tasks())
          .containsExactly(new Plan.Task("Second", Plan.Status.DONE));
    }

    @Test
    void an_empty_list_clears_the_plan() {
      update(sending(task("First", Plan.Status.PENDING)));

      ToolResult result = update(sending());

      assertThat(result.failed()).isFalse();
      assertThat(said(result)).isEqualTo("Plan cleared.");
      assertThat(plans.find(thisAgent)).isEmpty();
    }

    /** A call that is attempted again runs the same write; the plan must not double or drift. */
    @Test
    void running_the_same_call_twice_leaves_the_same_plan() {
      String call = sending(task("Read", Plan.Status.DONE), task("Write", Plan.Status.PENDING));

      update(call);
      update(call);

      assertThat(plans.find(thisAgent).orElseThrow().tasks()).hasSize(2);
    }

    /**
     * The model can read this and send a better list, which a thrown exception would not tell it.
     */
    @Test
    @DisplayName("a blank title is a failed call, not a failed turn")
    void a_blank_title_comes_back_as_an_error() {
      ToolResult result = update(sending(task(" ", Plan.Status.PENDING)));

      assertThat(result.failed()).isTrue();
      assertThat(said(result)).isEqualTo("task titles must not be blank");
      assertThat(plans.find(thisAgent)).isEmpty();
    }

    @Test
    void a_missing_status_comes_back_as_an_error() {
      ToolResult result = update(sending("{\"title\":\"Read\"}"));

      assertThat(result.failed()).isTrue();
      assertThat(said(result)).contains("status");
      assertThat(plans.find(thisAgent)).isEmpty();
    }

    @Test
    @DisplayName("the confirmation tells the model what plan it now has")
    void the_model_reads_back_a_count() {
      ToolResult result =
          update(sending(task("Read", Plan.Status.DONE), task("Write", Plan.Status.IN_PROGRESS)));

      assertThat(said(result)).isEqualTo("Plan updated: 2 tasks (1 in progress, 1 done).");
    }

    /**
     * Only an empty list clears. A model that leaves the list out, or sends null, is told, so that
     * it does not wipe its plan by accident.
     */
    @Test
    @DisplayName("a missing or null tasks list is a failed call, and the plan stays")
    void a_missing_or_null_tasks_list_is_refused_and_the_plan_stays() {
      update(sending(task("First", Plan.Status.PENDING)));

      ToolResult omitted = update("{}");
      ToolResult nulled = update("{\"tasks\":null}");

      assertThat(List.of(omitted, nulled))
          .allSatisfy(result -> {
            assertThat(result.failed()).isTrue();
            assertThat(said(result)).isEqualTo("Missing: tasks.");
          });
      assertThat(plans.find(thisAgent).orElseThrow().tasks())
          .containsExactly(new Plan.Task("First", Plan.Status.PENDING));
    }

    @Test
    @DisplayName("the tool declares its wire shape, name, and description")
    void the_tool_describes_itself() {
      List<ToolDescriptor> tools = chat.tools();

      assertThat(tools).hasSize(1);
      assertThat(tools.getFirst().arguments().json())
          .contains("\"tasks\"", "\"title\"", "\"status\"", "PENDING", "IN_PROGRESS", "DONE");
      assertThat(tools.getFirst().arguments().json())
          .contains("\"tasks\":{\"type\":\"array\"", "\"required\":[\"tasks\"]");
      assertThat(tools.getFirst().name()).isEqualTo("update_plan");
      assertThat(tools.getFirst().description()).contains("COMPLETE list");
    }
  }

  @Nested
  @DisplayName("the plan as ambient background")
  class AsAmbient {

    /** What the model is shown of the plan on the way into a turn. */
    private List<Section> ambient() {
      return chat.turn(thisAgent).getFirst().activeTurn().ambient().stream()
          .filter(section -> section.kind().equals("plan"))
          .toList();
    }

    private String shown() {
      assertThat(ambient()).hasSize(1);
      return ambient().getFirst().text();
    }

    private void planned(String... titles) {
      update(
          sending(
              Stream.of(titles)
                  .map(title -> task(title, Plan.Status.PENDING))
                  .toArray(String[]::new)));
    }

    /** A heading over no tasks tells a model it has a plan, which is a claim. */
    @Test
    @DisplayName("an agent with no plan contributes nothing at all")
    void no_plan_offers_no_ambient_at_all() {
      assertThat(ambient()).isEmpty();
    }

    @Test
    @DisplayName("the WHOLE plan reaches the model, not an index of it")
    void every_task_is_shown() {
      planned("Read the spec", "Write the code", "Ship it");

      assertThat(shown()).contains("Read the spec").contains("Write the code").contains("Ship it");
    }

    @Test
    @DisplayName("each task is marked with where it stands")
    void status_is_visible_per_task() {
      update(
          sending(
              task("Done one", Plan.Status.DONE),
              task("Doing one", Plan.Status.IN_PROGRESS),
              task("Later one", Plan.Status.PENDING)));

      assertThat(shown())
          .isEqualTo(
              "- [x] Done one\n- [>] Doing one\n- [ ] Later one\n"
                  + "Keep this current with the update_plan tool as you work.");
    }

    @Test
    @DisplayName("it says which background this is, so an adapter can label it")
    void the_ambient_is_kinded_plan() {
      planned("something");

      assertThat(ambient()).extracting(Section::kind).containsExactly("plan");
    }

    @Test
    @DisplayName("it is asked afresh, so a task added now is visible now")
    void the_ambient_reflects_the_plan_as_it_stands() {
      assertThat(ambient()).isEmpty();

      planned("Just planned");
      assertThat(shown()).contains("Just planned");

      update(sending());
      assertThat(ambient()).as("and an emptied plan stops being mentioned").isEmpty();
    }

    @Test
    void the_plan_is_shown_as_it_is_before_each_call() {
      List<InferenceContext> contexts =
          chat.turn(
              thisAgent,
              updating(task("Read", Plan.Status.PENDING)),
              updating(task("Read", Plan.Status.IN_PROGRESS)),
              updating(task("Read", Plan.Status.DONE)));

      assertThat(contexts).hasSize(4);
      var last = contexts.getLast().activeTurn();
      var points =
          Stream.concat(Stream.of(last.ambient()), last.exchanges().stream().map(Exchange::ambient))
              .map(sections -> sections.stream().map(Section::text).toList())
              .toList();
      String rest = " Read\nKeep this current with the update_plan tool as you work.";
      assertThat(points)
          .containsExactly(
              List.of(), List.of("- [ ]" + rest), List.of("- [>]" + rest), List.of("- [x]" + rest));
    }

    /** One agent's plan is not another's, which is the whole reason a tool is told whose. */
    @Test
    void another_agents_plan_is_not_this_agents_ambient() {
      update(sending());
      plans.save(
          Calls.agent(),
          new Plan(List.of(new Plan.Task("Somebody else's task", Plan.Status.PENDING))));

      assertThat(ambient()).isEmpty();
    }

    @Test
    void agents_keep_their_plans_apart() {
      AgentId other = Calls.agent();
      planned("Mine alone");
      chat.call(other, "update_plan", sending(task("Theirs alone", Plan.Status.PENDING)));

      assertThat(shown()).contains("Mine alone").doesNotContain("Theirs alone");
      assertThat(plans.find(other).orElseThrow().tasks())
          .extracting(Plan.Task::title)
          .containsExactly("Theirs alone");
      assertThat(chat.turn(other).getFirst().activeTurn().ambient())
          .extracting(Section::text)
          .singleElement()
          .asString()
          .contains("Theirs alone")
          .doesNotContain("Mine alone");
    }
  }

  @Nested
  class Installing {

    @Test
    @DisplayName("one call equips an agent with the plan ambient and the update_plan tool")
    void the_feature_installs_the_ambient_and_the_tool() {
      update(sending(task("Read", Plan.Status.PENDING)));

      InferenceContext shown = chat.turn(thisAgent).getFirst();

      assertThat(shown.activeTurn().ambient()).hasSize(1);
      assertThat(shown.tools()).extracting(ToolDescriptor::name).containsExactly("update_plan");
    }
  }
}
