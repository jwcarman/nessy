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
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.running;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.api.tool.CallId;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.harness.Harnesses.Turns;
import org.jwcarman.nessy.harness.KnowledgeExampleTest.ReturnFact.CustomerVerified;
import org.jwcarman.nessy.harness.KnowledgeExampleTest.ReturnFact.OrderConfirmed;
import org.jwcarman.nessy.harness.KnowledgeExampleTest.ReturnFact.ReasonGiven;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.tool.annotation.AnnotatedTools;
import org.jwcarman.varve.tool.annotation.ToolMethod;

/** The example of the knowledge specification, run as one conversation. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class KnowledgeExampleTest {

  sealed interface ReturnFact {
    record ReasonGiven(String reason) implements ReturnFact {} // the customer said so

    record OrderConfirmed(OrderId order) implements ReturnFact {} // the system said so

    record CustomerVerified() implements ReturnFact {}
  }

  record OrderId(String value) {
    @Override
    public String toString() {
      return value;
    }
  }

  record Order(OrderId id) {}

  record ReturnRequest(String order, String reason) {}

  static final class OrderBook {
    Order find(String number) {
      return new Order(new OrderId(number));
    }
  }

  static final class ReturnTools {

    private final OrderBook orders = new OrderBook();

    @ToolMethod("Finds an order by its number")
    Order findOrder(
        @Schema(description = "The order number") String number, ToolContext<ReturnFact> context) {
      var order = orders.find(number);
      context.establish(new OrderConfirmed(order.id()));
      return order;
    }

    @ToolMethod(value = "Checks who the customer is", name = "verify_customer")
    String verifyCustomer(ToolContext<ReturnFact> context) {
      context.establish(new CustomerVerified());
      return "verified";
    }

    @ToolMethod(value = "Creates a return", name = "create_return")
    String createReturn() {
      return "return created";
    }
  }

  private static final Block.ToolCall FIND =
      new Block.ToolCall("f", "findOrder", "{\"number\":\"A-1042\"}");
  private static final Block.ToolCall VERIFY = Harnesses.call("v", "verify_customer");
  private static final Block.ToolCall CREATE = Harnesses.call("r", "create_return");

  private static final String REASON = "The customer says the reason is: it arrived broken";
  private static final String CONFIRMED = "Order A-1042 is confirmed.";
  private static final String VERIFIED = "The customer's identity is verified.";

  private final Turns turns = new Turns();
  private final AgentId agentId = AgentId.random();
  private final AgentType type = Harnesses.freshType();
  private final List<ApprovalRequest> approvals = new CopyOnWriteArrayList<>();

  /** Looks the order up, verifies the customer, creates the return, and answers. */
  private final ScriptedModel model =
      new ScriptedModel(context ->
          switch (context.activeTurn().exchanges().size()) {
            case 0 -> Samples.calls(FIND);
            case 1 -> Samples.calls(VERIFY);
            case 2 -> Samples.calls(CREATE);
            default -> Samples.answer("done");
          });

  private final TellHarnessFactory harnesses = Harnesses.factory();

  @AfterEach
  void close() {
    harnesses.close();
  }

  private TellHarness<ReturnRequest> harness() {
    Approver onConfirmedOrders =
        request -> {
          approvals.add(request);
          return Awaited.ready(
              !request.toolName().value().equals("create_return")
                      || request.evidence("order.confirmed").isPresent()
                  ? ApprovalResult.approved()
                  : ApprovalResult.denied("The order is not confirmed."));
        };
    return harnesses.create(
        type,
        ReturnRequest.class,
        config ->
            config
                .instructions("You take returns.")
                .inference(model, OPTIONS)
                .tools(
                    AnnotatedTools.of(
                        new ReturnTools(), tools -> tools.resolver(ToolContexts.resolver())),
                    onConfirmedOrders)
                .whenTurnEnds(turns)
                .knowledge(
                    ReturnFact.class,
                    facts ->
                        facts
                            .knowledgeRenderer(
                                KnowledgeRenderer.eachFact(fact ->
                                    switch (fact) {
                                      case ReasonGiven(var reason) ->
                                          "The customer says the reason is: " + reason;
                                      case OrderConfirmed(var order) ->
                                          "Order " + order + " is confirmed.";
                                      case CustomerVerified() ->
                                          "The customer's identity is verified.";
                                    }))
                            .factsFromInput((input, context) ->
                                context.establish(new ReasonGiven(input.reason())))
                            .offerToolWhen((tool, context) ->
                                switch (tool.name()) {
                                  case "create_return" ->
                                      context.knowledge().has(OrderConfirmed.class)
                                          && context.knowledge().has(CustomerVerified.class);
                                  default -> true;
                                })
                            .enricher((request, context) ->
                                context
                                    .knowledge()
                                    .latest(OrderConfirmed.class)
                                    .ifPresent(fact ->
                                        request.evidence(
                                            "order.confirmed", fact.order().toString())))));
  }

  private static List<String> offered(InferenceContext context) {
    return context.tools().stream().map(ToolDescriptor::name).toList();
  }

  private static Section knowledge(String... lines) {
    return new Section("knowledge", String.join("\n", lines));
  }

  @Test
  void a_return_is_offered_and_approved_once_the_order_is_confirmed_and_the_customer_verified() {
    var harness = harness();

    harness.tell(agentId, new ReturnRequest("A-1042", "it arrived broken"));
    var turn = turns.atLeast(1).getFirst();

    assertThat(model.shown).hasSize(4);
    assertThat(model.shown)
        .extracting(InferenceContext::state)
        .containsOnly(List.of(knowledge(REASON)));
    assertThat(model.shown.getLast().activeTurn().exchanges())
        .extracting(Exchange::ambient)
        .containsExactly(
            List.of(knowledge(REASON, CONFIRMED)),
            List.of(knowledge(REASON, CONFIRMED, VERIFIED)),
            List.of());
    assertThat(offered(model.shown.get(0)))
        .containsExactlyInAnyOrder("findOrder", "verify_customer");
    assertThat(offered(model.shown.get(1)))
        .containsExactlyInAnyOrder("findOrder", "verify_customer");
    assertThat(offered(model.shown.get(2)))
        .containsExactlyInAnyOrder("findOrder", "verify_customer", "create_return");

    var approved =
        running(harness).events(agentId).stream()
            .filter(AgentEvent.ToolApproved.class::isInstance)
            .map(AgentEvent.ToolApproved.class::cast)
            .filter(event -> event.callId().equals(CallId.of("r")))
            .toList();
    assertThat(approved).hasSize(1);
    assertThat(approved.getFirst().evidence().get("order.confirmed").asString())
        .isEqualTo("A-1042");
    assertThat(running(harness).events(agentId))
        .filteredOn(AgentEvent.ToolSucceeded.class::isInstance)
        .extracting(event -> ((AgentEvent.ToolSucceeded) event).callId())
        .containsExactly(CallId.of("f"), CallId.of("v"), CallId.of("r"));
    assertThat(turn.exchanges().getLast().results())
        .containsExactly(ToolResult.of(CREATE, "return created"));
    assertThat(approvals)
        .extracting(request -> request.toolName().value())
        .containsExactly("findOrder", "verify_customer", "create_return");

    Knowledge<ReturnFact> known = harnesses.knowledge(type, agentId, ReturnFact.class);

    assertThat(known.all())
        .containsExactly(
            new ReasonGiven("it arrived broken"),
            new OrderConfirmed(new OrderId("A-1042")),
            new CustomerVerified());
  }
}
