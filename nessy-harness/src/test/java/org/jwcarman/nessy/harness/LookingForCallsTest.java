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

import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.QUICK;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.engine.core.AgentState;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/** Looking for the calls that wait for another agent. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class LookingForCallsTest {

  @Test
  void an_error_while_looking_does_not_end_the_looking() {
    var parent = Harnesses.freshType();
    var failing = new AtomicBoolean();
    var failingOnce =
        new DelegatingDataSource(Harnesses.dataSource()) {
          @Override
          public Connection getConnection() throws SQLException {
            if (failing.compareAndSet(true, false)) {
              throw new NoClassDefFoundError("the first look");
            }
            return super.getConnection();
          }
        };
    List<SubagentCalls.Open> finished = new CopyOnWriteArrayList<>();
    try (var server = Harnesses.server()) {
      var child =
          server.factory.createAsk(
              Harnesses.freshType(),
              String.class,
              String.class,
              config ->
                  config
                      .instructions("You check.")
                      .inference(new ScriptedModel(_ -> Samples.answer("fine")), OPTIONS));
      var jdbc = new JdbcTemplate(failingOnce);
      var calls =
          new SubagentCalls(
              jdbc,
              parent,
              Harnesses.transactions(),
              new Backlog(jdbc, parent),
              Map.of("check", new SubagentCalls.Subagent("check", "Checks.", child)),
              _ -> AgentState.idle(Seq.NONE));
      JdbcClient.create(Harnesses.dataSource())
          .sql(
              """
              INSERT INTO nessy_subagent_call (idempotency_key, agent_type, agent_id, task_id,
                turn, request_seq, call_id, tool, answer_id)
              VALUES (?, ?, ?, ?, 1, 2, 'c', 'check', 'gone')
              """)
          .params(UUID.randomUUID(), parent.value(), AgentId.random().value(), UUID.randomUUID())
          .update();
      failing.set(true);
      try {
        calls.listen(QUICK.pollEvery(), (call, _) -> finished.add(call));

        await().atMost(LIMIT).until(() -> !finished.isEmpty());
      } finally {
        calls.close();
      }
    }
  }
}
