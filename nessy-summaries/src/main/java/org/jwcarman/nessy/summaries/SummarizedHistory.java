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

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.jwcarman.codec.CodecException;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.harness.HarnessConfig;
import org.jwcarman.nessy.harness.HistoryContributor;
import org.jwcarman.nessy.harness.PastTurn;
import org.jwcarman.nessy.harness.PastTurns;
import org.jwcarman.nessy.harness.SummariesContributor;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.Section;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Keeps a long conversation in view: older turns are summarized, and the newer ones are shown
 * whole. Give an agent its {@link #feature}, which sets the two contributors:
 *
 * <pre>{@code
 * var summaries = SummarizedHistory.with(dataSource, transactions, provider, options);
 * factory.harness("chat")
 *     ...
 *     .feature(summaries.feature())
 * }</pre>
 *
 * <p>The data source and the transaction manager are the ones given to {@code HarnessFactory}, so
 * that both contributors read what the harness's transaction sees. The summaries are kept in tables
 * of this module's own.
 *
 * <p>The limit is on the input tokens of a whole model call, and is 100,000 unless set. After a
 * turn whose last call was over it, the turns older than the newest quarter of the limit are
 * summarized, in runs of up to a quarter each. A turn that a call left out is summarized too,
 * however small it is. A turn is measured by its text, or by the vendor's counts where they give it
 * more. When the summaries together pass a quarter, the older half of them is folded into one.
 * Where summaries cannot be written, the turns stay whole until twice the limit, and then the
 * oldest are left out and the model is told. <b>The model must be able to read more than twice the
 * limit.</b>
 *
 * <p>The two contributors belong together. With {@link #history} alone, nothing is ever summarized:
 * turns are only left out at twice the limit. With {@link #summaries} beside another history, the
 * model may be shown a turn both whole and summarized, or not at all.
 */
public final class SummarizedHistory {

  /** How far down the causes of a failure are looked at. */
  private static final int CAUSES = 32;

  private static final Logger LOG = LoggerFactory.getLogger(SummarizedHistory.class);

  private static final int USUAL_LIMIT = 100_000;

  /** How long a call after a turn goes on starting to write. */
  private static final Duration USUAL_TIME = Duration.ofMinutes(5);

  private static final int LONGEST_FOLD = 2000;

  private final SummaryStore store;
  private final Timelines rules;
  private final Writing writing;
  private final Duration time;
  private final LongSupplier nanoTime;

  private SummarizedHistory(
      SummaryStore store, Timelines rules, Writing writing, Duration time, LongSupplier nanoTime) {
    this.store = store;
    this.rules = rules;
    this.writing = writing;
    this.time = time;
    this.nanoTime = nanoTime;
  }

  SummarizedHistory(
      DataSource dataSource,
      PlatformTransactionManager transactions,
      InferenceProvider provider,
      InferenceOptions options,
      Duration time,
      LongSupplier nanoTime) {
    this(
        store(dataSource, transactions),
        new Timelines(USUAL_LIMIT),
        new ProseWriter(provider, options),
        time,
        nanoTime);
  }

  /**
   * @param dataSource the one given to {@code HarnessFactory}
   * @param transactions the manager given to {@code HarnessFactory}
   * @param provider the model that writes the summaries, unless {@link #summarizer} says otherwise
   * @param options how that model is run
   * @throws IllegalArgumentException if the model will not take the options
   */
  public static SummarizedHistory with(
      DataSource dataSource,
      PlatformTransactionManager transactions,
      InferenceProvider provider,
      InferenceOptions options) {
    return new SummarizedHistory(
        dataSource, transactions, provider, options, USUAL_TIME, System::nanoTime);
  }

  private static SummaryStore store(
      DataSource dataSource, PlatformTransactionManager transactions) {
    var jdbc = new JdbcTemplate(Objects.requireNonNull(dataSource, "dataSource"));
    var transaction = new TransactionTemplate(Objects.requireNonNull(transactions, "transactions"));
    // At a higher level, a save that loses would throw instead of saying that it lost.
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    return new SummaryStore(jdbc, transaction);
  }

  /**
   * Sets the limit on the input tokens of a model call. It should be well over twice what the
   * instructions and tools take. The history is cut to make room under the limit, and where they
   * take near half of it there is little room left to grow into, so a summary is written after
   * almost every turn.
   *
   * @param tokens the limit on a model call, from 4 through half of {@link Integer#MAX_VALUE}
   * @return the same with this limit
   * @throws IllegalArgumentException if the limit is outside that range
   */
  public SummarizedHistory limit(int tokens) {
    return new SummarizedHistory(store, new Timelines(tokens), writing, time, nanoTime);
  }

  /**
   * @param summarizer writes the summaries in place of the model. What it uses is not reported.
   * @return the same with this summarizer
   */
  public SummarizedHistory summarizer(Summarizer summarizer) {
    return new SummarizedHistory(store, rules, Writing.of(summarizer), time, nanoTime);
  }

  /** The turns shown whole. It goes with {@link #summaries} of this same object. */
  public HistoryContributor history() {
    LOG.info(
        "Summarized history with a limit of {} tokens: the model must be able to read more than"
            + " twice that",
        rules.limit());
    return past -> rules.history(past, timeline(past));
  }

  /** What is said of the older turns, and the writing of it after a turn. */
  public SummariesContributor summaries() {
    return new SummariesContributor() {
      @Override
      public List<Section> summaries(PastTurns past) {
        return rules.summaries(past, timeline(past));
      }

      @Override
      public void afterTurn(PastTurns past) {
        writeWhatIsDue(past);
      }
    };
  }

  /**
   * Both contributors as one feature, for {@code HarnessFactory.feature} or the builder's {@code
   * feature}. One of these does for several agent types: each type's summaries are kept apart.
   */
  public Customizer<HarnessConfig> feature() {
    return config -> config.history(history(), summaries());
  }

  private Timeline timeline(PastTurns past) {
    return store.read(past.agentType(), past.agentId(), past.encryption());
  }

  /** What one call after a turn has written, to be saved together. */
  private static final class Round {
    final List<Written> summaries = new ArrayList<>();
    Optional<Written> fold = Optional.empty();
  }

  private void writeWhatIsDue(PastTurns past) {
    var timeline = timeline(past);
    var runs = rules.runsDue(past, timeline);
    var round = new Round();
    long began = nanoTime.getAsLong();
    // An error goes on to the caller, and what was written before it is saved all the same.
    try {
      if (summarize(past, runs, round, began)) {
        fold(past, timeline, round, began);
      }
    } finally {
      save(past, timeline, round);
    }
  }

  /**
   * Reads and summarizes the runs until they are done, or the time or the thread says to stop.
   *
   * @return false if a turn could not be read or a summary could not be written
   */
  private boolean summarize(
      PastTurns past, Iterator<List<PastTurn>> runs, Round round, long began) {
    try {
      while (!stopped(began) && runs.hasNext()) {
        var run = runs.next();
        // Reading the run may have taken what was left of the time.
        if (stopped(began)) {
          break;
        }
        var written = checked(writing.summarize(run));
        round.summaries.add(
            new Written(run.getFirst().id(), run.getLast().id(), written.text(), written.usage()));
      }
      return true;
    } catch (Exception e) {
      failed(past, "a summary could not be written, and the turns not summarized stay whole", e);
      return false;
    }
  }

  /** A fold goes only with a summary written in the same round. */
  private void fold(PastTurns past, Timeline timeline, Round round, long began) {
    if (round.summaries.isEmpty()) {
      return;
    }
    var older =
        rules.toFold(
            Stream.concat(timeline.summaries().stream(), round.summaries.stream()).toList());
    if (older.isEmpty() || stopped(began)) {
      return;
    }
    try {
      var fold = checked(writing.fold(older.stream().map(Written::text).toList()));
      if (Timelines.tokens(fold.text()) > LONGEST_FOLD) {
        throw new IllegalStateException("the fold is longer than " + LONGEST_FOLD + " tokens");
      }
      round.fold =
          Optional.of(
              new Written(
                  older.getFirst().from(), older.getLast().through(), fold.text(), fold.usage()));
    } catch (Exception e) {
      failed(past, "the summaries could not be folded, and are kept as they are", e);
    }
  }

  /**
   * The causes of a codec's failure can quote what was stored, so where one is among the causes,
   * only what it says itself is logged.
   */
  private static void failed(PastTurns past, String what, Exception e) {
    if (e instanceof InterruptedException) {
      Thread.currentThread().interrupt();
    }
    var codec =
        Stream.iterate((Throwable) e, Objects::nonNull, Throwable::getCause)
            .limit(CAUSES)
            .filter(CodecException.class::isInstance)
            .findFirst();
    var kind = e.getClass().getName();
    LOG.atWarn()
        .setCause(codec.isPresent() ? null : e)
        .log(
            "{}/{}: {}: {}",
            past.agentType().value(),
            past.agentId().value(),
            what,
            codec.map(failed -> kind + ": " + failed.getMessage()).orElse(kind));
  }

  private static Writing.Text checked(Writing.Text written) {
    if (written.text() == null || written.text().isBlank()) {
      throw new IllegalStateException("the summary is blank");
    }
    return written;
  }

  private boolean stopped(long began) {
    return Thread.currentThread().isInterrupted() || nanoTime.getAsLong() - began >= time.toNanos();
  }

  /** A fold is only made after a summary, so a round without summaries has nothing to save. */
  private void save(PastTurns past, Timeline timeline, Round round) {
    if (round.summaries.isEmpty()) {
      return;
    }
    // Waiting for a connection gives up on an interrupted thread, so the flag is set aside.
    boolean interrupted = Thread.interrupted();
    try {
      if (!store.save(
          past.agentType(),
          past.agentId(),
          past.encryption(),
          timeline,
          round.summaries,
          round.fold)) {
        LOG.info(
            "{}/{}: somebody else saved summaries first, so these are dropped",
            past.agentType().value(),
            past.agentId().value());
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
