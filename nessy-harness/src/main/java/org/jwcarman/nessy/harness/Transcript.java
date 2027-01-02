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

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.function.Function;
import org.jwcarman.codec.BoundCodecFactory;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;

/** An agent's events as the turns a model is shown. */
final class Transcript {

  private static final String STOPPED = "The turn was stopped before this call had a result.";
  private static final String NO_RESULT_YET = "This call has no result yet.";

  private final Contents contents;

  Transcript(Contents contents) {
    this.contents = contents;
  }

  /**
   * These turns, in the order given, out of one query. A turn under way comes back with no result,
   * and a call of it that is not done yet says so, and is not marked as failed.
   */
  SequencedMap<TurnId, Turn> read(AgentId agentId, Collection<TurnEvents> turns) {
    // All of it in one query, however many turns there are.
    var content =
        contents.get(
            agentId, turns.stream().flatMap(turn -> referencedBy(turn.events()).stream()).toList());
    SequencedMap<TurnId, Turn> read = new LinkedHashMap<>();
    turns.forEach(turn -> read.put(turn.id(), replayed(turn, content)));
    return read;
  }

  /** One turn that is over, out of everything that has happened to its agent. */
  Turn turn(AgentId agentId, TurnId turn, List<AgentEvent> events) {
    var its = TurnEvents.split(events).stream().filter(each -> each.id().equals(turn)).toList();
    return Optional.ofNullable(read(agentId, its).get(turn))
        .filter(read -> read.result().isPresent())
        .orElseThrow(() -> new IllegalStateException("turn " + turn + " is not over"));
  }

  private static Turn replayed(TurnEvents turn, Map<PayloadRef, List<Block>> content) {
    Open open = null;
    Turn closed = null;
    for (AgentEvent event : turn.events()) {
      switch (event) {
        case AgentEvent.TurnStarted started ->
            open = new Open(as(content.get(started.input()), Block.InputContent.class));
        case AgentEvent.ActionsRequested requested ->
            require(open, event)
                .asked(as(content.get(requested.request()), Block.ToolCallContent.class));
        case AgentEvent.ToolSucceeded done ->
            require(open, event)
                .result(
                    done.callId(),
                    as(content.get(done.result()), Block.ToolResultContent.class),
                    false);
        case AgentEvent.ToolDenied denied ->
            require(open, event).failed(denied.callId(), "Not done: " + denied.reason());
        case AgentEvent.ToolFailed failed ->
            require(open, event).failed(failed.callId(), failed.message());
        case AgentEvent.InferenceAnswered answered -> {
          closed =
              require(open, event)
                  .closed(
                      new Turn.Result.Answered(
                          as(content.get(answered.answer()), Block.AnswerContent.class)));
          open = null;
        }
        case AgentEvent.InferenceRefused _ -> {
          closed = require(open, event).closed(new Turn.Result.Refused());
          open = null;
        }
        case AgentEvent.InferenceFailed _, AgentEvent.TurnStopped _ -> {
          closed = require(open, event).closed(new Turn.Result.Failed());
          open = null;
        }
        // Nothing a model is shown.
        case AgentEvent.ToolApproved _,
            AgentEvent.ApprovalDeferred _,
            AgentEvent.ToolDeferred _,
            AgentEvent.InferenceAttempted _,
            AgentEvent.Terminated _ -> {}
      }
    }
    return closed != null ? closed : open.underWay();
  }

  private static List<PayloadRef> referencedBy(List<AgentEvent> events) {
    List<PayloadRef> refs = new ArrayList<>();
    for (AgentEvent event : events) {
      switch (event) {
        case AgentEvent.TurnStarted started -> refs.add(started.input());
        case AgentEvent.ActionsRequested requested -> refs.add(requested.request());
        case AgentEvent.ToolSucceeded done -> refs.add(done.result());
        case AgentEvent.InferenceAnswered answered -> refs.add(answered.answer());
        default -> {
          // What these have to say is on the event itself.
        }
      }
    }
    return refs;
  }

  private static <T extends Block> List<T> as(List<Block> blocks, Class<T> kind) {
    return blocks.stream().map(kind::cast).toList();
  }

  private static Open require(Open open, AgentEvent event) {
    if (open == null) {
      throw new IllegalStateException(
          event.getClass().getSimpleName() + " with no turn open at " + event.seq());
    }
    return open;
  }

  /** A turn as far as it has got. */
  private static final class Open {

    private Turn turn;
    private List<Block.ToolCallContent> request;
    private final Map<CallId, ToolResult> results = new HashMap<>();

    Open(List<Block.InputContent> input) {
      this.turn = Turn.of(input);
    }

    void asked(List<Block.ToolCallContent> content) {
      finishRound();
      request = content;
    }

    void result(CallId callId, List<Block.ToolResultContent> content, boolean failed) {
      results.put(callId, new ToolResult(callId.value(), content, failed));
    }

    void failed(CallId callId, String reason) {
      result(callId, List.of(new Block.Text(reason)), true);
    }

    /** As far as it has got, with calls that may still be at work. */
    Turn underWay() {
      flush(call -> ToolResult.of(call, NO_RESULT_YET));
      return turn;
    }

    Turn closed(Turn.Result result) {
      finishRound();
      return turn.ended(result);
    }

    /** Ends a round that no result can be added to any more. */
    private void finishRound() {
      flush(call -> ToolResult.failed(call, STOPPED));
    }

    /** Every call gets a result, in the order the model asked. */
    private void flush(Function<Block.ToolCall, ToolResult> missing) {
      if (request == null) {
        return;
      }
      List<ToolResult> inOrder =
          request.stream()
              .filter(Block.ToolCall.class::isInstance)
              .map(Block.ToolCall.class::cast)
              .map(call -> {
                var result = results.get(CallId.of(call.id()));
                return result == null ? missing.apply(call) : result;
              })
              .toList();
      turn = turn.with(new Exchange(request, inOrder, List.of()));
      request = null;
      results.clear();
    }
  }

  /** The encryption of the agents whose turns these are. */
  BoundCodecFactory<Saved, byte[]> encryption() {
    return contents.encryption();
  }
}
