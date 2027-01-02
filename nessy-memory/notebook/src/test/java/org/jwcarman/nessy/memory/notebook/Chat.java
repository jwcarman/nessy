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
package org.jwcarman.nessy.memory.notebook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.harness.HarnessConfig;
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
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Usage;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** One kind of agent with a feature, on a real harness whose model does what the test says. */
final class Chat implements AutoCloseable {

  private static final Duration LIMIT = Duration.ofSeconds(30);
  private static final Usage USAGE = Usage.unreported("script");

  /** What a model asks for: a tool, and the arguments as the model wrote them. */
  record Ask(String tool, String arguments) {}

  /** A model that makes the calls it was told to, one in each round, and then answers. */
  private static final class Script implements InferenceProvider {

    final List<InferenceContext> shown = new CopyOnWriteArrayList<>();
    volatile List<Ask> asks = List.of();

    @Override
    public String vendor() {
      return "script";
    }

    @Override
    public void validate(InferenceOptions options) {
      // It takes anything.
    }

    @Override
    public InferenceResult infer(InferenceContext context, InferenceOptions options) {
      shown.add(context);
      int done = context.activeTurn().exchanges().size();
      if (done < asks.size()) {
        var ask = asks.get(done);
        return new InferenceResult.ToolCalls(
            List.of(new Block.ToolCall("call-" + shown.size(), ask.tool(), ask.arguments())),
            USAGE);
      }
      return new InferenceResult.Answer(List.of(new Block.Text("done")), USAGE);
    }

    @Override
    public InferenceResult infer(
        InferenceContext context, InferenceOptions options, InferenceNarrator narrator) {
      return infer(context, options);
    }
  }

  private final HarnessFactory factory =
      HarnessFactory.of(Calls.database(), new DataSourceTransactionManager(Calls.database()));
  private final Script model = new Script();
  private final List<AgentId> ended = new CopyOnWriteArrayList<>();
  private final TellHarness<String> harness;

  /**
   * @param type whose feature is under test; one of its own, so that no test does another's work
   */
  Chat(AgentType type, Customizer<HarnessConfig> feature) {
    factory.start();
    harness =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You help.")
            .inference(model, InferenceOptions.of("script"))
            .listener(TurnListener.of(l -> l.onTurnEnded((agentId, _) -> ended.add(agentId))))
            .feature(feature)
            .build();
  }

  static AgentType freshType() {
    return new AgentType("chat-" + UUID.randomUUID());
  }

  /**
   * Takes one turn in which the model makes these calls in order, and gives what it was shown: one
   * context before the first call, and one after each.
   */
  List<InferenceContext> turn(AgentId agentId, Ask... asks) {
    int from = model.shown.size();
    long over = ended.stream().filter(agentId::equals).count();
    model.asks = List.of(asks);
    harness.tell(agentId, "go on");
    await()
        .atMost(LIMIT)
        .pollInterval(Duration.ofMillis(5))
        .until(() -> ended.stream().filter(agentId::equals).count() > over);
    return new ArrayList<>(model.shown.subList(from, model.shown.size()));
  }

  /** What the model is told back when it makes one call. */
  ToolResult call(AgentId agentId, String tool, String arguments) {
    var contexts = turn(agentId, new Ask(tool, arguments));
    assertThat(contexts).hasSize(2);
    return contexts.getLast().activeTurn().exchanges().getFirst().results().getFirst();
  }

  /** What a result says. */
  static String said(ToolResult result) {
    return ((Block.Text) result.content().getFirst()).text();
  }

  /** The tools the model is offered, in the order it is offered them. */
  List<ToolDescriptor> tools() {
    return turn(AgentId.random()).getFirst().tools();
  }

  static List<String> texts(List<Section> sections, String kind) {
    return sections.stream()
        .filter(section -> section.kind().equals(kind))
        .map(Section::text)
        .toList();
  }

  @Override
  public void close() {
    factory.close();
  }
}
