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

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.nessy.backend.effect.AgentEffect;
import org.jwcarman.nessy.backend.event.ActionRequest;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.core.AgentCommand;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The story of one turn, the first an agent takes: it is told something, asks for two calls, and
 * goes on from there.
 */
final class Stories {

  static final Instant NOW = Instant.parse("2026-01-05T09:00:00Z");
  static final TurnId TURN = TurnId.of(1);

  /** Where the model's request for the two calls sits. */
  static final Seq REQUEST = Seq.of(2);

  static final Usage USAGE = Usage.of("model", 100, 10);
  static final PayloadRef INPUT = PayloadRef.of("input");
  static final PayloadRef ANSWER = PayloadRef.of("answer");

  static final CallId READ = CallId.of("read-1");
  static final CallId PAY = CallId.of("pay-1");
  static final ToolName READ_TOOL = ToolName.of("read");
  static final ToolName PAY_TOOL = ToolName.of("pay");
  static final IdempotencyKey READ_KEY = IdempotencyKey.of(new UUID(0, 1));
  static final IdempotencyKey PAY_KEY = IdempotencyKey.of(new UUID(0, 2));

  static final List<ActionRequest> ACTIONS =
      List.of(
          new ActionRequest.ToolCall(READ, READ_TOOL, "Read the books", READ_KEY),
          new ActionRequest.ToolCall(PAY, PAY_TOOL, "Pay the bill", PAY_KEY));

  static final AgentEffect.Approve APPROVE_READ =
      new AgentEffect.Approve(TURN, REQUEST, READ, READ_TOOL, READ_KEY);
  static final AgentEffect.Approve APPROVE_PAY =
      new AgentEffect.Approve(TURN, REQUEST, PAY, PAY_TOOL, PAY_KEY);

  private Stories() {}

  static ObjectNode evidence() {
    return JsonNodeFactory.instance.objectNode();
  }

  static AgentCommand start() {
    return new AgentCommand.StartTurn(INPUT, "note", NOW, NOW);
  }

  static AgentEvent.TurnStarted started() {
    return new AgentEvent.TurnStarted(Seq.of(1), TURN, INPUT, "note", NOW, NOW);
  }

  static AgentCommand heard(AgentCommand.InferenceOutcome outcome) {
    return new AgentCommand.CompleteInference(TURN, outcome);
  }

  static AgentCommand askingForCalls() {
    return heard(
        new AgentCommand.InferenceOutcome.RequestedActions(
            PayloadRef.of("request"), ACTIONS, USAGE, Optional.empty()));
  }

  static AgentEvent.ActionsRequested requested() {
    return new AgentEvent.ActionsRequested(
        REQUEST, TURN, PayloadRef.of("request"), ACTIONS, USAGE, Optional.empty());
  }

  static AgentCommand answering() {
    return heard(
        new AgentCommand.InferenceOutcome.Answered(ANSWER, false, USAGE, Optional.empty()));
  }

  static AgentCommand approve(CallId call) {
    return new AgentCommand.CompleteApproval(
        TURN,
        REQUEST,
        call,
        new AgentCommand.ApprovalOutcome.Approved(Optional.of("dana"), evidence()));
  }

  static AgentCommand deny(CallId call) {
    return new AgentCommand.CompleteApproval(
        TURN,
        REQUEST,
        call,
        new AgentCommand.ApprovalOutcome.Denied("too much", Optional.of("dana"), evidence()));
  }

  static AgentCommand succeed(CallId call) {
    return new AgentCommand.CompleteToolCall(
        TURN,
        REQUEST,
        call,
        new AgentCommand.ToolOutcome.Succeeded(PayloadRef.of("result"), "read it"));
  }
}
