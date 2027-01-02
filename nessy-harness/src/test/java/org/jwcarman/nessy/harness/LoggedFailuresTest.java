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
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.call;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.BoundCodecFactory;
import org.jwcarman.codec.Codec;
import org.jwcarman.codec.crypto.KeyAccessException;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest.ShownTurns;
import org.jwcarman.nessy.backend.event.InferenceRequestManifest.TurnRange;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class LoggedFailuresTest {

  private final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
  private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
  private final HarnessFactory factory = Harnesses.factory();
  private final Turns turns = new Turns();
  private final AgentType type = Harnesses.freshType();

  @BeforeEach
  void listen() {
    logged.start();
    root.addAppender(logged);
  }

  @AfterEach
  void close() {
    root.detachAppender(logged);
    factory.close();
  }

  private String log() {
    return String.join(
        "\n",
        List.copyOf(logged.list).stream()
            .map(line ->
                line.getLevel()
                    + " "
                    + line.getFormattedMessage()
                    + " "
                    + ThrowableProxyUtil.asString(line.getThrowableProxy()))
            .toList());
  }

  private static void pass(CountDownLatch gate) {
    try {
      gate.await(LIMIT.toSeconds(), TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Test
  void a_stored_turn_that_cannot_be_read_is_reported_without_its_content() {
    var agent = AgentId.random();
    var contents =
        new Contents(
            new JdbcTemplate(Harnesses.dataSource()),
            Codecs.plain(Harnesses.freshType()),
            Harnesses.transactions());
    var records = new CallRecords(contents, new Transcript(contents), Harnesses.transactions());
    var whole =
        StoredJson.MAPPER
            .valueToTree(
                Turn.of("hello")
                    .with(
                        new Exchange(
                            List.of(call("a", "pay")),
                            List.of(ToolResult.of(call("a", "pay"), "paid")),
                            List.of(new Section("weather", "SECRET"))))
                    .ended(new Turn.Result.Answered(List.of(new Block.Text("done")))))
            .toString();
    // As an older version might have written it: a section was its text alone.
    var older = whole.replaceAll("\\{[^{}]*SECRET[^{}]*}", "\"SECRET\"");
    assertThat(older).isNotEqualTo(whole);
    var unreadable = contents.putDocument(agent, StoredJson.MAPPER.readTree(older));
    var manifest =
        new InferenceRequestManifest(
            "test",
            unreadable,
            unreadable,
            Optional.empty(),
            unreadable,
            Optional.empty(),
            Optional.empty(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new ShownTurns(
                    new TurnRange(new TurnId(1), new TurnId(1)), Optional.of(unreadable))));

    var thrown = catchThrowable(() -> records.past(agent, manifest, List.of()));

    // What Pawl logs of it: everything, as no codec's exception is among the causes.
    assertThat(thrown).isNotNull();
    assertThat(thrown).hasStackTraceContaining("CallRecords");
    assertThat(thrown.toString()).doesNotContain("SECRET");
    assertThat(thrown).hasNoCause();
  }

  /** The application's own key service, which is down when a waiting input is to be read. */
  @Test
  void what_the_applications_key_service_says_is_in_the_log() {
    var go = new CountDownLatch(1);
    var down = new CountDownLatch(1);
    BoundCodecFactory<Saved, byte[]> keys =
        saved ->
            new Codec<>() {
              @Override
              public byte[] encode(byte[] value) {
                return value;
              }

              @Override
              public byte[] decode(byte[] bytes) {
                if (saved instanceof Saved.Input && down.getCount() == 0) {
                  throw new KeyAccessException("the key service at kms-7 is down");
                }
                return bytes;
              }
            };
    var model =
        new ScriptedModel((InferenceContext context) -> {
          pass(go);
          return Samples.answer("done");
        });
    var agent = AgentId.random();
    var harness =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You answer.")
            .inference(model, OPTIONS)
            .encryption(keys)
            .listener(turns.of(factory, type))
            .build();

    harness.tell(agent, "one");
    await().atMost(LIMIT).until(() -> model.shown.size() == 1);
    harness.tell(agent, "two");
    down.countDown();
    go.countDown();
    turns.atLeast(2);

    await()
        .atMost(LIMIT)
        .untilAsserted(() -> assertThat(log()).contains("an input cannot be read"));
    assertThat(log()).contains("the key service at kms-7 is down");
  }

  /** A source such as an application makes several of, one for each address it reads. */
  private static BiFunction<AgentId, Turn, String> reading(boolean up) {
    return (agentId, turn) -> {
      if (!up) {
        throw new IllegalStateException("connection refused");
      }
      return "fine";
    };
  }

  @Test
  void the_log_names_the_source_that_threw() {
    var model = new ScriptedModel(context -> Samples.answer("done"));
    var harness =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You answer.")
            .inference(model, OPTIONS)
            .state("weather", reading(true))
            .state("account", reading(false))
            .listener(turns.of(factory, type))
            .build();

    harness.tell(AgentId.random(), "one");
    turns.atLeast(1);

    assertThat(log()).contains("connection refused");
    assertThat(log()).contains("account");
  }

  @Test
  void the_line_of_a_source_that_threw_says_which_stratum_of_which_agent_and_quotes_nothing() {
    var model = new ScriptedModel(context -> Samples.answer("done"));
    var agent = AgentId.random();
    var harness =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You answer.")
            .inference(model, OPTIONS)
            .memory("account", reading(false))
            .listener(turns.of(factory, type))
            .build();

    harness.tell(agent, "one");
    turns.atLeast(1);

    var lines =
        List.copyOf(logged.list).stream()
            .filter(line -> line.getLoggerName().equals(Strata.class.getName()))
            .toList();
    assertThat(lines).isNotEmpty();
    assertThat(lines)
        .allSatisfy(line -> {
          assertThat(line.getFormattedMessage())
              .contains(type.value(), agent.value().toString(), "memory", "account")
              .doesNotContain("connection refused");
          assertThat(line.getThrowableProxy()).isNull();
        });
  }
}
