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
import static org.jwcarman.nessy.harness.Harnesses.QUICK;
import static org.jwcarman.nessy.harness.Harnesses.call;
import static org.jwcarman.nessy.harness.Harnesses.callingThenAnswering;
import static org.jwcarman.nessy.harness.Harnesses.running;
import static org.jwcarman.nessy.harness.Harnesses.tool;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.api.tool.ReplyOutcome;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceResult.Failure.Kind;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;

/** An application that stops and starts again, on what it saved. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class RestartTest {

  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final Turns turns = new Turns();
  private final List<HarnessFactory> started = new ArrayList<>();

  @AfterEach
  void close() {
    started.forEach(HarnessFactory::close);
  }

  /** Another run of the application. */
  private HarnessFactory start() {
    return start(QUICK);
  }

  private HarnessFactory start(Timing timing) {
    var factory = Harnesses.factory(timing);
    started.add(factory);
    return factory;
  }

  @Test
  void an_approval_given_after_a_restart_lets_the_call_run_once() {
    var paid = new AtomicInteger();
    var inbox = new CopyOnWriteArrayList<ApprovalRequest>();
    var pay = call("a", "pay");
    var model = new ScriptedModel(callingThenAnswering(pay));
    var payments =
        tool(
            "pay",
            it -> {
              paid.incrementAndGet();
              return ToolResult.of(it, "paid");
            });
    Approver askingAPerson =
        request -> {
          inbox.add(request);
          return Awaited.deferred();
        };
    var first = start();
    var before = harness(first, model, config -> config.tool(payments, askingAPerson));
    before.tell(agent, "pay it");
    await()
        .atMost(LIMIT)
        .until(() ->
            running(before).events(agent).stream()
                .anyMatch(AgentEvent.ApprovalDeferred.class::isInstance));
    first.close();

    var second = start();
    harness(second, model, config -> config.tool(payments, askingAPerson));
    var key = inbox.getFirst().idempotencyKey();
    var once = second.replies().approve(type, agent, key, ApprovalResult.approvedBy("dana"));
    var again = second.replies().approve(type, agent, key, ApprovalResult.approvedBy("dana"));
    var turn = turns.atLeast(1).getFirst();

    assertThat(once).isEqualTo(new ReplyOutcome.Applied());
    assertThat(again).isEqualTo(new ReplyOutcome.Ignored());
    assertThat(turn.exchanges().getLast().results()).containsExactly(ToolResult.of(pay, "paid"));
    assertThat(turn.result()).contains(new Turn.Result.Answered(Samples.answer("done").content()));
    assertThat(paid).hasValue(1);
    assertThat(inbox).hasSize(1);
  }

  @Test
  void an_approval_of_a_tool_that_is_gone_after_a_restart_leaves_no_row_behind() {
    var unhurried =
        new Timing(
            QUICK.attempt(),
            QUICK.approvalPatience(),
            List.of(Duration.ofSeconds(2), Duration.ofSeconds(2)),
            QUICK.pollEvery());
    var pay = call("a", "pay");
    var model = new ScriptedModel(callingThenAnswering(pay));
    var asked = new CountDownLatch(1);
    var first = start(unhurried);
    harness(
            first,
            model,
            config ->
                config.tool(
                    Harnesses.echo("pay"),
                    _ -> {
                      asked.countDown();
                      throw new IllegalStateException("the desk is closed");
                    }))
        .tell(agent, "pay it");
    await().atMost(LIMIT).until(() -> asked.getCount() == 0);
    first.close();
    assertThat(Harnesses.approvalTasks(agent)).isEqualTo(1);

    harness(start(unhurried), model, config -> {});
    var turn = turns.atLeast(1).getFirst();

    assertThat(turn.exchanges().getLast().results())
        .containsExactly(ToolResult.failed(pay, "there is no tool named 'pay'"));
    assertThat(Harnesses.approvalTasks(agent)).isZero();
  }

  @Test
  void refusals_in_a_row_are_counted_across_a_restart_until_an_answer() {
    var model =
        new ScriptedModel(context ->
            switch (((Block.Text) context.activeTurn().input().getFirst()).text()) {
              case "bad" -> Samples.refusal();
              case "broken" -> Samples.failure(Kind.PERMANENT);
              default -> Samples.answer("ok");
            });
    var first = start();
    var before = harness(first, model, config -> {});
    before.tell(agent, "bad");
    turns.atLeast(1);
    assertThat(running(before).state(agent).refusals()).isEqualTo(1);
    first.close();

    var after = harness(start(), model, config -> {});
    after.tell(agent, "bad");
    turns.atLeast(2);
    assertThat(running(after).state(agent).refusals()).isEqualTo(2);
    after.tell(agent, "broken");
    assertThat(turns.atLeast(3).getLast().result()).contains(new Turn.Result.Failed());
    assertThat(running(after).state(agent).refusals()).isEqualTo(2);
    after.tell(agent, "good");
    turns.atLeast(4);
    assertThat(running(after).state(agent).refusals()).isZero();
  }

  private TellHarness<String> harness(
      HarnessFactory factory,
      ScriptedModel model,
      Customizer<HarnessBuilder.Settings<String, Void>> more) {
    var settings =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You pay bills.")
            .inference(model, OPTIONS)
            .listener(turns.of(factory, type));
    more.customize(settings);
    return settings.build();
  }
}
