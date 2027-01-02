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
import java.util.List;
import java.util.Map;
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
import org.jwcarman.nessy.harness.HarnessFactory;
import org.jwcarman.nessy.harness.PastTurn;
import org.jwcarman.nessy.harness.Saved;
import org.jwcarman.nessy.harness.TellHarness;
import org.jwcarman.nessy.harness.TurnListener;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.Section;
import org.springframework.jdbc.core.simple.JdbcClient;

/** One summarized history, put on several agents as a feature. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class SummarizedHistoryFeatureTest {

  private static final Duration LIMIT = Duration.ofSeconds(60);

  private final HarnessFactory factory =
      HarnessFactory.of(Database.dataSource(), Database.transactions().getTransactionManager());

  /** The same id for both agents, so that only their types keep them apart. */
  private final AgentId agent = AgentId.random();

  @AfterEach
  void close() {
    factory.close();
  }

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

  /** Writes the first word of the first turn it is given, which says whose turns they are. */
  private static final class Naming implements Summarizer {

    @Override
    public String summarize(List<PastTurn> turns) {
      var input = (Block.Text) turns.getFirst().turn().input().getFirst();
      return "summary of " + input.text().split(" ")[0];
    }

    @Override
    public String fold(List<String> older) {
      return older.getFirst();
    }
  }

  /** One of the agents, and what there is to see of it. */
  private final class Clerk {

    final AgentType type = new AgentType("agent-" + UUID.randomUUID());
    final String marker = "mark" + UUID.randomUUID().toString().replace("-", "");
    final SizedModel model = new SizedModel();
    final List<Integer> heard = new CopyOnWriteArrayList<>();
    TellHarness<String> harness;

    void build(BoundCodecFactory<Saved, byte[]> encryption) {
      var settings =
          factory
              .harness(type.value())
              .input(String.class)
              .instructions("You take notes.")
              .inference(model, InferenceOptions.of("script"))
              .listener(TurnListener.of(l -> l.onTurnEnded((_, _) -> heard.add(heard.size()))));
      if (encryption != null) {
        settings.encryption(encryption);
      }
      harness = settings.build();
    }

    /** Tells a turn of about 100 tokens, and waits until nothing is left to do. */
    void say() {
      int before = heard.size();
      harness.tell(agent, (marker + " turn " + before + " " + "y".repeat(400)).substring(0, 400));
      await().atMost(LIMIT).pollInterval(Duration.ofMillis(5)).until(() -> heard.size() > before);
      await().atMost(LIMIT).pollInterval(Duration.ofMillis(5)).until(() -> openTasks() == 0);
    }

    void sayUntilSummarized() {
      while (bodies().isEmpty()) {
        say();
        assertThat(heard).hasSizeLessThan(60);
      }
      // One more, which is shown the summary.
      say();
    }

    List<String> bodies() {
      return JdbcClient.create(Database.dataSource())
          .sql("SELECT body FROM nessy_summary WHERE agent_type = ? AND agent_id = ?")
          .param(type.value())
          .param(agent.value())
          .query((row, _) -> new String(row.getBytes("body"), UTF_8))
          .list();
    }

    List<String> shownSummaries() {
      return model.shown.getLast().summaries().stream()
          .filter(section -> section.kind().equals("summary"))
          .map(Section::text)
          .toList();
    }
  }

  private int openTasks() {
    return JdbcClient.create(Database.dataSource())
        .sql("SELECT count(*) FROM pawl_task WHERE instance_id = ?")
        .param(agent.value().toString())
        .query(Integer.class)
        .single();
  }

  @Test
  void summaries_are_one_feature_for_several_agents() {
    var history =
        SummarizedHistory.with(
                Database.dataSource(),
                Database.transactions().getTransactionManager(),
                new SizedModel(),
                InferenceOptions.of("script"))
            .summarizer(new Naming())
            .limit(1000);
    factory.feature(history.feature());
    factory.start();
    var secretive = new Clerk();
    var open = new Clerk();
    secretive.build(envelope());
    open.build(null);

    secretive.sayUntilSummarized();
    open.sayUntilSummarized();

    assertThat(secretive.shownSummaries())
        .isNotEmpty()
        .containsOnly("summary of " + secretive.marker);
    assertThat(open.shownSummaries()).isNotEmpty().containsOnly("summary of " + open.marker);
    assertThat(secretive.bodies()).isNotEmpty().noneMatch(body -> body.contains(secretive.marker));
    assertThat(open.bodies()).isNotEmpty().containsOnly("\"summary of " + open.marker + "\"");
  }
}
