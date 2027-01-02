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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

@Tag("container")
@DisplayName("A notebook an agent keeps")
class JdbcNotebookTest {

  // Fresh per test: the database is shared by the whole JVM, and an agent is the unit of isolation.
  private final AgentId agentOne = Calls.agent();
  private final AgentId agentTwo = Calls.agent();

  private Notebook notebook;

  @BeforeEach
  void fresh() {
    notebook = new JdbcNotebook(Calls.database(), Calls.TYPE, Calls.codecs());
  }

  @Test
  void a_fresh_agent_has_written_nothing() {
    assertThat(notebook.headings(agentOne)).isEmpty();
    assertThat(notebook.find(agentOne, "anything")).isEmpty();
  }

  @Test
  void a_written_note_comes_back_whole() {
    Notebook.Entry written =
        notebook.write(agentOne, "Prefers terse answers", "Short. Metric units.");

    assertThat(notebook.find(agentOne, written.id())).contains(written);
  }

  @Test
  @DisplayName("an id is minted, short, and never chosen by the caller")
  void ids_are_minted() {
    Notebook.Entry written = notebook.write(agentOne, "hook", "body");

    assertThat(written.id()).hasSize(10).matches("[bcdfghjkmnpqrstvwxz23456789]+");
  }

  /**
   * Two notes filed with identical text are still two notes. Under the old scheme they were one,
   * because the name was the key and identical notes chose identical names.
   */
  @Test
  void two_notes_that_say_the_same_thing_are_still_two_notes() {
    Notebook.Entry first = notebook.write(agentOne, "same hook", "same body");
    Notebook.Entry second = notebook.write(agentOne, "same hook", "same body");

    assertThat(first.id()).isNotEqualTo(second.id());
    assertThat(notebook.headings(agentOne)).hasSize(2);
  }

  @Test
  @DisplayName("revising replaces in place, keeping the id the model already has")
  void revising_replaces_the_note() {
    Notebook.Entry written = notebook.write(agentOne, "Prefers terse", "old");

    notebook.revise(agentOne, written.id(), "Prefers terse", "new");

    assertThat(notebook.headings(agentOne)).hasSize(1);
    assertThat(notebook.find(agentOne, written.id()).orElseThrow().body()).isEqualTo("new");
  }

  @Test
  @DisplayName("revising a note that is gone says so rather than filing a new one")
  void revising_an_unknown_id_does_nothing() {
    assertThat(notebook.revise(agentOne, "nosuchid00", "hook", "body")).isEmpty();
    assertThat(notebook.headings(agentOne)).isEmpty();
  }

  @Test
  void forgetting_removes_it() {
    Notebook.Entry written = notebook.write(agentOne, "Prefers terse", "body");

    notebook.forget(agentOne, written.id());

    assertThat(notebook.find(agentOne, written.id())).isEmpty();
    assertThat(notebook.headings(agentOne)).isEmpty();
  }

  @Test
  @DisplayName("forgetting what was never there is not an error: forgetting twice is forgetting")
  void forgetting_an_absent_note_is_a_no_op() {
    notebook.forget(agentOne, "never-written");

    assertThat(notebook.headings(agentOne)).isEmpty();
  }

  /**
   * The index is read on every turn, so its order must not shuffle — a context that changes without
   * the notes changing invalidates a cached prefix for nothing.
   */
  @Test
  @DisplayName("headings keep the order the notes were written in")
  void headings_are_in_writing_order() {
    notebook.write(agentOne, "first", "a");
    notebook.write(agentOne, "second", "b");
    notebook.write(agentOne, "third", "c");

    assertThat(notebook.headings(agentOne))
        .extracting(Notebook.Heading::hook)
        .containsExactly("first", "second", "third");
  }

  @Test
  @DisplayName("a heading carries the hook and NOT the body — that absence is the point")
  void headings_carry_no_bodies() {
    notebook.write(agentOne, "A hook", "a body nobody asked for yet");

    List<Notebook.Heading> headings = notebook.headings(agentOne);

    assertThat(headings).hasSize(1);
    assertThat(headings.getFirst().hook()).isEqualTo("A hook");
    assertThat(headings.toString()).doesNotContain("a body nobody asked for yet");
  }

  @Test
  void agents_do_not_read_each_others_notes() {
    Notebook.Entry mine = notebook.write(agentOne, "Mine", "private");

    assertThat(notebook.headings(agentTwo)).isEmpty();
    assertThat(notebook.find(agentTwo, mine.id())).isEmpty();
  }

  @Nested
  @DisplayName("the row a note is kept in")
  class Rows {

    private List<UUID> ids() {
      return JdbcClient.create(Calls.database())
          .sql("SELECT id FROM nessy_note WHERE agent_id = ? ORDER BY id")
          .params(agentOne.value().toString())
          .query(UUID.class)
          .list();
    }

    @Test
    void each_row_has_an_id_of_version_7_made_here() {
      notebook.write(agentOne, "first", "a");
      notebook.write(agentOne, "second", "b");

      assertThat(ids()).hasSize(2).allMatch(id -> id.version() == 7);
    }

    @Test
    void a_note_id_is_one_note_of_one_agent() {
      Notebook.Entry written = notebook.write(agentOne, "hook", "body");
      var copy =
          JdbcClient.create(Calls.database())
              .sql(
                  "INSERT INTO nessy_note (id, agent_type, agent_id, note_id, hook, body)"
                      + " SELECT ?, agent_type, agent_id, note_id, hook, body FROM nessy_note"
                      + " WHERE agent_id = ? AND note_id = ?")
              .params(UUID.randomUUID(), agentOne.value().toString(), written.id());

      assertThatThrownBy(copy::update).isInstanceOf(DuplicateKeyException.class);
    }
  }

  @Nested
  @DisplayName("with a storage transform applied")
  class Encoded {

    private static final String HOOK = "Prefers Bluebird-4471 over every other bird";
    private static final String BODY = "Account 9087-1123 belongs to Ms. Okonkwo-Reyes";

    private final DataSource database = Calls.database();
    private final Notebook encoded = new JdbcNotebook(database, Calls.TYPE, Calls.transforming());

    private String rawColumn(String column, Notebook.Entry entry) {
      return Calls.raw(
          database,
          "SELECT " + column + " FROM nessy_note WHERE agent_id = ? AND note_id = ?",
          agentOne.value().toString(),
          entry.id());
    }

    @Test
    void the_stored_hook_does_not_contain_the_text() {
      Notebook.Entry written = encoded.write(agentOne, HOOK, BODY);

      assertThat(rawColumn("hook", written))
          .doesNotContain("Bluebird")
          .doesNotContain("4471")
          .doesNotContain("Prefers");
    }

    @Test
    void the_stored_body_does_not_contain_the_text() {
      Notebook.Entry written = encoded.write(agentOne, HOOK, BODY);

      assertThat(rawColumn("body", written))
          .doesNotContain("9087-1123")
          .doesNotContain("Okonkwo")
          .doesNotContain("Account");
    }

    @Test
    void a_revision_is_stored_through_the_codec_too() {
      Notebook.Entry written = encoded.write(agentOne, "first hook", "first body");

      encoded.revise(agentOne, written.id(), HOOK, BODY);

      assertThat(rawColumn("hook", written)).doesNotContain("Bluebird");
      assertThat(rawColumn("body", written)).doesNotContain("Okonkwo");
    }

    @Test
    void the_notebook_reads_its_own_writes_back_exactly() {
      Notebook.Entry written = encoded.write(agentOne, HOOK, BODY);

      assertThat(encoded.find(agentOne, written.id())).contains(written);
      assertThat(encoded.headings(agentOne))
          .containsExactly(new Notebook.Heading(written.id(), HOOK));
    }

    @Test
    void a_notebook_built_without_the_transform_cannot_read_what_it_wrote() {
      Notebook.Entry written = encoded.write(agentOne, HOOK, BODY);
      Notebook plain = new JdbcNotebook(database, Calls.TYPE, Calls.codecs());
      String id = written.id();

      assertThatThrownBy(() -> plain.find(agentOne, id)).isInstanceOf(RuntimeException.class);
    }
  }

  @Nested
  @DisplayName("an entry")
  class Entries {

    @Test
    void refuses_a_blank_id() {
      assertThatThrownBy(() -> new Notebook.Entry(" ", "hook", "body"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("id");
    }

    @Test
    @DisplayName("refuses a blank hook, because a hook is what the index is made of")
    void refuses_a_blank_hook() {
      assertThatThrownBy(() -> new Notebook.Entry("id", "", "body"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("hook");
    }

    @Test
    void refuses_a_blank_body() {
      assertThatThrownBy(() -> new Notebook.Entry("id", "hook", ""))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("body");
    }
  }
}
