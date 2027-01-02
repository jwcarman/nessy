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
package org.jwcarman.nessy.examples.chatweb;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import java.util.TreeSet;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.mimeo.MimeoDatabase;
import org.jwcarman.nessy.test.ScriptedModel;
import org.jwcarman.varve.InferenceProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Every table Nessy creates, as this application sees them: the harness's, the summaries', the
 * notebook's and the plan's.
 *
 * <p>The guard is an allowlist of the columns that may be text, rather than a list of the columns
 * that must be bytes. A new content column added as {@code TEXT} is not on the list, so the test
 * fails and the person adding it has to decide whether it is content (make it {@code BYTEA} and
 * encode it) or an identifier, a status or plumbing (name it here, with the reason). A list of
 * bytes columns alone would let the same mistake through silently.
 */
@Tag("container")
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = "chat.provider=scriptedModels")
@MimeoDatabase
@DisplayName("The columns Nessy creates")
class ContentColumnsTest {

  @TestConfiguration(proxyBeanMethods = false)
  static class ScriptedModelConfiguration {
    @Bean
    InferenceProvider scriptedModels() {
      return ScriptedModel.answers("Noted.");
    }
  }

  /** Columns that are not content: each finds, orders or fences a row, or is plumbing. */
  private static final Set<String> NOT_CONTENT =
      Set.of(
          // The agent's type names whose row it is, and is in the key every query goes by.
          "nessy_approval_task.agent_type",
          "nessy_backlog.agent_type",
          "nessy_content.agent_type",
          "nessy_fact.agent_type",
          "nessy_note.agent_type",
          "nessy_plan_task.agent_type",
          "nessy_agent_turn.agent_type",
          // The agent's id, which the notes and the plan are kept by.
          "nessy_note.agent_id",
          "nessy_plan_task.agent_id",
          // A note's minted id, which is how the model names it back.
          "nessy_note.note_id",
          // A fixed word for where a task stands.
          "nessy_plan_task.status",
          "nessy_owed.agent_type",
          "nessy_subagent_call.agent_type",
          "nessy_summarized.agent_type",
          "nessy_summary.agent_type",
          // A fixed word for who an outcome goes to.
          "nessy_backlog.recipient_kind",
          "nessy_owed.recipient_kind",
          // The id the vendor gave a call.
          "nessy_fact.call_id",
          "nessy_subagent_call.call_id",
          // The model that wrote a summary.
          "nessy_summary.model",
          // The known-trajectory key: the same type, label and hash the turn row holds.
          "nessy_known_trajectory.agent_type",
          "nessy_known_trajectory.label",
          "nessy_known_trajectory.trajectory_hash",
          // A turn's outcome is one fixed word, and its trajectory hash is hex a query matches on.
          "nessy_agent_turn.outcome",
          "nessy_agent_turn.trajectory_hash",
          // Tool names and outcome words: the trajectory's structure, not content.
          "nessy_agent_turn.trajectory",
          // The task label: a category by contract, not content.
          "nessy_agent_turn.label");

  @Autowired private DataSource dataSource;

  private Set<String> columnsOfType(String condition) {
    return new TreeSet<>(
        JdbcClient.create(dataSource)
            .sql(
                "SELECT table_name || '.' || column_name FROM information_schema.columns "
                    + "WHERE table_schema = 'public' AND table_name LIKE 'nessy\\_%' AND "
                    + condition)
            .query(String.class)
            .list());
  }

  @Test
  void any_text_column_is_one_that_is_known_not_to_hold_content() {
    Set<String> textColumns =
        columnsOfType(
            "data_type IN ('text', 'character varying', 'character', 'json', 'jsonb', 'xml', 'ARRAY')");

    assertThat(textColumns).isNotEmpty().isSubsetOf(NOT_CONTENT);
  }

  /** Pawl keeps the agents' events, state and tasks, which hold content too. */
  @Test
  void the_columns_of_pawl_that_hold_content_are_bytes_and_no_other_is_text_unknown() {
    JdbcClient jdbc = JdbcClient.create(dataSource);
    String columns =
        "SELECT table_name || '.' || column_name FROM information_schema.columns "
            + "WHERE table_schema = 'public' AND table_name LIKE 'pawl\\_%' AND data_type ";

    assertThat(jdbc.sql(columns + "= 'bytea'").query(String.class).list())
        .contains("pawl_instance.state", "pawl_event.body", "pawl_task.body");
    assertThat(
            jdbc.sql(columns + "IN ('text', 'character varying', 'json', 'jsonb', 'ARRAY')")
                .query(String.class)
                .list())
        .containsExactlyInAnyOrder(
            "pawl_instance.state_machine",
            "pawl_instance.instance_id",
            "pawl_event.state_machine",
            "pawl_event.instance_id",
            "pawl_task.state_machine",
            "pawl_task.instance_id",
            "pawl_task.trace_context",
            "pawl_task.status");
  }

  @Test
  void the_columns_that_hold_content_are_bytes() {
    Set<String> byteColumns = columnsOfType("data_type = 'bytea'");

    assertThat(byteColumns)
        .contains(
            "nessy_approval_task.evidence",
            "nessy_backlog.input",
            "nessy_backlog.recipient",
            "nessy_content.body",
            "nessy_fact.body",
            "nessy_note.body",
            "nessy_note.hook",
            "nessy_owed.recipient",
            "nessy_plan_task.title",
            "nessy_summary.body");
  }
}
