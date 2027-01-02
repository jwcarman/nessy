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

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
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
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.harness.AskHarness;
import org.jwcarman.nessy.harness.AskOutcome;
import org.jwcarman.nessy.harness.Delivery;
import org.jwcarman.nessy.harness.HarnessFactory;
import org.jwcarman.nessy.harness.KnowledgeRenderer;
import org.jwcarman.nessy.harness.PastTurn;
import org.jwcarman.nessy.harness.Saved;
import org.jwcarman.nessy.harness.TurnEvent;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceNarrator;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.Schema;
import org.jwcarman.varve.Section;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Usage;
import org.jwcarman.varve.tool.Tool;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Every part of the harness on one agent: asked with a recipient, with facts, features, state,
 * memory and ambient sections, summaries, encryption, a listener, and a subagent of a subagent that
 * waits for a person. Two servers run it, and one of them is replaced halfway.
 */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class EverythingTogetherTest {

  private static final Duration LIMIT = Duration.ofSeconds(90);
  private static final InferenceOptions OPTIONS = InferenceOptions.of("script");
  private static final BoundCodecFactory<Saved, byte[]> KEY = envelope();
  private static final int ASKS = 16;

  record Return(String order) {}

  record Quote(String cents) {}

  record Verdict(String why) {}

  record Who(String name) {}

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface DeskFact {
    @JsonTypeName("ordered")
    record Ordered(String order) implements DeskFact {}
  }

  private record Heard(Who who, AskOutcome<String> outcome, Delivery delivery) {}

  /** In every piece of text an agent here is given or writes. */
  private final String marker = "mark" + UUID.randomUUID().toString().replace("-", "");

  private final String desk = "desk-" + UUID.randomUUID();
  private final String quotes = "quotes-" + UUID.randomUUID();
  private final String fraud = "fraud-" + UUID.randomUUID();
  private final AgentId agent = AgentId.random();
  private final ConcurrentLinkedQueue<ApprovalRequest> inbox = new ConcurrentLinkedQueue<>();
  private final List<Heard> heard = new CopyOnWriteArrayList<>();
  private final List<TurnEvent> events = new CopyOnWriteArrayList<>();
  private final List<InferenceContext> shown = new CopyOnWriteArrayList<>();
  private final List<HarnessFactory> servers = new ArrayList<>();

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

  @AfterEach
  void close() {
    servers.forEach(HarnessFactory::close);
  }

  /** Calls one tool with the input it was given, and answers with the result. */
  private final class Passing implements InferenceProvider {
    private final String tool;
    private final String field;

    private Passing(String tool, String field) {
      this.tool = tool;
      this.field = field;
    }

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
      if (field == null) {
        shown.add(context);
      }
      var none = OptionalInt.empty();
      int size = 100 * (1 + context.history().size()) + 10 * context.summaries().size();
      var usage = new Usage("script", OptionalInt.of(size), OptionalInt.of(5), none, none, none);
      var turn = context.activeTurn();
      var order = order(((Block.Text) turn.input().getFirst()).text());
      if (turn.exchanges().isEmpty()) {
        var arguments = "{\"order\":\"" + order + "\"}";
        return new InferenceResult.ToolCalls(
            List.of(new Block.ToolCall("c", tool, arguments)), usage);
      }
      var result = turn.exchanges().getLast().results().getFirst();
      var said = result.toString().contains(order) ? order : "LOST " + result;
      var text = field == null ? said : "{\"" + field + "\":\"" + said + "\"}";
      return new InferenceResult.Answer(List.of(new Block.Text(text)), usage);
    }

    @Override
    public InferenceResult infer(
        InferenceContext context, InferenceOptions options, InferenceNarrator narrator) {
      return infer(context, options);
    }
  }

  private String order(String input) {
    int from = input.indexOf(marker);
    int through = input.indexOf(';', from);
    return input.substring(from, through + 1);
  }

  private AskHarness<Return, String, Who> server() {
    var factory =
        HarnessFactory.of(Database.dataSource(), Database.transactions().getTransactionManager());
    servers.add(factory);
    factory.feature(all -> all.encryption(KEY).state("house", (id, turn) -> "rules " + marker));
    Approver person =
        request -> {
          inbox.add(request);
          return Awaited.deferred();
        };
    var innermost =
        factory
            .harness(fraud)
            .input(Return.class)
            .instructions("You check for fraud.")
            .inference(new Passing("look_up", "why"), OPTIONS)
            .tool(new LookUp(), person)
            .answer(Verdict.class)
            .subagent("check_fraud", "Checks.")
            .build();
    var middle =
        factory
            .harness(quotes)
            .input(Return.class)
            .instructions("You quote.")
            .inference(new Passing("check_fraud", "cents"), OPTIONS)
            .tool(innermost, Approver.allow())
            .answer(Quote.class)
            .subagent("get_quote", "Quotes.")
            .build();
    var summaries = new AtomicInteger();
    var older =
        SummarizedHistory.with(
                Database.dataSource(),
                Database.transactions().getTransactionManager(),
                new SizedModel(),
                OPTIONS)
            .summarizer(
                new Summarizer() {
                  @Override
                  public String summarize(List<PastTurn> turns) {
                    return "summary " + summaries.incrementAndGet() + " " + marker;
                  }

                  @Override
                  public String fold(List<String> written) {
                    return written.getLast();
                  }
                })
            .limit(1000);
    var harness =
        factory
            .harness(desk)
            .input(Return.class)
            .facts(
                DeskFact.class,
                facts ->
                    facts
                        .fromInput((input, context) ->
                            context.establish(new DeskFact.Ordered(input.order())))
                        .shownAs(KnowledgeRenderer.eachFact(Object::toString)))
            .instructions("You decide.")
            .inference(new Passing("get_quote", null), OPTIONS)
            .tool(middle, Approver.allow())
            .memory("similar", (id, turn) -> "like " + order(turn.input().toString()))
            .ambient("now", (id, turn) -> "round " + turn.exchanges().size() + " " + marker)
            .feature(older.feature())
            .listener((id, event) -> events.add(event))
            .deliver(
                Who.class, (who, outcome, delivery) -> heard.add(new Heard(who, outcome, delivery)))
            .build();
    factory.start();
    return harness;
  }

  /** Looks an order up: gives back what it was given. */
  private static final class LookUp implements Tool {
    @Override
    public ToolDescriptor descriptor() {
      return new ToolDescriptor("look_up", "Looks it up", new Schema("{\"type\":\"object\"}"));
    }

    @Override
    public ToolResult call(Block.ToolCall call) {
      return ToolResult.of(call, "clean " + call.arguments());
    }
  }

  private void approveUntil(int delivered) {
    await()
        .atMost(LIMIT)
        .pollInterval(Duration.ofMillis(10))
        .until(() -> {
          for (var request = inbox.poll(); request != null; request = inbox.poll()) {
            servers
                .getLast()
                .replies()
                .approve(
                    new AgentType(fraud),
                    request.agentId(),
                    request.idempotencyKey(),
                    ApprovalResult.approvedBy("dana"));
          }
          return heard.stream().map(Heard::who).distinct().count() >= delivered;
        });
  }

  /** The tables in which the marker can be read, as text or as bytes. */
  private List<String> tablesThatShowIt() {
    var jdbc = JdbcClient.create(Database.dataSource());
    var hex = HexFormat.of().formatHex(marker.getBytes(UTF_8));
    var tables =
        jdbc.sql("SELECT tablename FROM pg_tables WHERE schemaname = 'public'")
            .query(String.class)
            .list();
    assertThat(tables).isNotEmpty();
    return tables.stream()
        .filter(table ->
            jdbc.sql("SELECT count(*) FROM " + table + " t WHERE t::text LIKE ? OR t::text LIKE ?")
                    .params("%" + marker + "%", "%" + hex + "%")
                    .query(Integer.class)
                    .single()
                > 0)
        .toList();
  }

  private int openTasks() {
    return JdbcClient.create(Database.dataSource())
        .sql("SELECT count(*) FROM pawl_task WHERE instance_id = ?")
        .param(agent.value().toString())
        .query(Integer.class)
        .single();
  }

  private static List<String> kinds(List<Section> sections) {
    return sections.stream().map(Section::kind).toList();
  }

  @Test
  void every_ask_is_answered_once_in_its_own_words_while_servers_come_and_go() {
    var one = server();
    var two = server();
    for (int i = 0; i < ASKS; i++) {
      (i % 2 == 0 ? one : two).ask(agent, new Return(marker + i + ";"), new Who(marker + "-" + i));
    }
    approveUntil(5);
    assertThat(tablesThatShowIt()).isEmpty();
    servers.removeFirst().close();
    server();
    approveUntil(ASKS);
    await().atMost(LIMIT).until(() -> openTasks() == 0);

    assertThat(heard)
        .extracting(it -> it.who().name())
        .containsExactlyElementsOf(
            IntStream.range(0, ASKS).mapToObj(i -> marker + "-" + i).toList());
    assertThat(heard)
        .extracting(it -> it.outcome() instanceof AskOutcome.Answered<String> a ? a.value() : "no")
        .containsExactlyElementsOf(
            IntStream.range(0, ASKS).mapToObj(i -> marker + i + ";").toList());
    assertThat(heard).extracting(it -> it.delivery().key()).doesNotHaveDuplicates();
    assertThat(tablesThatShowIt()).isEmpty();

    // Each call of the last turn saw everything, and the last turns only after their summaries.
    var last = shown.getLast();
    assertThat(kinds(last.state())).containsExactly("knowledge", "house");
    assertThat(kinds(last.memory())).containsExactly("similar");
    assertThat(last.summaries()).isNotEmpty();
    assertThat(last.history()).isNotEmpty().hasSizeLessThan(ASKS - 1);
    // An event may be lost or told twice, but the listener heard turns end.
    assertThat(events).anyMatch(TurnEvent.TurnEnded.class::isInstance);
  }
}
