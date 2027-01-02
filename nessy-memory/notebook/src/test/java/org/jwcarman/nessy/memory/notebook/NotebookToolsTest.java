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
package org.jwcarman.nessy.memory.notebook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.jwcarman.nessy.memory.notebook.Chat.said;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.ToolResult;

@Tag("container")
@DisplayName("The notebook a model works with")
class NotebookToolsTest {

  // Fresh per test: the database is shared by the whole JVM, and an agent is the unit of isolation.
  private final AgentId thisAgent = Calls.agent();
  private final AgentType type = Chat.freshType();

  private Notebook notebook;
  private Chat chat;

  @BeforeEach
  void fresh() {
    notebook = new JdbcNotebook(Calls.database(), type, Calls.codecs());
    chat = new Chat(type, NotebookTools.feature(notebook));
  }

  @AfterEach
  void close() {
    chat.close();
  }

  private ToolDescriptor offered(String name) {
    return chat.tools().stream().filter(tool -> tool.name().equals(name)).findFirst().orElseThrow();
  }

  private ToolResult remember(String hook, String body) {
    return chat.call(
        thisAgent, "remember", "{\"hook\":\"" + hook + "\",\"body\":\"" + body + "\"}");
  }

  private ToolResult revise(String id, String hook, String body) {
    return chat.call(
        thisAgent,
        "revise",
        "{\"id\":\"" + id + "\",\"hook\":\"" + hook + "\",\"body\":\"" + body + "\"}");
  }

  private ToolResult recall(String id) {
    return chat.call(thisAgent, "recall", "{\"id\":\"" + id + "\"}");
  }

  private ToolResult forget(String id) {
    return chat.call(thisAgent, "forget", "{\"id\":\"" + id + "\"}");
  }

  private static String index(InferenceContext context) {
    assertThat(Chat.texts(context.state(), "notebook")).hasSize(1);
    return Chat.texts(context.state(), "notebook").getFirst();
  }

  @Nested
  class Remembering {

    /**
     * The description is the line a model reads closely. A 30B local model given a description that
     * said nothing about what a note is for saved its own answers to trivia questions, whatever the
     * system prompt said. The tool has to say it.
     */
    @Test
    void the_description_says_what_a_note_is_for_and_what_it_is_not() {
      String description = offered("remember").description();

      assertThat(description).contains("the user").contains("never").contains("own answers");
    }

    @Test
    void files_a_note_and_tells_the_model_its_id() {
      ToolResult result = remember("Prefers terse answers", "Short answers.");

      String id = notebook.headings(thisAgent).getFirst().id();
      assertThat(result.failed()).isFalse();
      assertThat(said(result)).isEqualTo("Remembered as '" + id + "'.");
      assertThat(notebook.find(thisAgent, id).orElseThrow().body()).isEqualTo("Short answers.");
    }

    /**
     * The id is the whole difference between adding and overwriting, and the model states it.
     *
     * <p>Two notes, because remember has exactly one job and replacing is not it.
     */
    @Test
    void remembering_twice_files_two_notes() {
      remember("a hook", "one");
      remember("a hook", "two");

      assertThat(notebook.headings(thisAgent)).hasSize(2);
    }

    /**
     * The tool has no slot for an id, which is the point: a ten-character random id is exactly the
     * kind a model produces plausibly and wrongly.
     */
    @Test
    @DisplayName("revising is a different tool, so an id cannot be invented here")
    void remember_takes_no_id_at_all() {
      ToolDescriptor remember = offered("remember");

      assertThat(remember.arguments().json())
          .contains("\"hook\"", "\"body\"")
          .doesNotContain("\"id\"");
    }

    /**
     * A model that sends nonsense gets something it can read and retry from. A thrown exception
     * would fail the whole turn for a mistake the model could have fixed itself.
     */
    @Test
    @DisplayName("a blank hook is a failed call, not a failed turn")
    void a_blank_hook_comes_back_as_an_error() {
      ToolResult result = remember(" ", "body");

      assertThat(result.failed()).isTrue();
      assertThat(said(result)).isEqualTo("hook must not be blank");
      assertThat(notebook.headings(thisAgent)).isEmpty();
    }
  }

  @Nested
  class Revising {

    @Test
    void replaces_the_note_in_place() {
      Notebook.Entry first = notebook.write(thisAgent, "Prefers terse", "old");

      ToolResult result = revise(first.id(), "Prefers terse", "new");

      assertThat(said(result)).isEqualTo("Replaced '" + first.id() + "'.");
      assertThat(notebook.headings(thisAgent)).hasSize(1);
      assertThat(notebook.find(thisAgent, first.id()).orElseThrow().body()).isEqualTo("new");
    }

    @Test
    @DisplayName("an id naming nothing points the model back at its index")
    void revising_a_note_that_is_gone_is_an_error() {
      ToolResult result = revise("nosuchid00", "h", "b");

      assertThat(result.failed()).isTrue();
      assertThat(said(result))
          .isEqualTo("no note with id 'nosuchid00' -- check the notebook index in your context");
      assertThat(notebook.headings(thisAgent)).isEmpty();
    }
  }

  @Nested
  class Recalling {

    @Test
    void returns_the_body() {
      Notebook.Entry plans = notebook.write(thisAgent, "What we are doing", "Ship on Friday.");

      ToolResult result = recall(plans.id());

      assertThat(result.failed()).isFalse();
      assertThat(said(result)).isEqualTo("Ship on Friday.");
    }

    @Test
    @DisplayName("an unknown name points the model back at its own index")
    void an_unknown_name_is_an_error_naming_the_index() {
      ToolResult result = recall("ghost");

      assertThat(result.failed()).isTrue();
      assertThat(said(result)).contains("ghost").contains("notebook index");
    }
  }

  @Nested
  class Installing {

    @Test
    @DisplayName("one call equips an agent with the index and the four tools")
    void the_feature_installs_the_index_and_the_four_tools() {
      InferenceContext shown = chat.turn(thisAgent).getFirst();

      assertThat(shown.state()).hasSize(1);
      assertThat(shown.tools())
          .extracting(ToolDescriptor::name)
          .containsExactlyInAnyOrder("remember", "revise", "recall", "forget");
    }
  }

  @Nested
  class Forgetting {

    @Test
    void removes_the_note() {
      Notebook.Entry stale = notebook.write(thisAgent, "Old news", "body");

      ToolResult result = forget(stale.id());

      assertThat(said(result)).isEqualTo("Forgotten '" + stale.id() + "'.");
      assertThat(notebook.find(thisAgent, stale.id())).isEmpty();
    }

    @Test
    void forgetting_an_absent_note_still_confirms() {
      ToolResult result = forget("neverthere");

      assertThat(result.failed()).isFalse();
    }
  }

  @Nested
  @DisplayName("the index")
  class Index {

    /** What the model is shown on the way into a turn. */
    private String shown() {
      return index(chat.turn(thisAgent).getFirst());
    }

    /**
     * An empty notebook says that it is empty: a model that sees a {@code recall} tool and no index
     * takes recall for a search and invents an id.
     */
    @Test
    @DisplayName("an agent with no notes is told so, and nothing more")
    void an_empty_notebook_says_so() {
      assertThat(shown()).isEqualTo("There are no notes in this notebook.");
    }

    @Test
    void names_and_hooks_reach_the_model() {
      Notebook.Entry note = notebook.write(thisAgent, "Prefers terse answers", "body");

      assertThat(shown())
          .isEqualTo(
              "Notes you wrote, by id:\n- "
                  + note.id()
                  + " — Prefers terse answers\n"
                  + "Maintain these with the remember and forget tools, and read one in full with"
                  + " recall when it is relevant.");
    }

    @Test
    @DisplayName("bodies do not: the model asks for those, which is the whole design")
    void bodies_stay_out_of_the_context() {
      notebook.write(thisAgent, "Prefers terse", "THE SECRET BODY");

      assertThat(shown()).doesNotContain("THE SECRET BODY");
    }

    @Test
    @DisplayName("it is asked each turn, so a note written is visible and a gone one is gone")
    void the_index_reflects_the_notebook_as_it_stands() {
      assertThat(shown()).contains("There are no notes in this notebook.");

      Notebook.Entry note = notebook.write(thisAgent, "Just written", "body");
      assertThat(shown()).contains("Just written");

      notebook.forget(thisAgent, note.id());
      assertThat(shown())
          .as("and stops saying it the moment it stops being true")
          .doesNotContain("Just written")
          .contains("There are no notes in this notebook.");
    }

    @Test
    void a_note_written_in_a_turn_is_in_the_index_of_the_next() {
      var during =
          chat.turn(
              thisAgent,
              new Chat.Ask("remember", "{\"hook\":\"Likes tea\",\"body\":\"Green tea.\"}"));

      assertThat(during).hasSize(2);
      assertThat(during)
          .extracting(NotebookToolsTest::index)
          .containsOnly("There are no notes in this notebook.");
      assertThat(shown()).contains("Likes tea");
    }

    /** One agent's notes are not another's, which is the whole reason a tool is told whose. */
    @Test
    void another_agents_notes_are_not_in_this_agents_index() {
      notebook.write(Calls.agent(), "Somebody else's note", "body");

      assertThat(shown())
          .doesNotContain("Somebody else's note")
          .contains("There are no notes in this notebook.");
    }

    @Test
    void agents_keep_their_notes_apart() {
      AgentId other = Calls.agent();
      remember("Mine alone", "body");
      chat.call(other, "remember", "{\"hook\":\"Theirs alone\",\"body\":\"body\"}");

      assertThat(shown()).contains("Mine alone").doesNotContain("Theirs alone");
      assertThat(index(chat.turn(other).getFirst()))
          .contains("Theirs alone")
          .doesNotContain("Mine alone");
      assertThat(notebook.headings(thisAgent))
          .extracting(Notebook.Heading::hook)
          .containsExactly("Mine alone");
    }
  }
}
