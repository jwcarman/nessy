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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.Schema;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.ToolChoice;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class CallRecordsTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final Section SUMMARY = new Section("summary", "They talked about the weather.");

  private final AgentId agent = AgentId.random();
  private final AgentType type = Harnesses.freshType();
  private final Contents contents =
      new Contents(
          new JdbcTemplate(Harnesses.dataSource()), Codecs.plain(type), Harnesses.transactions());
  private final Transcript transcript = new Transcript(contents);
  private final CallRecords records =
      new CallRecords(contents, transcript, Harnesses.transactions());

  private PayloadRef stored(String text) {
    return contents.put(agent, List.of(new Block.Text(text)));
  }

  private static Turn answeredTurn(long turn) {
    return Turn.of("said " + turn)
        .ended(new Turn.Result.Answered(List.of(new Block.Text("done " + turn))));
  }

  /** Turns 1 to {@code count}, each over; those named were refused. */
  private List<TurnEvents> turns(int count, Set<Integer> refused) {
    List<AgentEvent> events = new ArrayList<>();
    for (int turn = 1; turn <= count; turn++) {
      events.add(
          new AgentEvent.TurnStarted(
              Seq.of(2L * turn - 1),
              TurnId.of(turn),
              stored("said " + turn),
              "String",
              Instant.EPOCH,
              Instant.EPOCH));
      events.add(
          refused.contains(turn)
              ? new AgentEvent.InferenceRefused(
                  Seq.of(2L * turn),
                  TurnId.of(turn),
                  "unsafe",
                  Usage.unreported(),
                  Optional.empty())
              : new AgentEvent.InferenceAnswered(
                  Seq.of(2L * turn),
                  TurnId.of(turn),
                  stored("done " + turn),
                  false,
                  Usage.unreported(),
                  Optional.empty()));
    }
    return TurnEvents.split(events);
  }

  private static ShownPast.Shown whole(long turn) {
    return new ShownPast.Shown(TurnId.of(turn), answeredTurn(turn), false);
  }

  private static ShownPast.Shown differently(long turn, String said) {
    return new ShownPast.Shown(
        TurnId.of(turn),
        Turn.of(said)
            .with(
                new Exchange(
                    List.of(new Block.ToolCall("1", "read", "{}")),
                    List.of(
                        ToolResult.of(new Block.ToolCall("1", "read", "{}"), "left out for size")),
                    List.of(new Section("weather", "Sun."))))
            .ended(new Turn.Result.Answered(List.of(new Block.Text("briefly")))),
        true);
  }

  private static ShownPast pastOf(long... turns) {
    List<ShownPast.Shown> shown = new ArrayList<>();
    for (long turn : turns) {
      shown.add(whole(turn));
    }
    return new ShownPast(List.of(), shown);
  }

  private static InferenceContext context(Turn active) {
    return new InferenceContext(
        "Be kind.",
        List.of(
            new ToolDescriptor(
                "pay",
                "Pays a bill",
                new Schema("{\"type\":\"object\"}"),
                Optional.of(new Schema("{\"type\":\"string\"}"))),
            new ToolDescriptor("read", "Reads", new Schema("{\"type\":\"object\"}"))),
        List.of(),
        List.of(),
        List.of(new Section("clock", "It is noon.")),
        List.of(new Section("facts", "Ann likes tea.")),
        active);
  }

  private static InferenceContext context() {
    return context(Turn.of("now"));
  }

  private static InferenceOptions options() {
    return InferenceOptions.of("script");
  }

  private InferenceRequestManifest write(ShownPast past, List<TurnEvents> turns) {
    return records.write(agent, context(), options(), past, turns);
  }

  private InferenceRequestManifest write(InferenceContext shown, InferenceOptions options) {
    return records.write(agent, shown, options, pastOf(), List.of());
  }

  private String text(PayloadRef ref) {
    var blocks = contents.get(agent, List.of(ref)).get(ref);
    return ((Block.Text) blocks.getFirst()).text();
  }

  private JsonNode document(PayloadRef ref) {
    return contents.getDocuments(agent, List.of(ref)).get(ref);
  }

  private int rows() {
    return JdbcClient.create(Harnesses.dataSource())
        .sql("SELECT count(*) FROM nessy_content WHERE agent_id = ?")
        .param(agent.value())
        .query(Integer.class)
        .single();
  }

  private static List<Long> starts(InferenceRequestManifest manifest) {
    return manifest.history().stream().map(run -> run.turns().from().value()).toList();
  }

  private static List<Long> ends(InferenceRequestManifest manifest) {
    return manifest.history().stream().map(run -> run.turns().through().value()).toList();
  }

  @Nested
  class The_past_shown {

    @Test
    void is_read_with_one_query_for_the_turns_shown_differently() {
      var turns = turns(3, Set.of());
      var past =
          new ShownPast(
              List.of(),
              List.of(differently(1, "one"), differently(2, "two"), differently(3, "three")));
      var manifest = write(past, turns);
      var jdbc = new Harnesses.CountingJdbcTemplate();
      var counted = new Contents(jdbc, Codecs.plain(type), Harnesses.transactions());
      var reader = new CallRecords(counted, new Transcript(counted), Harnesses.transactions());

      assertThat(reader.past(agent, manifest, turns)).isEqualTo(past);
      assertThat(jdbc.statements).hasValue(1);
    }

    @Test
    void reads_back_as_it_was_shown() {
      var turns = turns(6, Set.of(4));
      var shownPast =
          new ShownPast(
              List.of(ShownPast.NOTE, SUMMARY),
              List.of(whole(2), whole(3), differently(5, "in short"), whole(6)));

      var manifest = write(shownPast, turns);

      assertThat(records.past(agent, manifest, turns)).isEqualTo(shownPast);
      assertThat(starts(manifest)).containsExactly(2L, 5L, 6L);
      assertThat(ends(manifest)).containsExactly(3L, 5L, 6L);
      assertThat(manifest.history())
          .extracting(run -> run.instead().isPresent())
          .containsExactly(false, true, false);
      assertThat(manifest.summaries())
          .extracting(InferenceRequestManifest.Section::kind)
          .containsExactly("earlier-turns", "summary");
    }

    @Test
    void has_a_run_end_where_a_turn_was_left_out() {
      var turns = turns(6, Set.of(4));

      var manifest = write(pastOf(1, 2, 5, 6), turns);

      assertThat(starts(manifest)).containsExactly(1L, 5L);
      assertThat(ends(manifest)).containsExactly(2L, 6L);
      assertThat(records.past(agent, manifest, turns)).isEqualTo(pastOf(1, 2, 5, 6));
    }

    @Test
    void has_a_run_go_on_over_a_refused_turn() {
      var turns = turns(5, Set.of(4));

      var manifest = write(pastOf(1, 2, 3, 5), turns);

      assertThat(starts(manifest)).containsExactly(1L);
      assertThat(ends(manifest)).containsExactly(5L);
      assertThat(records.past(agent, manifest, turns)).isEqualTo(pastOf(1, 2, 3, 5));
    }

    @Test
    void is_empty_when_none_was_shown() {
      var manifest = write(pastOf(), List.of());

      assertThat(manifest.history()).isEmpty();
      assertThat(records.past(agent, manifest, List.of())).isEqualTo(pastOf());
    }

    @Test
    void is_read_without_the_content_of_the_turns_left_out() {
      var events = new ArrayList<AgentEvent>();
      events.add(
          new AgentEvent.TurnStarted(
              Seq.of(1),
              TurnId.of(1),
              PayloadRef.of("00"),
              "String",
              Instant.EPOCH,
              Instant.EPOCH));
      events.add(
          new AgentEvent.InferenceAnswered(
              Seq.of(2),
              TurnId.of(1),
              PayloadRef.of("00"),
              false,
              Usage.unreported(),
              Optional.empty()));
      var turns = new ArrayList<>(TurnEvents.split(events));
      turns.addAll(turns(3, Set.of()).subList(1, 3));
      var manifest = write(pastOf(2, 3), turns);

      assertThat(records.past(agent, manifest, turns)).isEqualTo(pastOf(2, 3));
    }
  }

  @Nested
  class Each_part {

    @Test
    void names_the_version_of_the_harness_and_leaves_the_tail_empty() {
      var manifest = write(context(), options());

      assertThat(manifest.engineVersion()).matches("\\d+\\.\\d+\\.\\d+(-SNAPSHOT)?");
      assertThat(manifest.summarizedThrough()).isEmpty();
      assertThat(manifest.tail()).isEmpty();
    }

    @Test
    void holds_the_instructions() {
      assertThat(text(write(context(), options()).instructions())).isEqualTo("Be kind.");
    }

    @Test
    void holds_the_tools_in_the_order_offered_and_the_choice() {
      var manifest = write(context(), options().withToolChoice(ToolChoice.REQUIRED));

      assertThat(document(manifest.tools()))
          .isEqualTo(
              JSON.readTree(
                  """
                  {"offers":[
                    {"name":"pay","description":"Pays a bill",
                     "arguments":{"type":"object"},"output":{"type":"string"}},
                    {"name":"read","description":"Reads","arguments":{"type":"object"}}],
                   "choice":"REQUIRED"}
                  """));
    }

    @Test
    void holds_the_options_with_the_properties_sorted_by_name() {
      var manifest =
          write(
              context(),
              options()
                  .withMaxOutputTokens(100)
                  .withProperty("openai.b", "2")
                  .withProperty("openai.a", "1"));

      assertThat(document(manifest.options()).toString())
          .isEqualTo(
              "{\"model\":\"script\",\"maxOutputTokens\":100,"
                  + "\"properties\":{\"openai.a\":\"1\",\"openai.b\":\"2\"}}");
    }

    @Test
    void leaves_out_a_limit_that_was_not_set() {
      var manifest = write(context(), options());

      assertThat(document(manifest.options()).has("maxOutputTokens")).isFalse();
    }

    @Test
    void holds_the_answer_shape_when_one_was_asked_for() {
      var manifest =
          write(context(), options().withAnswerSchema(new Schema("{\"type\":\"number\"}")));

      assertThat(manifest.answerShape()).isPresent();
      assertThat(document(manifest.answerShape().orElseThrow()))
          .isEqualTo(JSON.readTree("{\"type\":\"number\"}"));
      assertThat(write(context(), options()).answerShape()).isEmpty();
    }

    @Test
    void holds_the_memory_and_the_state() {
      var manifest = write(context(), options());

      assertThat(said(manifest.state())).containsExactly(Map.entry("clock", "It is noon."));
      assertThat(said(manifest.memory())).containsExactly(Map.entry("facts", "Ann likes tea."));
    }

    @Test
    void holds_what_the_turn_carries_as_ambient_before_any_round() {
      var active = Turn.of("now").withAmbient(List.of(new Section("weather", "Rain.")));

      var manifest = write(context(active), options());

      assertThat(said(manifest.ambient())).containsExactly(Map.entry("weather", "Rain."));
    }

    @Test
    void holds_what_was_said_with_the_newest_round_as_ambient() {
      var call = new Block.ToolCall("1", "read", "{}");
      var result = ToolResult.of(call, "done");
      var active =
          Turn.of("now")
              .withAmbient(List.of(new Section("weather", "Rain.")))
              .with(
                  new Exchange(
                      List.of(call), List.of(result), List.of(new Section("weather", "Sun."))))
              .with(
                  new Exchange(
                      List.of(call), List.of(result), List.of(new Section("weather", "Snow."))));

      var manifest = write(context(active), options());

      assertThat(said(manifest.ambient())).containsExactly(Map.entry("weather", "Snow."));
    }

    private Map<String, String> said(List<InferenceRequestManifest.Section> sections) {
      var said = new LinkedHashMap<String, String>();
      sections.forEach(section -> said.put(section.kind(), text(section.content())));
      return said;
    }
  }

  @Nested
  class Writing {

    @Test
    void the_same_call_twice_adds_no_content() {
      var turns = turns(3, Set.of());
      var past = new ShownPast(List.of(SUMMARY), List.of(whole(1), differently(2, "in short")));
      var first = write(past, turns);
      int rows = rows();

      var second = write(past, turns);

      assertThat(second).isEqualTo(first);
      assertThat(rows()).isEqualTo(rows);
    }

    @Test
    void options_whose_properties_were_put_in_another_order_give_the_same_reference() {
      var one =
          write(context(), options().withProperty("openai.a", "1").withProperty("openai.b", "2"));

      var other =
          write(context(), options().withProperty("openai.b", "2").withProperty("openai.a", "1"));

      assertThat(other.options()).isEqualTo(one.options());
    }

    @Test
    void a_record_that_cannot_be_finished_leaves_nothing_behind() {
      var shown = context();
      var options = options().withAnswerSchema(new Schema("not a schema"));
      var past = pastOf();
      List<TurnEvents> turns = List.of();

      assertThatThrownBy(() -> records.write(agent, shown, options, past, turns))
          .isInstanceOf(RuntimeException.class);
      assertThat(rows()).isZero();
    }
  }

  @Nested
  class Stored_content {

    @Test
    void that_is_a_document_cannot_be_read_as_blocks() {
      var ref = contents.putDocument(agent, JSON.readTree("{\"a\":1}"));
      var refs = List.of(ref);

      assertThatThrownBy(() -> contents.get(agent, refs)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void that_is_blocks_cannot_be_read_as_a_document() {
      var refs = List.of(stored("words"));

      assertThatThrownBy(() -> contents.getDocuments(agent, refs))
          .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void that_is_not_there_cannot_be_read_as_a_document() {
      var refs = List.of(PayloadRef.of("00"));

      assertThatThrownBy(() -> contents.getDocuments(agent, refs))
          .isInstanceOf(IllegalStateException.class);
    }
  }

  @Nested
  class Reading_nothing {

    @Test
    void takes_no_query() {
      var jdbc = new Harnesses.CountingJdbcTemplate();
      var counted = new Contents(jdbc, Codecs.plain(type), Harnesses.transactions());

      assertThat(counted.getDocuments(agent, List.of())).isEmpty();
      assertThat(jdbc.statements).hasValue(0);
    }
  }

  @Nested
  class A_past {

    @Test
    void gives_its_turns_as_the_history() {
      var past = pastOf(1, 2);

      assertThat(past.history()).containsExactly(answeredTurn(1), answeredTurn(2));
    }

    @Test
    void is_summarized_only_by_more_than_the_note() {
      assertThat(pastOf(1).summarized()).isFalse();
      assertThat(new ShownPast(List.of(ShownPast.NOTE), List.of()).summarized()).isFalse();
      assertThat(new ShownPast(List.of(ShownPast.NOTE, SUMMARY), List.of()).summarized()).isTrue();
    }
  }
}
