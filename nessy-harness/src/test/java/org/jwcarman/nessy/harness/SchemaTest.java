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

import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class SchemaTest {

  private final JdbcClient database = JdbcClient.create(Harnesses.dataSource());

  @Test
  void turns_are_indexed_by_the_path_they_took() {
    var index =
        database
            .sql(
                "SELECT indexdef FROM pg_indexes"
                    + " WHERE indexname = 'ix_nessy_agent_turn_trajectory'")
            .query(String.class)
            .single();

    assertThat(index).contains("(agent_type, trajectory_version, trajectory_hash)");
  }

  @Test
  void no_table_makes_its_own_ids() {
    var tables =
        database
            .sql(
                "SELECT table_name FROM information_schema.tables"
                    + " WHERE table_schema = 'public' AND table_name LIKE 'nessy\\_%'")
            .query(String.class)
            .list();
    assertThat(tables)
        .contains(
            "nessy_backlog",
            "nessy_fact",
            "nessy_owed",
            "nessy_agent_turn",
            "nessy_known_trajectory");

    var numbered =
        database
            .sql(
                """
                SELECT table_name || '.' || column_name FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name LIKE 'nessy\\_%'
                  AND (is_identity = 'YES' OR column_default LIKE 'nextval%')
                """)
            .query(String.class)
            .list();
    var sequences =
        database
            .sql(
                "SELECT sequence_name FROM information_schema.sequences"
                    + " WHERE sequence_name LIKE 'nessy\\_%'")
            .query(String.class)
            .list();

    assertThat(numbered).isEmpty();
    assertThat(sequences).isEmpty();
  }
}
