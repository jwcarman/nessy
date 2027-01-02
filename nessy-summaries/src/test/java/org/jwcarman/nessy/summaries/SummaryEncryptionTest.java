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
package org.jwcarman.nessy.summaries;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.crypto.KeyGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.BoundCodecFactory;
import org.jwcarman.codec.crypto.EnvelopeCodec;
import org.jwcarman.codec.crypto.JceDataKeyProvider;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.Usage;
import org.jwcarman.nessy.harness.HarnessFactory;
import org.jwcarman.nessy.harness.PastTurn;
import org.jwcarman.nessy.harness.Saved;
import org.jwcarman.nessy.harness.TellHarness;
import org.jwcarman.nessy.harness.TurnListener;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.Turn;
import org.springframework.jdbc.core.simple.JdbcClient;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class SummaryEncryptionTest {

  private static final Duration LIMIT = Duration.ofSeconds(60);
  private static final BoundCodecFactory<Saved, byte[]> KEY = envelope();

  private final AgentType type = new AgentType("agent-" + UUID.randomUUID());
  private final AgentId agent = AgentId.random();
  private final String marker = "mark" + UUID.randomUUID().toString().replace("-", "");
  private final SizedModel model = new SizedModel();
  private final List<Turn> heard = new CopyOnWriteArrayList<>();
  private final List<HarnessFactory> started = new ArrayList<>();
  private final List<String> summaries = new CopyOnWriteArrayList<>();

  private static BoundCodecFactory<Saved, byte[]> envelope() {
    try {
      var generator = KeyGenerator.getInstance("AES");
      generator.init(256);
      var keys = new JceDataKeyProvider("test", Map.of("test", generator.generateKey()));
      return EnvelopeCodec.builder(keys).buildBoundFactory(Saved::toBytes);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @AfterEach
  void close() {
    started.forEach(HarnessFactory::close);
  }

  /** A server of its own, with an agent whose older turns are summarized. */
  private TellHarness<String> harness(BoundCodecFactory<Saved, byte[]> encryption) {
    var factory =
        HarnessFactory.of(Database.dataSource(), Database.transactions().getTransactionManager());
    factory.start();
    started.add(factory);
    var history =
        SummarizedHistory.with(
                Database.dataSource(),
                Database.transactions().getTransactionManager(),
                model,
                InferenceOptions.of("script"))
            .summarizer(
                new Summarizer() {
                  @Override
                  public String summarize(List<PastTurn> turns) {
                    var summary = "summary " + summaries.size() + " of " + marker;
                    summaries.add(summary);
                    return summary;
                  }

                  @Override
                  public String fold(List<String> older) {
                    return older.getFirst();
                  }
                })
            .limit(1000);
    var settings =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You take notes.")
            .inference(model, InferenceOptions.of("script"))
            .history(history.history(), history.summaries())
            .listener(heardAtItsEnd(factory));
    if (encryption != null) {
      settings.encryption(encryption);
    }
    return settings.build();
  }

  /** Keeps each turn whose end is heard, read from what is saved. */
  private TurnListener heardAtItsEnd(HarnessFactory factory) {
    return TurnListener.of(
        l -> l.onTurnEnded((id, event) -> heard.add(factory.turns(type, id).get(event.turnId()))));
  }

  /** Tells the agent a turn of about 100 tokens, and waits until nothing is left to do for it. */
  private void say(TellHarness<String> harness) {
    int before = heard.size();
    harness.tell(agent, ("turn " + before + " " + "y".repeat(400)).substring(0, 400));
    await().atMost(LIMIT).pollInterval(Duration.ofMillis(5)).until(() -> heard.size() > before);
    await().atMost(LIMIT).pollInterval(Duration.ofMillis(5)).until(() -> openTasks() == 0);
  }

  private int openTasks() {
    return JdbcClient.create(Database.dataSource())
        .sql("SELECT count(*) FROM pawl_task WHERE instance_id = ?")
        .param(agent.value().toString())
        .query(Integer.class)
        .single();
  }

  private void sayUntilSummarized(TellHarness<String> harness, int times) {
    while (bodies().size() < times) {
      say(harness);
      assertThat(heard).hasSizeLessThan(60);
    }
  }

  /** The saved bytes of each summary of the agent, oldest first. */
  private List<byte[]> bodies() {
    return JdbcClient.create(Database.dataSource())
        .sql("SELECT body FROM nessy_summary WHERE agent_id = ? ORDER BY from_turn")
        .param(agent.value())
        .query((row, n) -> row.getBytes("body"))
        .list();
  }

  private List<String> shownSummaries() {
    return model.shown.getLast().summaries().stream()
        .filter(section -> section.kind().equals("summary"))
        .map(Section::text)
        .toList();
  }

  private static byte[] copy(byte[] bytes) {
    return bytes.clone();
  }

  private void setBody(int row, byte[] body) {
    var jdbc = JdbcClient.create(Database.dataSource());
    var id =
        jdbc.sql("SELECT id FROM nessy_summary WHERE agent_id = ? ORDER BY from_turn OFFSET ?")
            .param(agent.value())
            .param(row)
            .query((found, n) -> found.getObject("id", UUID.class))
            .list()
            .getFirst();
    jdbc.sql("UPDATE nessy_summary SET body = ? WHERE id = ?").param(body).param(id).update();
  }

  @Test
  void a_summary_cannot_be_read_in_the_table_of_an_encrypted_agent() {
    var harness = harness(KEY);

    sayUntilSummarized(harness, 1);

    assertThat(bodies()).isNotEmpty().noneMatch(body -> new String(body, UTF_8).contains(marker));
  }

  @Test
  void a_summary_is_shown_to_the_model_as_it_was_written_when_encrypted() {
    var harness = harness(KEY);
    sayUntilSummarized(harness, 1);
    say(harness);
    assertThat(shownSummaries()).contains(summaries.getFirst());

    // Another server takes over, with nothing but what is saved.
    started.removeLast().close();
    say(harness(KEY));

    assertThat(shownSummaries()).contains(summaries.getFirst());
  }

  @Test
  void a_summary_moved_to_another_row_is_refused() {
    var harness = harness(KEY);
    sayUntilSummarized(harness, 2);
    var first = copy(bodies().get(0));
    var second = copy(bodies().get(1));
    var shown = model.shown.size();

    setBody(0, second);
    say(harness);

    // The turn ends as failed without the model having been asked, and the agent takes the next.
    assertThat(model.shown).hasSize(shown);
    assertThat(heard.getLast().result()).containsInstanceOf(Turn.Result.Failed.class);

    setBody(0, first);
    say(harness);

    assertThat(model.shown).hasSize(shown + 1);
    assertThat(shownSummaries()).contains(summaries.getFirst());
  }

  @Test
  void without_encryption_a_summary_is_saved_through_codec() {
    var harness = harness(null);

    sayUntilSummarized(harness, 1);

    assertThat(new String(bodies().getFirst(), UTF_8))
        .isEqualTo("\"" + summaries.getFirst() + "\"");
  }

  @Test
  void a_fold_of_older_summaries_is_encrypted_for_its_own_row() {
    var store = new SummaryStore(Database.jdbc(), Database.transactions());
    var one = new Written(TurnId.of(1), TurnId.of(2), "one " + marker, Usage.unreported());
    var fold = new Written(TurnId.of(1), TurnId.of(2), "fold " + marker, Usage.unreported());

    store.save(type, agent, KEY, store.read(type, agent, KEY), List.of(one), Optional.of(fold));

    assertThat(store.read(type, agent, KEY).summaries())
        .extracting(Written::text)
        .containsExactly("fold " + marker);
    assertThat(bodies()).hasSize(2).noneMatch(body -> new String(body, UTF_8).contains(marker));
  }
}
