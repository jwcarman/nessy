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
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;

import io.swagger.v3.oas.annotations.media.Schema;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.crypto.KeyGenerator;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.BoundCodecFactory;
import org.jwcarman.codec.crypto.DataKeyProvider;
import org.jwcarman.codec.crypto.EnvelopeCodec;
import org.jwcarman.codec.crypto.JceDataKeyProvider;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.anthropic.AnthropicProvider;
import org.jwcarman.varve.tool.annotation.ToolMethod;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * The samples of the project's README, written as they are there. A change to one of them is made
 * in both places. The samples of the optional modules are in those modules' tests and in the web
 * chat.
 */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class ReadmeSamplesTest {

  private static final Logger log = LoggerFactory.getLogger(ReadmeSamplesTest.class);

  public static class OrderTools {

    @ToolMethod("Looks up the status of an order")
    public String orderStatus(@Schema(description = "The order number") String order) {
      return "Order " + order + " has shipped";
    }
  }

  public static class Mailer {

    @ToolMethod("Sends an email")
    public String sendEmail(@Schema(description = "Who it goes to") String to) {
      return "sent to " + to;
    }
  }

  record Email(String address) {}

  record Quote(String item, int cents) {}

  record PriceQuestion(String item, int count) {}

  interface Accounts {
    String summary(AgentId agentId);
  }

  interface Search {
    String closeTo(List<Block.InputContent> input);
  }

  interface Outbox {
    void sendOnce(String key, Email email, AskOutcome<String> outcome);
  }

  private final HarnessFactory factory = Harnesses.factory();
  private final InferenceOptions options = OPTIONS;
  private final List<Quote> sent = new CopyOnWriteArrayList<>();

  @AfterEach
  void close() {
    factory.close();
  }

  private void send(Email email, Quote quote) {
    sent.add(quote);
  }

  private void apologize(Email email) {
    log.info("no quote");
  }

  /** The first sample. It is compiled and not run, as it calls a vendor. */
  void anAgent(DataSource dataSource) {
    InferenceProvider model = AnthropicProvider.of(config -> config.fromEnv());
    InferenceOptions options = InferenceOptions.of("claude-sonnet-5-5");
    PlatformTransactionManager transactions = new DataSourceTransactionManager(dataSource);
    HarnessFactory factory = HarnessFactory.of(dataSource, transactions);

    TellHarness<String> support =
        factory
            .harness("support")
            .input(String.class)
            .instructions("You answer questions about orders.")
            .inference(model, options)
            .toolMethods(new OrderTools(), Approver.allow())
            .build();

    factory.start();

    AgentId customer = AgentId.random();
    support.tell(customer, "Where is order 1138?");

    factory.turns(new AgentType("support"), customer);
  }

  /**
   * The features, the sections and the encryption that go on a builder or on the factory. The
   * factory has to be one that has made no harness yet.
   */
  void onAFreshFactory(
      HarnessFactory factory,
      InferenceProvider model,
      Accounts accounts,
      Search search,
      Outbox outbox,
      DataKeyProvider keys) {
    factory.feature(
        config -> config.ambient("today", (agentId, turn) -> LocalDate.now().toString()));

    BoundCodecFactory<Saved, byte[]> encryption =
        EnvelopeCodec.builder(keys).buildBoundFactory(Saved::toBytes);

    factory.feature(config -> config.encryption(encryption)); // every harness

    factory
        .harness("everything")
        .input(String.class)
        .instructions("You help.")
        .inference(model, options)
        .listener(
            TurnListener.of(l ->
                l.onToolCallRequested((agentId, event) -> log.info("calls {}", event.toolName()))
                    .onTurnEnded((agentId, event) ->
                        log.info("done {}: {}", agentId, event.trajectory().rounds()))))
        .state("account", (agentId, turn) -> accounts.summary(agentId))
        .memory("similar", (agentId, turn) -> search.closeTo(turn.input()))
        .ambient("now", (agentId, turn) -> Instant.now().toString())
        .encryption(encryption)
        .build();

    factory
        .harness("labeled")
        .input(PriceQuestion.class)
        .instructions("You work out prices.")
        .inference(model, options)
        .inputLabel(question -> question.count() > 100 ? "price:bulk" : "price:retail")
        .build();

    factory
        .harness("once")
        .input(String.class)
        .instructions("You help.")
        .inference(model, options)
        .deliver(
            Email.class,
            (email, outcome, delivery) -> outbox.sendOnce(delivery.key(), email, outcome))
        .build();
  }

  @Test
  void a_told_agent_calls_its_tool() {
    var call = new Block.ToolCall("a", "orderStatus", "{\"order\":\"1138\"}");
    InferenceProvider model = new ScriptedModel(Harnesses.callingThenAnswering(call));

    TellHarness<String> support =
        factory
            .harness("support")
            .input(String.class)
            .instructions("You answer questions about orders.")
            .inference(model, options)
            .toolMethods(new OrderTools(), Approver.allow())
            .build();

    AgentId customer = AgentId.random();
    support.tell(customer, "Where is order 1138?");

    var type = new AgentType("support");
    await()
        .atMost(LIMIT)
        .until(() ->
            factory.turns(type, customer).values().stream()
                .anyMatch(turn -> turn.result().isPresent()));
    assertThat(factory.turns(type, customer)).hasSize(1);
  }

  @Test
  void the_asked_agent_delivers_its_quote() {
    InferenceProvider model =
        new ScriptedModel(_ -> Samples.answer("{\"item\":\"widget\",\"cents\":100}"));

    AskHarness<String, Quote, Email> quotes =
        factory
            .harness("quotes")
            .input(String.class)
            .instructions("You quote prices.")
            .inference(model, options)
            .answer(Quote.class)
            .deliver(
                Email.class,
                (email, outcome) -> {
                  switch (outcome) {
                    case AskOutcome.Answered<Quote> answered -> send(email, answered.value());
                    case AskOutcome.Refused<Quote> _, AskOutcome.Failed<Quote> _ ->
                        apologize(email);
                  }
                })
            .build();

    quotes.ask(AgentId.random(), "Ten blue widgets", new Email("pat@example.com"));

    await().atMost(LIMIT).until(() -> !sent.isEmpty());
    assertThat(sent).containsExactly(new Quote("widget", 100));
  }

  @Test
  void a_subagent_is_a_tool_of_another_agent() {
    InferenceProvider model = new ScriptedModel(_ -> Samples.answer("done"));

    Subagent pricing =
        factory
            .harness("pricing")
            .input(PriceQuestion.class)
            .instructions("You work out prices.")
            .inference(model, options)
            .answer(Quote.class)
            .subagent("get_price", "Works out the price of an order")
            .build();

    TellHarness<String> sales =
        factory
            .harness("sales")
            .input(String.class)
            .instructions("You sell widgets.")
            .inference(model, options)
            .tool(pricing, Approver.allow())
            .build();

    assertThat(sales).isNotNull();
  }

  @Test
  void a_person_approves_what_waits() {
    var call = new Block.ToolCall("a", "sendEmail", "{\"to\":\"pat@example.com\"}");
    InferenceProvider model = new ScriptedModel(Harnesses.callingThenAnswering(call));
    Approver person = request -> Awaited.deferred();

    TellHarness<String> assistant =
        factory
            .harness("assistant")
            .input(String.class)
            .instructions("You send mail when asked.")
            .inference(model, options)
            .toolMethods(
                new Mailer(), // sendEmail(to)
                person,
                tools ->
                    tools.describeAction(
                        (tool, arguments) -> "Send an email to " + arguments.get("to").asString()))
            .build();
    var agent = AgentId.random();
    assistant.tell(agent, "Write to Pat");
    var type = new AgentType("assistant");
    await()
        .atMost(LIMIT)
        .until(() -> !factory.work().status(type, agent).waitingApprovals().isEmpty());
    assertThat(factory.work().status(type, agent).waitingApprovals())
        .extracting(ApprovalRequest::action)
        .containsExactly("Send an email to pat@example.com");

    for (ApprovalRequest request : factory.work().waitingApprovals()) {
      factory
          .replies()
          .approve(
              request.agentType(),
              request.agentId(),
              request.idempotencyKey(),
              ApprovalResult.approvedBy("pat")); // or ApprovalResult.denied("why")
    }

    await()
        .atMost(LIMIT)
        .until(() -> factory.work().status(type, agent).waitingApprovals().isEmpty());
  }

  @Test
  void the_other_samples_build() {
    InferenceProvider model = new ScriptedModel(_ -> Samples.answer("done"));
    var keys = keys();

    onAFreshFactory(
        factory,
        model,
        agentId -> "nothing",
        input -> "nothing",
        (key, email, outcome) -> log.info("sent"),
        keys);

    assertThat(factory.turns(new AgentType("everything"), AgentId.random())).isEmpty();
  }

  private static DataKeyProvider keys() {
    try {
      var generator = KeyGenerator.getInstance("AES");
      generator.init(256);
      return new JceDataKeyProvider("test", Map.of("test", generator.generateKey()));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
