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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.Fingerprint;
import org.jwcarman.nessy.api.Trajectory;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.TurnOutcome;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.ToolName;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class TurnListenerTest {

  private static final TurnId TURN = TurnId.of(1);

  private static final AgentId ONE = AgentId.random();
  private static final CallId CALL = CallId.of("a");
  private static final ToolName PAY = ToolName.of("pay");

  private static final List<TurnEvent> EVERY_KIND =
      List.of(
          new TurnEvent.TurnStarted(TURN),
          new TurnEvent.ModelCalled(TURN),
          new TurnEvent.TextDelta(TURN, "text"),
          new TurnEvent.ThinkingDelta(TURN, "thought"),
          new TurnEvent.ToolCallRequested(TURN, CALL, PAY),
          new TurnEvent.ApprovalRequested(TURN, CALL, PAY),
          new TurnEvent.ToolCallCompleted(TURN, CALL, PAY, false),
          new TurnEvent.SubagentEvent(TURN, CALL, new TurnEvent.TurnStarted(TURN)),
          new TurnEvent.TurnEnded(
              TURN,
              new Trajectory(
                  List.of(), TurnOutcome.ANSWERED, new Fingerprint((short) 1, "0".repeat(64)))));

  @Test
  void every_kind_has_a_method_of_its_own_and_each_hears_only_its_kind() {
    List<String> heard = new ArrayList<>();
    var listener =
        TurnListener.of(on ->
            on.onTurnStarted((_, _) -> heard.add("started"))
                .onModelCalled((_, _) -> heard.add("model"))
                .onTextDelta((_, e) -> heard.add(e.text()))
                .onThinkingDelta((_, e) -> heard.add(e.text()))
                .onToolCallRequested((_, e) -> heard.add("requested " + e.toolName()))
                .onApprovalRequested((_, e) -> heard.add("approval " + e.toolName()))
                .onToolCallCompleted((_, e) -> heard.add("completed " + e.callId()))
                .onSubagentEvent((_, e) -> heard.add("subagent " + e.callId()))
                .onTurnEnded((_, _) -> heard.add("ended")));

    EVERY_KIND.forEach(event -> listener.on(ONE, event));

    assertThat(heard)
        .containsExactly(
            "started",
            "model",
            "text",
            "thought",
            "requested pay",
            "approval pay",
            "completed a",
            "subagent a",
            "ended");
  }

  @Test
  void handlers_for_one_event_run_in_the_order_they_were_added_and_are_told_the_agent() {
    List<String> heard = new ArrayList<>();
    var listener =
        TurnListener.of(on ->
            on.onTurnStarted((agentId, _) -> heard.add("first " + agentId.value()))
                .onTurnStarted((_, _) -> heard.add("second")));

    listener.on(ONE, new TurnEvent.TurnStarted(TURN));
    listener.on(ONE, new TurnEvent.ModelCalled(TURN));

    assertThat(heard).containsExactly("first " + ONE.value(), "second");
  }

  @Test
  void made_async_is_told_on_another_thread_and_what_it_throws_goes_no_further()
      throws InterruptedException {
    var ran = new CountDownLatch(1);
    List<String> threads = new CopyOnWriteArrayList<>();
    TurnListener broken =
        (agentId, event) -> {
          threads.add(Thread.currentThread().getName());
          ran.countDown();
          throw new IllegalStateException("the listener failed");
        };
    var listener = broken.async();

    listener.on(ONE, new TurnEvent.TurnStarted(TURN));

    assertThat(ran.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(threads).containsExactly("nessy-listener");
    assertThat(listener.async()).isSameAs(listener);
  }
}
