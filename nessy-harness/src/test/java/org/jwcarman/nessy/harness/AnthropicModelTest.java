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

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import io.swagger.v3.oas.annotations.media.Schema;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.Narration;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.api.tool.ReplyOutcome;
import org.jwcarman.nessy.harness.AnthropicModelTest.InvoiceFact.InvoiceRead;
import org.jwcarman.nessy.harness.Harnesses.Outcomes;
import org.jwcarman.nessy.harness.Harnesses.Ref;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceNarrator;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.Usage;
import org.jwcarman.varve.anthropic.AnthropicEffort;
import org.jwcarman.varve.anthropic.AnthropicProperties;
import org.jwcarman.varve.anthropic.AnthropicProvider;
import org.jwcarman.varve.anthropic.AnthropicThinkingType;
import org.jwcarman.varve.tool.annotation.AnnotatedTools;
import org.jwcarman.varve.tool.annotation.ToolMethod;
import tools.jackson.databind.JsonNode;

/**
 * A clerk that thinks, on Anthropic: {@code -Dnessy.live.anthropic.model=...}, with the key where
 * Anthropic's SDK looks for it. It costs money. {@code -Dnessy.live.anthropic.base-url=...} is for
 * a server that only speaks the same language, which is not asked what became of the thoughts. What
 * is checked is what the harness promises, not the model's wording.
 */
@Tag("live")
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AnthropicModelTest {

  private static final Duration A_TURN = Duration.ofMinutes(5);
  private static final String MODEL = System.getProperty("nessy.live.anthropic.model", "");
  private static final String ELSEWHERE = System.getProperty("nessy.live.anthropic.base-url", "");

  /** INV-1005, once somebody has thought about it, which has to be before any tool is called. */
  private static final String PUZZLE =
      "I lost the number of an invoice. It is INV- and then four digits: the smallest odd number"
          + " above 1000 whose digits add up to 6 and which can be divided by 15.";

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface InvoiceFact {
    @JsonTypeName("invoice-read")
    record InvoiceRead(String number, String supplier, BigDecimal amount) implements InvoiceFact {}
  }

  record Invoice(String number, String supplier, BigDecimal amount, String note) {}

  /** What an application keeps, whatever becomes of its agents. */
  static final class Office {

    private static final Map<String, Invoice> INVOICES =
        Map.of(
            "INV-1001", invoice("INV-1001", "Acme Supplies", "1250.00", "Due in 30 days."),
            "INV-1002", invoice("INV-1002", "Birch Paper", "980.50", "Due in 30 days."),
            "INV-1003", invoice("INV-1003", "Cedar Machines", "43000.00", "Due now."),
            "INV-1005", invoice("INV-1005", "Dale Freight", "410.00", "Corrects INV-1006."),
            "INV-1006", invoice("INV-1006", "Dale Freight", "460.00", "Corrected later."));

    final AtomicInteger unreadable = new AtomicInteger();
    final Map<String, Integer> paid = new ConcurrentHashMap<>();

    private static Invoice invoice(String number, String supplier, String amount, String note) {
      return new Invoice(number, supplier, new BigDecimal(amount), note);
    }

    @ToolMethod(
        value = "Reads an invoice: who sent it, what is owed in EUR, and a note",
        name = "read_invoice")
    Invoice read(
        @Schema(description = "The invoice number, such as INV-1000") String number,
        ToolContext<InvoiceFact> context) {
      var invoice = INVOICES.get(number);
      if (invoice == null) {
        unreadable.incrementAndGet();
        throw new IllegalStateException("the scan of " + number + " cannot be read");
      }
      context.establish(new InvoiceRead(number, invoice.supplier(), invoice.amount()));
      return invoice;
    }
  }

  static final class Bank {

    private final Office office;

    Bank(Office office) {
      this.office = office;
    }

    @ToolMethod(
        value = "Pays an invoice in full. Somebody has to approve it, which this asks for itself.",
        name = "pay_invoice")
    String pay(@Schema(description = "The invoice number, such as INV-1000") String number) {
      office.paid.merge(number, 1, Integer::sum);
      return "Paid " + number + " in full.";
    }
  }

  private record Call(InferenceContext context, InferenceResult result) {}

  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final Turns turns = new Turns();
  private final Office office = new Office();
  private final List<ApprovalRequest> inbox = new CopyOnWriteArrayList<>();
  private final List<Call> calls = new CopyOnWriteArrayList<>();

  private final Approver askingAPerson =
      request -> {
        inbox.add(request);
        return Awaited.deferred();
      };

  private Relay relay;
  private AnthropicProvider provider;
  private HarnessFactory factory;
  private TellHarness<String> clerk;

  @BeforeEach
  void connect() throws IOException {
    assumeTrue(!MODEL.isBlank(), "no -Dnessy.live.anthropic.model");
    relay = new Relay(ELSEWHERE.isBlank() ? "https://api.anthropic.com" : ELSEWHERE);
    provider = AnthropicProvider.of(config -> config.fromEnv().baseUrl(relay.url()));
  }

  @AfterEach
  void close() {
    if (factory != null) {
      factory.close();
    }
    if (provider != null) {
      provider.close();
    }
    if (relay != null) {
      relay.close();
      report();
    }
  }

  @Test
  void a_clerk_keeps_its_thoughts_and_its_payments_straight_over_many_turns() {
    start(askingAPerson, _ -> {});

    var first =
        told("Read invoices INV-1001, INV-1002 and INV-1004, all at once. Tell me what we owe.");
    assertThat(office.unreadable.get()).isPositive();
    assertThat(first.exchanges())
        .flatExtracting(exchange -> exchange.results())
        .extracting(ToolResult::failed)
        .contains(true, false);

    clerk.tell(agent, "Pay INV-1001.");
    var payment = asked(1);
    assertThat(payment.evidence("invoice.amount").orElseThrow().asString()).isEqualTo("1250.00");
    factory.close();
    start(askingAPerson, _ -> {});
    answer(payment, ApprovalResult.approvedBy("dana"));
    heard(2);
    assertThat(office.paid).containsExactly(Map.entry("INV-1001", 1));

    clerk.tell(agent, "Read INV-1003 and pay it.");
    answer(asked(2), ApprovalResult.deniedBy("More than 10000 EUR needs the board.", "dana"));
    heard(3);
    assertThat(office.paid).containsOnlyKeys("INV-1001");

    told(
        PUZZLE
            + " Read that one. If its note names another invoice, read that one next. Then tell me by how"
            + " much the two differ.");

    clerk.tell(agent, "Pay INV-1002 as well.");
    answer(asked(3), ApprovalResult.approvedBy("dana"));
    heard(5);

    told("Work out what we have paid so far, and what we still owe on every invoice you read.");
    var last = told("Which invoices did you pay? List their numbers and nothing else.");

    assertThat(said(last)).contains("INV-1001", "INV-1002").doesNotContain("INV-1003");
    assertThat(office.paid).containsOnly(Map.entry("INV-1001", 1), Map.entry("INV-1002", 1));
    assertThat(inbox).hasSize(3);
    assertThat(factory.knowledge(type, agent, InvoiceFact.class).all(InvoiceRead.class))
        .extracting(InvoiceRead::number)
        .contains("INV-1001", "INV-1002", "INV-1003", "INV-1005", "INV-1006");
    assertThat(shownLast().history()).containsExactlyElementsOf(turns.heard.subList(0, 6));
    everythingAskedForCameBackAsItWas();
    if (ELSEWHERE.isBlank()) {
      assertThat(thoughtsShownAgain()).as("thoughts that were shown again").isPositive();
      assertThat(relay.answers())
          .as("answers that say what became of the thoughts")
          .allMatch(answer -> answer.has("input_transformations"));
      assertThat(lostThoughts()).as("thoughts that Anthropic did not take back").isEmpty();
    }
  }

  /**
   * A tool that appears in the middle of a turn changes what came before the thoughts of that turn.
   * What Anthropic does then is printed, not checked.
   */
  @Test
  void a_tool_may_appear_in_the_middle_of_a_turn() {
    start(
        Approver.allow(),
        tools -> tools.offerWhen((tool, context) -> context.knowledge().has(InvoiceRead.class)));

    told(
        PUZZLE
            + " Read that one and the invoice that its note names. Then pay the first, not both.");

    assertThat(calls.getFirst().context().tools()).hasSize(1);
    assertThat(shownLast().tools()).hasSize(2);
    assertThat(office.paid).containsExactly(Map.entry("INV-1005", 1));
    everythingAskedForCameBackAsItWas();
  }

  record Payable(String number, BigDecimal amount) {}

  /** Straight to the vendor, since the relay does not pass on an answer piece by piece. */
  @Test
  void uses_a_tool_and_gives_a_typed_answer() throws InterruptedException {
    var pieces = new AtomicInteger();
    try (var direct =
            AnthropicProvider.of(config -> {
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
              .inference(recording(direct), InferenceOptions.of(MODEL).withMaxOutputTokens(8000))
              .tools(
                  AnnotatedTools.of(office, tools -> tools.resolver(ToolContexts.resolver())),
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

  /** Another run of the application. */
  private void start(Approver ofPayments, Customizer<ToolsConfig<InvoiceFact>> ofBank) {
    factory =
        HarnessFactory.of(Harnesses.dataSource(), Harnesses.transactions().getTransactionManager());
    factory.start();
    clerk =
        factory
            .harness(type.value())
            .input(String.class)
            .facts(
                InvoiceFact.class,
                facts ->
                    facts.shownAs(
                        KnowledgeRenderer.eachFact(fact ->
                            switch (fact) {
                              case InvoiceRead(var number, var supplier, var amount) ->
                                  "Invoice %s from %s is for %s EUR."
                                      .formatted(number, supplier, amount);
                            })))
            .instructions(
                "You are the clerk who settles the invoices of a small company. Do what you"
                    + " are asked and no more. Never pay an invoice you were not asked to"
                    + " pay, and never ask for a payment again once it was denied. Keep"
                    + " your answers short.")
            .inference(
                recording(provider),
                InferenceOptions.of(MODEL)
                    .withMaxOutputTokens(8000)
                    .withProperty(AnthropicProperties.THINKING_TYPE, AnthropicThinkingType.ADAPTIVE)
                    .withProperty(AnthropicProperties.EFFORT, AnthropicEffort.HIGH))
            .tools(
                AnnotatedTools.of(office, tools -> tools.resolver(ToolContexts.resolver())),
                Approver.allow())
            .tools(AnnotatedTools.of(new Bank(office)), ofPayments, ofBank)
            .whenTurnEnds(turns)
            .enricher((request, context) ->
                context.knowledge().all(InvoiceRead.class).stream()
                    .filter(read -> request.arguments().contains(read.number()))
                    .forEach(
                        read -> request.evidence("invoice.amount", read.amount().toPlainString())))
            .build();
  }

  private Turn told(String input) {
    int before = turns.heard.size();
    clerk.tell(agent, input);
    return heard(before + 1);
  }

  private Turn heard(int count) {
    await().atMost(A_TURN).until(() -> turns.heard.size() >= count);
    var turn = turns.heard.get(count - 1);
    assertThat(turn.result())
        .as("turn %d", count)
        .hasValueSatisfying(result -> assertThat(result).isInstanceOf(Turn.Result.Answered.class));
    System.out.println("LIVE turn " + count + ": " + said(turn));
    return turn;
  }

  /** Waits for an approval to be asked for, unless the turn ends without one. */
  private ApprovalRequest asked(int count) {
    int over = turns.heard.size();
    await().atMost(A_TURN).until(() -> inbox.size() >= count || turns.heard.size() > over);
    assertThat(inbox).as(() -> "approvals asked for, after " + turns.heard).hasSize(count);
    return inbox.getLast();
  }

  private void answer(ApprovalRequest request, ApprovalResult result) {
    await()
        .atMost(Harnesses.LIMIT)
        .until(
            () -> factory.replies().approve(type, agent, request.idempotencyKey(), result),
            new ReplyOutcome.Applied()::equals);
  }

  private static String said(Turn turn) {
    return ((Turn.Result.Answered) turn.result().orElseThrow())
        .content().stream()
            .filter(Block.Text.class::isInstance)
            .map(block -> ((Block.Text) block).text())
            .reduce("", String::concat);
  }

  private InferenceContext shownLast() {
    return calls.getLast().context();
  }

  /** What was stored and read again between two calls is what the model said, thoughts included. */
  private void everythingAskedForCameBackAsItWas() {
    int compared = 0;
    for (int i = 0; i + 1 < calls.size(); i++) {
      if (calls.get(i).result() instanceof InferenceResult.ToolCalls asking) {
        assertThat(calls.get(i + 1).context().activeTurn().exchanges().getLast().request())
            .isEqualTo(asking.content());
        compared++;
      }
    }
    assertThat(compared).as("calls that asked for tools").isPositive();
  }

  private long thoughtsShownAgain() {
    return calls.stream()
        .flatMap(call -> call.context().activeTurn().exchanges().stream())
        .flatMap(exchange -> exchange.request().stream())
        .filter(Block.VendorData.class::isInstance)
        .distinct()
        .count();
  }

  private List<JsonNode> lostThoughts() {
    return relay.answers().stream()
        .flatMap(answer -> answer.path("input_transformations").valueStream())
        .toList();
  }

  private void report() {
    calls.forEach(call -> System.out.println("LIVE " + call.result().usage()));
    System.out.printf(
        "LIVE %d calls of %s in all: input %d (cache read %d, cache write %d), output %d (reasoning"
            + " %d)%n",
        calls.size(),
        MODEL,
        total(Usage::input),
        total(Usage::cacheRead),
        total(Usage::cacheWrite),
        total(Usage::output),
        total(Usage::reasoning));
    System.out.println("LIVE thoughts shown again: " + thoughtsShownAgain());
    System.out.println(
        "LIVE answers that say what became of the thoughts: "
            + relay.answers().stream().filter(it -> it.has("input_transformations")).count());
    System.out.println("LIVE thoughts not taken back: " + lostThoughts());
    relay.answers().stream()
        .filter(answer -> answer.has("error"))
        .forEach(answer -> System.out.println("LIVE error " + answer.get("error")));
  }

  private int total(Function<Usage, OptionalInt> count) {
    return calls.stream().mapToInt(call -> count.apply(call.result().usage()).orElse(0)).sum();
  }

  /** The real model, with what it is shown and what it says written down. */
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
        calls.add(new Call(context, result));
        if (result instanceof InferenceResult.Failure failure) {
          System.out.println("LIVE " + failure);
        }
        return result;
      }
    };
  }
}
