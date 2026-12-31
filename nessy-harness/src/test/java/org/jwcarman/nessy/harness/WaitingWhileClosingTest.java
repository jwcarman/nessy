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

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.tool.ApprovalRequest;

/** What closing does to a caller who is waiting. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class WaitingWhileClosingTest {

  @Test
  void closing_ends_a_wait_for_an_answer() throws InterruptedException {
    List<ApprovalRequest> inbox = new CopyOnWriteArrayList<>();
    var thrown = new AtomicReference<Exception>();
    try (var server = Harnesses.server()) {
      var pending =
          server
              .factory
              .createAsk(
                  Harnesses.freshType(),
                  String.class,
                  String.class,
                  config ->
                      config
                          .instructions("You pay.")
                          .inference(
                              new ScriptedModel(
                                  Harnesses.callingThenAnswering(Harnesses.call("a", "pay"))),
                              OPTIONS)
                          .tools(
                              Harnesses.echo("pay"),
                              request -> {
                                inbox.add(request);
                                return Awaited.deferred();
                              }))
              .ask(AgentId.random(), "pay it");
      await().atMost(LIMIT).until(() -> !inbox.isEmpty());
      var waiting =
          Thread.ofPlatform()
              .start(() -> {
                try {
                  pending.await(LIMIT);
                } catch (InterruptedException | IllegalStateException e) {
                  thrown.set(e);
                }
              });
      await().atMost(LIMIT).until(() -> waiting.getState() == Thread.State.TIMED_WAITING);

      server.factory.close();

      assertThat(waiting.join(Duration.ofSeconds(5))).as("the wait has ended").isTrue();
      assertThat(thrown.get()).isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void closing_ends_a_wait_for_a_question_that_is_not_committed_yet() {
    var thrown = new AtomicReference<Exception>();
    try (var server = Harnesses.server()) {
      var harness = harness(server);
      Harnesses.transactions()
          .executeWithoutResult(status -> {
            var waiting = waitingFor(harness.ask(AgentId.random(), "well?"), thrown);
            await().atMost(LIMIT).until(() -> waiting.getState() == Thread.State.TIMED_WAITING);

            server.factory.close();

            assertEnded(waiting);
            status.setRollbackOnly();
          });
    }
    assertThat(thrown.get()).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void a_wait_begun_after_closing_ends_at_once() {
    var thrown = new AtomicReference<Exception>();
    try (var server = Harnesses.server()) {
      var harness = harness(server);
      var id = harness.ask(AgentId.random(), "well?").id();

      server.factory.close();

      assertEnded(waitingFor(harness.answer(id), thrown));
    }
    assertThat(thrown.get()).isInstanceOf(IllegalStateException.class);
  }

  /** Its model never answers, so there is nothing to find. */
  private static AskHarness<String, String> harness(Harnesses.Server server) {
    return server.factory.createAsk(
        Harnesses.freshType(),
        String.class,
        String.class,
        config ->
            config
                .instructions("You pay.")
                .inference(
                    new ScriptedModel(Harnesses.callingThenAnswering(Harnesses.call("a", "pay"))),
                    OPTIONS)
                .tools(Harnesses.echo("pay"), _ -> Awaited.deferred()));
  }

  private static Thread waitingFor(
      PendingAnswer<String> pending, AtomicReference<Exception> thrown) {
    return Thread.ofPlatform()
        .start(() -> {
          try {
            pending.await(LIMIT);
          } catch (InterruptedException | IllegalStateException e) {
            thrown.set(e);
          }
        });
  }

  private static void assertEnded(Thread waiting) {
    try {
      assertThat(waiting.join(Duration.ofSeconds(5))).as("the wait has ended").isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }
}
