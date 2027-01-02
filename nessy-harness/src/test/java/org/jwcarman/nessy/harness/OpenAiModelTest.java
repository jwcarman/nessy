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
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.jwcarman.nessy.harness.Harnesses.ask;

import java.time.Duration;
import java.util.List;
import java.util.OptionalInt;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.Narration;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.harness.AnthropicModelTest.InvoiceFact;
import org.jwcarman.nessy.harness.AnthropicModelTest.InvoiceFact.InvoiceRead;
import org.jwcarman.nessy.harness.AnthropicModelTest.Office;
import org.jwcarman.nessy.harness.AnthropicModelTest.Payable;
import org.jwcarman.nessy.harness.Harnesses.Outcomes;
import org.jwcarman.nessy.harness.Harnesses.Ref;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceNarrator;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.Usage;
import org.jwcarman.varve.openai.OpenAiResponsesProvider;
import org.jwcarman.varve.tool.annotation.AnnotatedTools;

/**
 * On OpenAI's Responses API: {@code -Dnessy.live.openai.model=...}, with the key where OpenAI's SDK
 * looks for it. It costs money. {@code -Dnessy.live.openai.base-url=...} is for a server that only
 * speaks the same language. What is checked is what the harness promises, not the model's wording.
 */
@Tag("live")
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class OpenAiModelTest {

  private static final Duration A_TURN = Duration.ofMinutes(5);
  private static final String MODEL = System.getProperty("nessy.live.openai.model", "");
  private static final String ELSEWHERE = System.getProperty("nessy.live.openai.base-url", "");

  private final List<Usage> used = new CopyOnWriteArrayList<>();

  @Test
  void uses_a_tool_and_gives_a_typed_answer() throws InterruptedException {
    assumeTrue(!MODEL.isBlank(), "no -Dnessy.live.openai.model");
    var type = Harnesses.freshType();
    var agent = AgentId.random();
    var pieces = new AtomicInteger();
    try (var provider =
            OpenAiResponsesProvider.of(config -> {
              config.fromEnv();
              if (!ELSEWHERE.isBlank()) {
                config.baseUrl(ELSEWHERE);
              }
            });
        var server = Harnesses.server(Timing.USUAL)) {
      var outcomes = new Outcomes<Payable>();
      var asked =
          server
              .factory
              .harness(type.value())
              .input(String.class)
              .facts(InvoiceFact.class, Customizer.withDefaults())
              .instructions("You look up what is owed on an invoice.")
              .inference(recording(provider), InferenceOptions.of(MODEL).withMaxOutputTokens(8000))
              .tools(
                  AnnotatedTools.of(new Office(), tools -> tools.resolver(ToolContexts.resolver())),
                  Approver.allow())
              .listener(narrated -> {
                if (narrated.event() instanceof Narration.ContentDelta) {
                  pieces.incrementAndGet();
                }
              })
              .answer(Payable.class)
              .deliver(Ref.class, outcomes)
              .build();

      var recipient = ask(asked, agent, "What do we owe on invoice INV-1001?");

      await().atMost(A_TURN).until(() -> !outcomes.to(recipient).isEmpty());
      var outcome = outcomes.to(recipient).getFirst().outcome();

      System.out.println("LIVE " + outcome);
      report();
      assertThat(server.factory.knowledge(type, agent, InvoiceFact.class).all(InvoiceRead.class))
          .extracting(InvoiceRead::number)
          .contains("INV-1001");
      assertThat(outcome)
          .isInstanceOfSatisfying(
              AskOutcome.Answered.class,
              answered ->
                  assertThat(((Payable) answered.value()).amount())
                      .isEqualByComparingTo("1250.00"));
      await().atMost(Harnesses.LIMIT).until(() -> pieces.get() > 0);
    }
  }

  private void report() {
    used.forEach(usage -> System.out.println("LIVE " + usage));
    System.out.printf(
        "LIVE %d calls of %s in all: input %d (cache read %d, cache write %d), output %d (reasoning"
            + " %d)%n",
        used.size(),
        MODEL,
        total(Usage::input),
        total(Usage::cacheRead),
        total(Usage::cacheWrite),
        total(Usage::output),
        total(Usage::reasoning));
  }

  private int total(Function<Usage, OptionalInt> count) {
    return used.stream().mapToInt(usage -> count.apply(usage).orElse(0)).sum();
  }

  /** The real model, with what each call used written down. */
  private InferenceProvider recording(InferenceProvider model) {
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
        return written(model.infer(context, options));
      }

      @Override
      public InferenceResult infer(
          InferenceContext context, InferenceOptions options, InferenceNarrator narrator) {
        return written(model.infer(context, options, narrator));
      }

      private InferenceResult written(InferenceResult result) {
        used.add(result.usage());
        if (result instanceof InferenceResult.Failure failure) {
          System.out.println("LIVE " + failure);
        }
        return result;
      }
    };
  }
}
