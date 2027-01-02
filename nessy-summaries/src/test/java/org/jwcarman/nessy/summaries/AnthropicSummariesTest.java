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

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.harness.HarnessFactory;
import org.jwcarman.nessy.harness.TellHarness;
import org.jwcarman.nessy.harness.TurnListener;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceNarrator;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.Usage;
import org.jwcarman.varve.anthropic.AnthropicProvider;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * A conversation on Anthropic that is long enough to be summarized. <b>It costs money.</b> It is
 * run by hand, from the root of a checkout, with the key in {@code ANTHROPIC_API_KEY}, where
 * Anthropic's SDK looks for it, and Docker running for the database:
 *
 * <pre>{@code
 * ./mvnw -q clean test -pl :nessy-summaries -am -Dtest=AnthropicSummariesTest \
 *     -Dsurefire.failIfNoSpecifiedTests=false -Dnessy.excludedGroups= \
 *     -Dnessy.live.anthropic.model=<model id>
 * }</pre>
 *
 * <p>The model named both answers the agent and writes the summaries. The limit is 4,000 tokens,
 * far under the usual, so that a handful of turns passes it. The usage of every call is printed as
 * it happens, on lines that start with {@code LIVE}, and the rows of the summaries table at the
 * end, also when the test fails.
 */
@Tag("live")
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AnthropicSummariesTest {

  private static final String MODEL = System.getProperty("nessy.live.anthropic.model", "");

  private static final int LIMIT = 4000;

  /** The first summaries are expected after about six turns of some 700 tokens each. */
  private static final int MOST_TURNS = 16;

  private static final int MOST_FAILED_SUMMARIES = 3;

  /** The time of one attempt at a model call, and some. */
  private static final Duration A_STEP = Duration.ofMinutes(11);

  private static final String NAME = "Wilhelmina Okonkwo-Price";
  private static final String ACCOUNT = "88-4471";

  private static final List<String> TOPICS =
      List.of(
          "the roof garden",
          "the loading dock",
          "the break room",
          "the bicycle shed",
          "the stationery cupboard",
          "the front lobby",
          "the server room fans",
          "the parking lot lights");

  private final AgentType type = new AgentType("live-" + UUID.randomUUID());
  private final AgentId agent = AgentId.random();
  private final List<Turn> heard = new CopyOnWriteArrayList<>();

  /** What the model was shown when it was called for the agent, not for a summary. */
  private final List<InferenceContext> shown = new CopyOnWriteArrayList<>();

  private final AtomicInteger calls = new AtomicInteger();
  private final AtomicInteger failedSummaries = new AtomicInteger();

  private AnthropicProvider provider;
  private HarnessFactory factory;
  private TellHarness<String> clerk;

  @BeforeEach
  void connect() {
    assumeTrue(!MODEL.isBlank(), "no -Dnessy.live.anthropic.model");
    provider = AnthropicProvider.of(config -> config.fromEnv());
    var transactions = Database.transactions().getTransactionManager();
    var summaries =
        SummarizedHistory.with(
                Database.dataSource(),
                transactions,
                printing("summary", provider),
                InferenceOptions.of(MODEL).withMaxOutputTokens(8000))
            .limit(LIMIT);
    factory = HarnessFactory.of(Database.dataSource(), transactions);
    factory.start();
    clerk =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions(
                "You keep notes for an office. Reply in one short sentence. When you are"
                    + " asked about something you were told earlier, give names and numbers"
                    + " exactly as they were given.")
            .inference(
                printing("agent", provider), InferenceOptions.of(MODEL).withMaxOutputTokens(4000))
            .history(summaries.history(), summaries.summaries())
            .listener(heardAtItsEnd())
            .build();
  }

  /** Keeps each turn whose end is heard, read from what is saved. */
  private TurnListener heardAtItsEnd() {
    return TurnListener.of(
        l -> l.onTurnEnded((id, event) -> heard.add(factory.turns(type, id).get(event.turnId()))));
  }

  @AfterEach
  void close() {
    if (factory != null) {
      factory.close();
      printSummaryRows();
    }
    if (provider != null) {
      provider.close();
    }
  }

  @Test
  void a_name_from_the_first_turn_is_still_known_after_it_has_been_summarized() {
    told(
        "Remember this for later: the customer is "
            + NAME
            + ", account "
            + ACCOUNT
            + ".\n"
            + notes(0));

    for (int turn = 1; !summarized(); turn++) {
      assertThat(failedSummaries)
          .as("calls for a summary that failed; see the LIVE and WARN lines")
          .hasValueLessThan(MOST_FAILED_SUMMARIES);
      assertThat(turn)
          .as(
              "no summary was saved after %d turns, with a limit of %d tokens; see the LIVE and WARN"
                  + " lines",
              turn, LIMIT)
          .isLessThan(MOST_TURNS);
      told(notes(turn));
    }

    var last =
        told("What are the name and the account number of the customer I told you about at first?");

    var call = shown.getLast();
    call.summaries()
        .forEach(
            section -> System.out.println("LIVE shown " + section.kind() + ": " + section.text()));
    assertThat(call.summaries()).extracting(Section::kind).contains("summary");
    // Later turns' replies are still shown, so the summaries must be seen to hold it themselves.
    assertThat(call.summaries())
        .extracting(section -> plain(section.text()))
        .anySatisfy(text -> assertThat(text).contains(ACCOUNT));
    assertThat(call.history()).isNotEmpty().noneMatch(turn -> input(turn).contains(ACCOUNT));
    assertThat(plain(said(last))).contains(plain(NAME), plain(ACCOUNT));
  }

  /** Some 3,000 characters about nothing that matters, different for each turn. */
  private static String notes(int turn) {
    var topic = TOPICS.get(turn % TOPICS.size());
    var lines =
        IntStream.rangeClosed(1, 30)
            .mapToObj(line ->
                "Note %d.%d on %s: it was looked at on day %d, nothing was out of order, and it"
                        .formatted(turn, line, topic, line)
                    + " will be looked at again.")
            .collect(Collectors.joining("\n"));
    return "Here are some notes about " + topic + ". Just say that you have them.\n" + lines;
  }

  /** Tells the agent, waits for its answer, and then for the work after the turn. */
  private Turn told(String input) {
    int before = heard.size();
    clerk.tell(agent, input);
    await("the end of turn " + (before + 1)).atMost(A_STEP).until(() -> heard.size() > before);
    var turn = heard.get(before);
    assertThat(turn.result())
        .as("turn %d", before + 1)
        .hasValueSatisfying(result -> assertThat(result).isInstanceOf(Turn.Result.Answered.class));
    System.out.println("LIVE turn " + (before + 1) + ": " + said(turn));
    await("the work after turn " + (before + 1) + ", which writes the summaries")
        .atMost(A_STEP)
        .until(() -> openTasks() == 0);
    return turn;
  }

  private int openTasks() {
    return JdbcClient.create(Database.dataSource())
        .sql("SELECT count(*) FROM pawl_task WHERE instance_id = ?")
        .param(agent.value().toString())
        .query(Integer.class)
        .single();
  }

  /** Summaries start at the first turn, so once there is one, the first turn is summarized. */
  private boolean summarized() {
    return !new SummaryStore(Database.jdbc(), Database.transactions())
        .read(type, agent, Pasts.AS_WRITTEN)
        .summaries()
        .isEmpty();
  }

  /** What was said to begin the turn. */
  private static String input(Turn turn) {
    return turn.input().stream()
        .filter(Block.Text.class::isInstance)
        .map(block -> ((Block.Text) block).text())
        .collect(Collectors.joining());
  }

  private static String said(Turn turn) {
    return ((Turn.Result.Answered) turn.result().orElseThrow())
        .content().stream()
            .filter(Block.Text.class::isInstance)
            .map(block -> ((Block.Text) block).text())
            .collect(Collectors.joining());
  }

  /** Without regard to case, to the kind of dash, or to the kind of space. */
  private static String plain(String text) {
    return text.toLowerCase(Locale.ROOT)
        .replaceAll("[\\p{Pd}\\u2212]", "-")
        .replaceAll("[\\s\\p{Z}]+", " ");
  }

  private void printSummaryRows() {
    JdbcClient.create(Database.dataSource())
        .sql(
            """
            SELECT id, from_turn, through_turn, folded_into, model, input_tokens, output_tokens,
                   cache_read_tokens, cache_write_tokens, reasoning_tokens
            FROM nessy_summary WHERE agent_type = ? AND agent_id = ? ORDER BY id
            """)
        .params(type.value(), agent.value())
        .query(row -> {
          System.out.printf(
              "LIVE summary row %s, turn ids %d through %d%s: model %s, input %s, output %s, cache"
                  + " read %s, cache write %s, reasoning %s%n",
              row.getString("id"),
              row.getLong("from_turn"),
              row.getLong("through_turn"),
              row.getObject("folded_into") == null
                  ? ""
                  : " (folded into row " + row.getString("folded_into") + ")",
              column(row.getString("model")),
              column(row.getObject("input_tokens")),
              column(row.getObject("output_tokens")),
              column(row.getObject("cache_read_tokens")),
              column(row.getObject("cache_write_tokens")),
              column(row.getObject("reasoning_tokens")));
        });
  }

  private static String column(Object value) {
    return value == null ? "not reported" : value.toString();
  }

  private static String count(OptionalInt tokens) {
    return tokens.isPresent() ? String.valueOf(tokens.getAsInt()) : "not reported";
  }

  /** The real model, with the usage of each call printed as it comes back. */
  private InferenceProvider printing(String purpose, InferenceProvider model) {
    return new InferenceProvider() {
      @Override
      public String vendor() {
        return model.vendor();
      }

      @Override
      public void validate(InferenceOptions options) {
        model.validate(options);
      }

      @Override
      public InferenceResult infer(InferenceContext context, InferenceOptions options) {
        return printed(context, model.infer(context, options));
      }

      @Override
      public InferenceResult infer(
          InferenceContext context, InferenceOptions options, InferenceNarrator narrator) {
        return printed(context, model.infer(context, options, narrator));
      }

      private InferenceResult printed(InferenceContext context, InferenceResult result) {
        Usage usage = result.usage();
        System.out.printf(
            "LIVE call %d (%s): model %s, input %s, output %s, cache read %s, cache write %s,"
                + " reasoning %s%n",
            calls.incrementAndGet(),
            purpose,
            usage.model(),
            count(usage.input()),
            count(usage.output()),
            count(usage.cacheRead()),
            count(usage.cacheWrite()),
            count(usage.reasoning()));
        if (result instanceof InferenceResult.Failure failure) {
          System.out.println("LIVE failure " + failure);
        }
        if ("agent".equals(purpose)) {
          shown.add(context);
        } else if (!(result instanceof InferenceResult.Answer)) {
          failedSummaries.incrementAndGet();
          System.out.println("LIVE no summary: " + result.getClass().getSimpleName());
        }
        return result;
      }
    };
  }
}
