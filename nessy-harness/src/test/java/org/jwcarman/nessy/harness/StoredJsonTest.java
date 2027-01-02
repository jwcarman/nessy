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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.jwcarman.nessy.harness.Stories.ANSWER;
import static org.jwcarman.nessy.harness.Stories.APPROVE_PAY;
import static org.jwcarman.nessy.harness.Stories.NOW;
import static org.jwcarman.nessy.harness.Stories.PAY;
import static org.jwcarman.nessy.harness.Stories.PAY_KEY;
import static org.jwcarman.nessy.harness.Stories.PAY_TOOL;
import static org.jwcarman.nessy.harness.Stories.READ;
import static org.jwcarman.nessy.harness.Stories.READ_KEY;
import static org.jwcarman.nessy.harness.Stories.READ_TOOL;
import static org.jwcarman.nessy.harness.Stories.REQUEST;
import static org.jwcarman.nessy.harness.Stories.TURN;
import static org.jwcarman.nessy.harness.Stories.USAGE;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.Codec;
import org.jwcarman.nessy.api.CallFailure;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.Tokens;
import org.jwcarman.nessy.api.TurnStats;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.backend.effect.AgentEffect;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest;
import org.jwcarman.nessy.engine.agent.OutstandingAction;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.nessy.engine.core.TurnTrajectory;
import org.jwcarman.nessy.inference.Failure;
import org.jwcarman.specular.TypeRef;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolResult;
import tools.jackson.databind.node.ObjectNode;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class StoredJsonTest {

  /** A class of its own that is no record, with a getter that says more than its field. */
  static final class Tag {
    private final String raw;

    Tag(String raw) {
      this.raw = raw;
    }

    public String getTag() {
      return raw.trim();
    }
  }

  private static final InferenceRequestManifest MANIFEST =
      new InferenceRequestManifest(
          "1.0",
          PayloadRef.of("instructions"),
          PayloadRef.of("tools"),
          Optional.of(PayloadRef.of("shape")),
          PayloadRef.of("options"),
          Optional.of(TURN),
          Optional.of(new InferenceRequestManifest.TurnRange(TURN, TURN)),
          List.of(new InferenceRequestManifest.Section("notes", PayloadRef.of("notes"))),
          List.of(),
          List.of());

  private static final InferenceRequestManifest SHOWING_THE_PAST =
      new InferenceRequestManifest(
          "1.0",
          PayloadRef.of("instructions"),
          PayloadRef.of("tools"),
          Optional.empty(),
          PayloadRef.of("options"),
          Optional.empty(),
          Optional.empty(),
          List.of(),
          List.of(),
          List.of(),
          List.of(new InferenceRequestManifest.Section("summary", PayloadRef.of("summary"))),
          List.of(
              new InferenceRequestManifest.ShownTurns(
                  new InferenceRequestManifest.TurnRange(TURN, TURN),
                  Optional.of(PayloadRef.of("instead"))),
              new InferenceRequestManifest.ShownTurns(
                  new InferenceRequestManifest.TurnRange(TURN, TURN), Optional.empty())));

  private static final TurnStats NOTHING_COUNTED = TurnStats.opened(NOW);

  private static final TurnStats COUNTED =
      new TurnStats(NOW, 2, 2, 1, Tokens.of(220), Tokens.of(0));

  private static final TurnTrajectory.State OPENED = TurnTrajectory.State.opened(NOW, "note");

  private static final TurnTrajectory.State ROUNDS =
      new TurnTrajectory.State(
          NOW,
          "note",
          List.of(
              new TurnTrajectory.Round(
                  List.of(
                      new TurnTrajectory.Entry(PAY_TOOL, TurnTrajectory.CallOutcome.DENIED),
                      new TurnTrajectory.Entry(READ_TOOL, TurnTrajectory.CallOutcome.SUCCESS)))),
          List.of(new TurnTrajectory.Entry(READ_TOOL, TurnTrajectory.CallOutcome.FAILED)),
          1);

  private static final List<AgentState> STATES =
      List.of(
          AgentState.idle(Seq.NONE),
          new AgentState.Idle(Seq.of(7), 2),
          new AgentState.Inferring(Seq.of(1), TURN, NOTHING_COUNTED, OPENED),
          new AgentState.Inferring(Seq.of(9), TURN, COUNTED, ROUNDS, 1),
          new AgentState.AwaitingActions(
              Seq.of(3),
              TURN,
              REQUEST,
              Map.of(
                  READ,
                  OutstandingAction.awaitingApproval(READ, READ_TOOL, READ_KEY, REQUEST),
                  PAY,
                  OutstandingAction.awaitingApproval(PAY, PAY_TOOL, PAY_KEY, REQUEST)
                      .running(Seq.of(3))),
              COUNTED,
              ROUNDS,
              1),
          new AgentState.Terminal());

  private static ObjectNode evidence() {
    ObjectNode evidence =
        Stories.evidence().put("limit", 100).put("rate", new BigDecimal("1.50")).put("over", true);
    evidence.putObject("who").put("name", "dana").putNull("deputy");
    evidence.putArray("tags").add("a").add(2);
    return evidence;
  }

  private static List<AgentEvent> events() {
    var seq = Seq.of(4);
    var rejected = new Failure.Rejected("too long");
    return List.of(
        Stories.started(),
        new AgentEvent.InferenceAnswered(seq, TURN, ANSWER, true, USAGE, Optional.of(MANIFEST)),
        new AgentEvent.InferenceRefused(seq, TURN, "unsafe", Usage.unreported(), Optional.empty()),
        new AgentEvent.InferenceFailed(
            seq, TURN, rejected, Usage.unreported("model"), Optional.empty()),
        new AgentEvent.InferenceAttempted(
            seq, TURN, new Failure.Unknown("lost"), USAGE.withReasoning(3), Optional.empty()),
        new AgentEvent.TurnStopped(seq, TURN, "enough"),
        new AgentEvent.InferenceAnswered(
            seq, TURN, ANSWER, false, USAGE, Optional.of(SHOWING_THE_PAST)),
        Stories.requested(),
        new AgentEvent.ToolApproved(seq, TURN, READ, Optional.of("dana"), evidence(), READ_KEY),
        new AgentEvent.ToolDenied(seq, TURN, PAY, "no", Optional.empty(), evidence(), PAY_KEY),
        new AgentEvent.ToolSucceeded(seq, TURN, READ, ANSWER, "read it", READ_KEY),
        new AgentEvent.ToolFailed(
            seq, TURN, READ, CallFailure.PAST_DEADLINE, "gone", evidence(), READ_KEY),
        new AgentEvent.ToolFailed(
            seq,
            TURN,
            READ,
            CallFailure.FAILED,
            "broke",
            Optional.of(ANSWER),
            evidence(),
            READ_KEY),
        new AgentEvent.ApprovalDeferred(seq, TURN, PAY, NOW.plusNanos(1234), evidence(), PAY_KEY),
        new AgentEvent.ToolDeferred(seq, TURN, PAY, NOW, PAY_KEY),
        new AgentEvent.Terminated(seq));
  }

  private static final List<AgentEffect> EFFECTS =
      List.of(
          new AgentEffect.Infer(TURN),
          new AgentEffect.Infer(TURN, true),
          APPROVE_PAY,
          new AgentEffect.CallTool(TURN, REQUEST, PAY, PAY_TOOL, PAY_KEY));

  private static List<AgentTask> tasks() {
    List<AgentTask> tasks = new ArrayList<>();
    EFFECTS.forEach(effect -> tasks.add(new AgentTask.Perform(effect)));
    tasks.add(new AgentTask.TakeNext());
    tasks.add(new AgentTask.DeliverOutcome(TURN));
    tasks.add(new AgentTask.AfterTurn());
    tasks.add(new AgentTask.RecordTurn(TURN));
    return tasks;
  }

  private static <T> void assertReadsBack(Codec<T> codec, List<? extends T> samples) {
    assertThat(samples).isNotEmpty();
    for (T sample : samples) {
      assertThat(codec.decode(codec.encode(sample))).isEqualTo(sample);
    }
  }

  private static <T> void assertReadsBack(Class<T> type, List<? extends T> samples) {
    assertReadsBack(StoredJson.CODECS.create(type), samples);
  }

  /** Every arm of a sealed type has a sample, so that a new arm fails here. */
  private static void assertNoArmLeftOut(Class<?> root, List<?> samples) {
    Set<Class<?>> arms = new HashSet<>();
    arms(root, arms);
    assertThat(arms).isNotEmpty();
    assertThat(samples).<Class<?>>extracting(Object::getClass).containsAll(arms);
  }

  private static void arms(Class<?> type, Set<Class<?>> found) {
    if (!type.isSealed()) {
      found.add(type);
      return;
    }
    for (Class<?> permitted : type.getPermittedSubclasses()) {
      arms(permitted, found);
    }
  }

  @Nested
  class What_Pawl_saves {

    @Test
    void reads_back_every_state_as_it_was() {
      assertNoArmLeftOut(AgentState.class, STATES);
      assertReadsBack(AgentState.class, STATES);
    }

    @Test
    void reads_back_every_event_as_it_was() {
      assertNoArmLeftOut(AgentEvent.class, events());
      assertReadsBack(AgentEvent.class, events());
    }

    @Test
    void reads_back_evidence_that_is_a_very_long_number() {
      var evidence = Stories.evidence().put("limit", BigInteger.TEN.pow(1_000));

      assertReadsBack(
          AgentEvent.class,
          List.of(
              new AgentEvent.ToolApproved(
                  Seq.of(4), TURN, READ, Optional.of("dana"), evidence, READ_KEY)));
    }

    @Test
    void reads_back_every_effect_as_it_was() {
      assertNoArmLeftOut(AgentEffect.class, EFFECTS);
      assertReadsBack(AgentEffect.class, EFFECTS);
    }

    @Test
    void reads_back_every_task_as_it_was() {
      assertNoArmLeftOut(AgentTask.class, tasks());
      assertReadsBack(AgentTask.class, tasks());
    }

    @Test
    void saves_the_work_after_a_turn_under_its_name() {
      var saved = StoredJson.CODECS.create(AgentTask.class).encode(new AgentTask.AfterTurn());

      assertThat(new String(saved, UTF_8)).isEqualTo("{\"type\":\"after-turn\"}");
    }

    @Test
    void saves_the_row_of_a_turn_under_its_name() {
      var codec = StoredJson.CODECS.create(AgentTask.class);
      var task = new AgentTask.RecordTurn(TURN);

      var saved = codec.encode(task);

      assertThat(new String(saved, UTF_8)).startsWith("{\"type\":\"record-turn\"");
      assertThat(codec.decode(saved)).isEqualTo(task);
    }

    @Test
    void reads_back_everything_the_work_after_turns_saves_or_is_told() {
      List<AfterTurns.State> states =
          List.of(
              new AfterTurns.State.Idle(),
              new AfterTurns.State.Working(false),
              new AfterTurns.State.Working(true));
      List<AfterTurns.Command> commands =
          List.of(new AfterTurns.Command.TurnEnded(), new AfterTurns.Command.Finished());
      List<AfterTurns.Event> events =
          List.of(
              new AfterTurns.Event.Began(),
              new AfterTurns.Event.AnotherEnded(),
              new AfterTurns.Event.Stopped());
      List<AfterTurns.Task> tasks = List.of(new AfterTurns.Task.Work());

      assertNoArmLeftOut(AfterTurns.State.class, states);
      assertReadsBack(AfterTurns.State.class, states);
      assertNoArmLeftOut(AfterTurns.Command.class, commands);
      assertReadsBack(AfterTurns.Command.class, commands);
      assertNoArmLeftOut(AfterTurns.Event.class, events);
      assertReadsBack(AfterTurns.Event.class, events);
      assertNoArmLeftOut(AfterTurns.Task.class, tasks);
      assertReadsBack(AfterTurns.Task.class, tasks);
    }

    @Test
    void reads_back_a_tally_with_nothing_counted() {
      var codec = StoredJson.CODECS.create(TurnStats.class);

      TurnStats read = codec.decode(codec.encode(NOTHING_COUNTED));

      assertThat(read.spent()).isEqualTo(Tokens.none());
      assertThat(read.wasted()).isEqualTo(Tokens.none());
    }
  }

  @Nested
  class Content {

    private static final Block.ToolCall CALL = new Block.ToolCall("1", "pay", "{\"amount\":5}");
    private static final Block.Media MEDIA =
        Block.Media.of("image/png", new byte[] {1, 2, 3}).named("receipt.png");
    private static final Block.VendorData VENDOR = new Block.VendorData("vendor", "secret");

    @Test
    void is_saved_in_the_form_that_varve_promises_to_go_on_reading() {
      var codec = StoredJson.CODECS.create(new TypeRef<List<Block.ToolCallContent>>() {});
      List<Block.ToolCallContent> content =
          List.of(new Block.Commentary("one moment"), new Block.ToolCall("a", "pay", "{}"));

      var saved = new String(codec.encode(content), StandardCharsets.UTF_8);

      assertThat(saved)
          .isEqualTo(
              "[{\"type\":\"commentary\",\"text\":\"one moment\"},"
                  + "{\"type\":\"tool_call\",\"id\":\"a\",\"tool\":\"pay\",\"arguments\":\"{}\"}]");
    }

    @Test
    void reads_back_an_input() {
      List<Block.InputContent> input = List.of(new Block.Text("pay this"), MEDIA);

      assertReadsBack(
          StoredJson.CODECS.create(new TypeRef<List<Block.InputContent>>() {}), List.of(input));
    }

    @Test
    void reads_back_an_answer() {
      List<Block.AnswerContent> answer =
          List.of(VENDOR, new Block.Commentary("So."), new Block.Text("done"));

      assertReadsBack(
          StoredJson.CODECS.create(new TypeRef<List<Block.AnswerContent>>() {}), List.of(answer));
    }

    @Test
    void reads_back_a_request_for_calls() {
      List<Block.ToolCallContent> request = List.of(VENDOR, new Block.Commentary("Paying."), CALL);

      assertReadsBack(
          StoredJson.CODECS.create(new TypeRef<List<Block.ToolCallContent>>() {}),
          List.of(request));
    }

    @Test
    void reads_back_a_result() {
      assertReadsBack(
          ToolResult.class,
          List.of(
              ToolResult.of(CALL, List.of(new Block.Text("paid"), MEDIA)),
              ToolResult.failed(CALL, "no funds")));
    }

    @Test
    void reads_back_every_kind_of_block() {
      List<Block> blocks =
          List.of(new Block.Text("a"), new Block.Commentary("b"), CALL, VENDOR, MEDIA);

      assertNoArmLeftOut(Block.class, blocks);
      assertReadsBack(Block.class, blocks);
    }
  }

  @Nested
  class What_a_fact_holds {

    @Test
    void keep_jacksons_defaults_for_a_class_that_is_no_record() {
      byte[] body = StoredJson.FACTS.create(Tag.class).encode(new Tag("  x "));

      assertThat(new String(body, UTF_8)).isEqualTo("{\"tag\":\"x\"}");
    }
  }
}
