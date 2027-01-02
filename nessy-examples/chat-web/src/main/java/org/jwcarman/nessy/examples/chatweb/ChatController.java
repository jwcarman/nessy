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

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.UUID;
import java.util.stream.Collectors;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentStatus;
import org.jwcarman.nessy.api.AgentStatus.Activity;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.api.tool.ReplyOutcome;
import org.jwcarman.nessy.harness.HarnessFactory;
import org.jwcarman.nessy.harness.TellHarness;
import org.jwcarman.nessy.narration.odyssey.AgentStreams;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/api/agents")
public class ChatController {

  public record MessageRequest(String text, List<ChatInput.Attachment> attachments) {}

  public record Decision(String decision, String note) {}

  /**
   * One line of the story; {@code turn} says which turn it belongs to. The request and the result
   * of a tool call have the call's id in {@code call}, and no other line has one.
   */
  public record Line(long turn, String role, String text, String call) {

    Line(long turn, String role, String text) {
      this(turn, role, text, null);
    }
  }

  /**
   * An approval request as the page draws it. The id is the call's idempotency key: it addresses
   * the answer, and it is the same after a restart. {@code turn} is the turn the call was asked in,
   * and {@code call} is its id there, so the page can put what it says about a decision with that
   * call's lines.
   */
  public record Card(
      String id,
      long turn,
      String tool,
      String args,
      String what,
      Instant askedAt,
      Instant deadline,
      String call) {}

  private static final JsonMapper EVIDENCE = JsonMapper.builder().build();

  /** How the harness writes the result of a call that has none yet. */
  private static final String NO_RESULT_YET = "This call has no result yet.";

  /** How the harness begins the result of a call that was denied. */
  private static final String DENIED = "Not done: ";

  private final TellHarness<ChatInput> chat;
  private final HarnessFactory factory;
  private final AgentStreams streams;

  ChatController(TellHarness<ChatInput> chat, HarnessFactory factory, AgentStreams streams) {
    this.chat = chat;
    this.factory = factory;
    this.streams = streams;
  }

  /**
   * What has been said, from the turns themselves, and what is waiting for a person. The page
   * rebuilds from this, not from a replay, and nothing here is remembered between requests.
   */
  @GetMapping("/{id}")
  public Map<String, Object> state(@PathVariable("id") String id) {
    AgentId agentId = agent(id);
    AgentStatus status = factory.work().status(ChatConfiguration.TYPE, agentId);
    // Read after the status, so that a turn seen to be over is there with its answer.
    SequencedMap<TurnId, Turn> turns = factory.turns(ChatConfiguration.TYPE, agentId);
    List<Card> cards = status.waitingApprovals().stream().map(ChatController::card).toList();
    return Map.of(
        "transcript", lines(turns), "approvals", cards, "working", working(status, turns));
  }

  /**
   * Working means a turn is under way: moving, or waiting for a person. The turns are read after
   * the status, so the turn the status names may be over by then. With nothing waiting behind it,
   * the agent is then not working: the page has the answer, and no event is left to tell it so.
   */
  static boolean working(AgentStatus status, SequencedMap<TurnId, Turn> turns) {
    boolean underWay =
        status.activity() == Activity.WORKING || status.activity() == Activity.WAITING;
    boolean over =
        status.queued() == 0 && status.turn().map(turns::get).flatMap(Turn::result).isPresent();
    return underWay && !over;
  }

  /**
   * Says something. It is accepted at once. What the agent then does is told on the stream, and the
   * answer is in the transcript. A message with no text, or only blanks, is a {@code 400}, and so
   * is an attachment that cannot be used, answered as {@code {"error": "<why>"}}. A message told
   * while a turn is under way waits and runs after it.
   */
  @PostMapping("/{id}/messages")
  public ResponseEntity<Object> say(
      @PathVariable("id") String id, @RequestBody MessageRequest body) {
    if (body.text() == null || body.text().isBlank()) {
      return ResponseEntity.badRequest().body(Map.of("error", "a message needs some text"));
    }
    ChatInput input;
    try {
      // Building the blocks here, before tell, means that a refused attachment is a 400 and
      // nothing is saved. The harness builds the same blocks again.
      input = new ChatInput(body.text(), body.attachments());
      input.blocks();
    } catch (IllegalArgumentException refused) {
      return ResponseEntity.badRequest().body(Map.of("error", refused.getMessage()));
    }
    chat.tell(agent(id), input);
    return ResponseEntity.accepted().build();
  }

  /**
   * The agent's stream. A connection that drops and reconnects hands back the id of the last event
   * it saw, and gets everything since. A page that is closed and reopened sends no id: it rebuilds
   * from the state, and the stream carries what happens from then on.
   */
  @GetMapping("/{id}/events")
  public SseEmitter events(
      @PathVariable("id") String id,
      @RequestHeader(name = "Last-Event-ID", required = false) String lastEventId) {
    return streams.resume(ChatConfiguration.TYPE, agent(id), lastEventId);
  }

  /**
   * Answers an approval request. An answer that arrives after the request was answered, after its
   * deadline, or for a key that is not waiting is ignored, and that is a {@code 409}. The page
   * redraws from the state and sees what is true.
   */
  @PostMapping("/{id}/approvals/{key}")
  public ResponseEntity<Void> decide(
      @PathVariable("id") String id, @PathVariable("key") String key, @RequestBody Decision body) {
    AgentId agentId = agent(id);
    IdempotencyKey idempotencyKey = IdempotencyKey.of(uuid(key));
    ApprovalResult result =
        "approve".equals(body.decision())
            ? ApprovalResult.approved()
            : ApprovalResult.denied(
                body.note() == null || body.note().isBlank() ? "denied" : body.note());
    return switch (factory
        .replies()
        .approve(ChatConfiguration.TYPE, agentId, idempotencyKey, result)) {
      case ReplyOutcome.Applied _ -> ResponseEntity.accepted().build();
      case ReplyOutcome.Ignored _ -> ResponseEntity.status(HttpStatus.CONFLICT).build();
    };
  }

  private static Card card(ApprovalRequest request) {
    return new Card(
        request.idempotencyKey().toString(),
        request.turn().value(),
        request.toolName().value(),
        evidenceOf(request.arguments()),
        request.action(),
        request.askedAt(),
        request.deadline(),
        request.callId().value());
  }

  /** The arguments, pretty-printed for a person, or as they came if they will not parse. */
  private static String evidenceOf(String arguments) {
    try {
      return EVIDENCE
          .writerWithDefaultPrettyPrinter()
          .writeValueAsString(EVIDENCE.readTree(arguments));
    } catch (JacksonException _) {
      return arguments;
    }
  }

  /** An id from the address bar. */
  private static AgentId agent(String id) {
    return new AgentId(uuid(id));
  }

  /** What is not a UUID is the caller's mistake, and a {@code 400}. */
  private static UUID uuid(String value) {
    try {
      return UUID.fromString(value);
    } catch (IllegalArgumentException refused) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "not a UUID: " + value, refused);
    }
  }

  private static List<Line> lines(SequencedMap<TurnId, Turn> turns) {
    List<Line> lines = new ArrayList<>();
    turns.forEach((id, turn) -> add(lines, id.value(), turn));
    return lines;
  }

  private static void add(List<Line> lines, long t, Turn turn) {
    lines.add(new Line(t, "user", text(turn.input())));
    for (Exchange exchange : turn.exchanges()) {
      String commentary = text(exchange.request());
      if (!commentary.isBlank()) {
        lines.add(new Line(t, "assistant", commentary));
      }
      exchange
          .calls()
          .forEach(call -> lines.add(new Line(t, "tool", "🔧 " + call.tool(), call.id())));
      exchange.results().stream()
          .filter(result -> turn.result().isPresent() || !pending(result))
          .forEach(result -> lines.add(new Line(t, "tool", said(result), result.callId())));
    }
    turn.result()
        .ifPresent(how ->
            lines.add(
                switch (how) {
                  case Turn.Result.Answered answered ->
                      new Line(t, "assistant", text(answered.content()));
                  case Turn.Result.Failed _ -> new Line(t, "system", "the agent could not answer");
                  case Turn.Result.Refused _ ->
                      new Line(t, "system", "the agent declined to answer");
                }));
  }

  private static boolean pending(ToolResult result) {
    return !result.failed() && NO_RESULT_YET.equals(result.text());
  }

  private static String said(ToolResult result) {
    String text = text(result.content());
    if (!result.failed()) {
      return text;
    }
    return text.startsWith(DENIED)
        ? "denied: " + text.substring(DENIED.length())
        : "failed: " + text;
  }

  /**
   * The prose in a list of blocks: text and commentary, joined, with media as its summary; what a
   * vendor adds for itself is not prose.
   */
  private static String text(List<? extends Block> blocks) {
    return blocks.stream()
        .map(block ->
            switch (block) {
              case Block.Text(String text) -> text;
              case Block.Commentary(String text) -> text;
              case Block.Media media -> summary(media);
              case Block.VendorData _, Block.ToolCall _ -> "";
            })
        .collect(Collectors.joining());
  }

  private static String summary(Block.Media media) {
    return media
        .name()
        .map(name -> "[" + media.mediaType() + " \"" + name + "\"]")
        .orElse("[" + media.mediaType() + "]");
  }
}
