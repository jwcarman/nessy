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

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.Narration;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.api.tool.ReplyOutcome;
import org.jwcarman.nessy.harness.Harnesses.Outcomes;
import org.jwcarman.nessy.harness.Harnesses.Ref;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceNarrator;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.Schema;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.openai.OpenAiChatProvider;
import org.jwcarman.varve.tool.Tool;

/**
 * Against a model on this computer: {@code -Dnessy.live.model=...}, and {@code
 * -Dnessy.live.base-url=...} for a server other than LM Studio's usual one. What is checked is what
 * the harness promises, not the model's wording.
 */
@Tag("live")
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class LocalModelTest {

  /** For a turn of a model on this computer, which may have to be loaded first. */
  private static final Duration A_TURN = Duration.ofMinutes(5);

  private static final Schema INVOICE_NUMBER =
      new Schema(
          "{\"type\":\"object\",\"properties\":{\"number\":{\"type\":\"string\"}},"
              + "\"required\":[\"number\"]}");

  private final AgentId agent = AgentId.random();
  private final Turns turns = new Turns();
  private final AtomicInteger reads = new AtomicInteger();
  private final AtomicInteger payments = new AtomicInteger();
  private final List<ApprovalRequest> inbox = new CopyOnWriteArrayList<>();
  private final List<InferenceContext> shown = new CopyOnWriteArrayList<>();

  @Test
  void pays_an_invoice_once_approved_and_remembers_it_in_the_next_turn() {
    var model = System.getProperty("nessy.live.model", "");
    assumeTrue(!model.isBlank(), "no -Dnessy.live.model");
    var read =
        tool(
            "read_invoice",
            "Reads an invoice: who it is from and what is owed. You cannot know these without it.",
            reads,
            () -> "Invoice INV-4471 from Acme Supplies. Amount due: 1250.00 EUR.");
    var pay =
        tool(
            "pay_invoice",
            "Pays an invoice in full. Read the invoice first.",
            payments,
            () -> "Paid 1250.00 EUR to Acme Supplies for invoice INV-4471.");
    Approver askingAPerson =
        request -> {
          inbox.add(request);
          return Awaited.deferred();
        };
    var type = Harnesses.freshType();
    try (var provider =
            OpenAiChatProvider.of(config ->
                config
                    .apiKey("none")
                    .baseUrl(System.getProperty("nessy.live.base-url", "http://localhost:1234/v1"))
                    .vendor("lmstudio"));
        var factory =
            HarnessFactory.of(
                Harnesses.dataSource(), Harnesses.transactions().getTransactionManager())) {
      factory.start();
      var recorded = recording(provider);
      var clerk =
          factory
              .harness(type.value())
              .input(String.class)
              .instructions(
                  "You settle invoices. When asked to pay one, read it, then pay it, then"
                      + " say what you paid.")
              .inference(recorded, InferenceOptions.of(model).withMaxOutputTokens(4000))
              .tools(read, Approver.allow())
              .tools(pay, askingAPerson)
              .whenTurnEnds(turns)
              .build();

      clerk.tell(agent, "Please pay invoice INV-4471.");
      await().atMost(A_TURN).until(() -> !inbox.isEmpty() || !turns.heard.isEmpty());
      assertThat(inbox).as(() -> "no payment was asked for: " + turns.heard).hasSize(1);
      assertThat(payments).hasValue(0);
      assertThat(
              factory
                  .replies()
                  .approve(
                      type,
                      agent,
                      inbox.getFirst().idempotencyKey(),
                      ApprovalResult.approvedBy("dana")))
          .isEqualTo(new ReplyOutcome.Applied());
      await().atMost(A_TURN).until(() -> !turns.heard.isEmpty());
      var first = turns.heard.getFirst();
      print(first);
      assertThat(first.result()).containsInstanceOf(Turn.Result.Answered.class);
      assertThat(reads.get()).isPositive();
      assertThat(payments).hasValue(1);

      clerk.tell(agent, "What did you pay just now? Give the invoice number and the amount.");
      await().atMost(A_TURN).until(() -> turns.heard.size() >= 2);
      var second = turns.heard.get(1);
      print(second);
      assertThat(shown.getLast().history()).containsExactly(first);
      assertThat(second.result())
          .hasValueSatisfying(result ->
              assertThat(said((Turn.Result.Answered) result))
                  .containsAnyOf("4471", "1250", "1,250"));
      assertThat(payments).hasValue(1);
      assertThat(inbox).hasSize(1);
    }
  }

  record Payable(String number, BigDecimal amount) {}

  @Test
  void uses_a_tool_and_gives_a_typed_answer() throws InterruptedException {
    var model = System.getProperty("nessy.live.model", "");
    assumeTrue(!model.isBlank(), "no -Dnessy.live.model");
    var read =
        tool(
            "read_invoice",
            "Reads an invoice: who it is from and what is owed. You cannot know these without it.",
            reads,
            () -> "Invoice INV-4471 from Acme Supplies. Amount due: 1250.00 EUR.");
    var pieces = new AtomicInteger();
    try (var provider =
            OpenAiChatProvider.of(config ->
                config
                    .apiKey("none")
                    .baseUrl(System.getProperty("nessy.live.base-url", "http://localhost:1234/v1"))
                    .vendor("lmstudio"));
        var server = Harnesses.server(Timing.USUAL)) {
      var outcomes = new Outcomes<Payable>();
      var clerk =
          server
              .factory
              .harness(Harnesses.freshType().value())
              .input(String.class)
              .instructions("You look up what is owed on an invoice.")
              .inference(recording(provider), InferenceOptions.of(model).withMaxOutputTokens(4000))
              .tools(read, Approver.allow())
              .listener(narrated -> {
                if (narrated.event() instanceof Narration.ContentDelta) {
                  pieces.incrementAndGet();
                }
              })
              .answer(Payable.class)
              .deliver(Ref.class, outcomes)
              .build();

      var recipient = ask(clerk, agent, "What do we owe on invoice INV-4471?");

      await().atMost(A_TURN).until(() -> !outcomes.to(recipient).isEmpty());
      var outcome = outcomes.to(recipient).getFirst().outcome();

      System.out.println("LIVE " + outcome);
      assertThat(reads.get()).as("invoices read").isPositive();
      assertThat(outcome)
          .isInstanceOfSatisfying(
              AskOutcome.Answered.class,
              answered ->
                  assertThat(((Payable) answered.value()).amount())
                      .isEqualByComparingTo("1250.00"));
      await().atMost(Harnesses.LIMIT).until(() -> pieces.get() > 0);
    }
  }

  private static void print(Turn turn) {
    System.out.println("LIVE " + turn);
  }

  private static String said(Turn.Result.Answered answered) {
    return answered.content().stream()
        .filter(Block.Text.class::isInstance)
        .map(block -> ((Block.Text) block).text())
        .reduce("", String::concat);
  }

  private static Tool tool(
      String name, String description, AtomicInteger runs, Supplier<String> result) {
    var descriptor = new ToolDescriptor(name, description, INVOICE_NUMBER);
    return new Tool() {
      @Override
      public ToolDescriptor descriptor() {
        return descriptor;
      }

      @Override
      public ToolResult call(Block.ToolCall call) {
        runs.incrementAndGet();
        return ToolResult.of(call, result.get());
      }
    };
  }

  /** The real model, with what it is shown written down. */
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
        return written(context, model.infer(context, options));
      }

      @Override
      public InferenceResult infer(
          InferenceContext context, InferenceOptions options, InferenceNarrator narrator) {
        return written(context, model.infer(context, options, narrator));
      }

      private InferenceResult written(InferenceContext context, InferenceResult result) {
        shown.add(context);
        System.out.println("LIVE model said " + result);
        return result;
      }
    };
  }
}
