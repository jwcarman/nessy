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

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;

import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.crypto.KeyGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.BoundCodecFactory;
import org.jwcarman.codec.Codec;
import org.jwcarman.codec.crypto.DecryptionException;
import org.jwcarman.codec.crypto.EnvelopeCodec;
import org.jwcarman.codec.crypto.JceDataKeyProvider;
import org.jwcarman.codec.crypto.KeyAccessException;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.BacklogPolicy;
import org.jwcarman.nessy.api.tool.ApprovalRequest;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.harness.ReturnFact.ReasonGiven;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolResult;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class EncryptionTest {

  /** What a subagent is asked. */
  record Check(String order) {}

  /** Who hears how an ask turned out. */
  record WhoHears(String address) {}

  /** A value as it lies in one column, and what it belongs to. */
  private record Row(String column, Saved saved, byte[] bytes) {}

  private static final Set<String> COLUMNS =
      Set.of(
          "nessy_approval_task.evidence",
          "nessy_backlog.input",
          "nessy_backlog.recipient",
          "nessy_content.body",
          "nessy_fact.body",
          "nessy_owed.recipient",
          "pawl_event.body",
          "pawl_instance.state",
          "pawl_task.body");

  private static final BoundCodecFactory<Saved, byte[]> ONE_KEY = envelope();
  private static final BoundCodecFactory<Saved, byte[]> ANOTHER_KEY = envelope();

  /** In every piece of text an agent here is given or writes. */
  private final String marker = "mark" + UUID.randomUUID().toString().replace("-", "");

  private final AgentType parentType = Harnesses.freshType();
  private final AgentType childType = Harnesses.freshType();
  private final AgentType toldType = Harnesses.freshType();
  private final AgentId parentAgent = AgentId.random();
  private final AgentId toldAgent = AgentId.random();

  private final List<ApprovalRequest> inbox = new CopyOnWriteArrayList<>();
  private final Map<String, AskOutcome<String>> outcomes = new ConcurrentHashMap<>();
  private final List<String> toldShown = new CopyOnWriteArrayList<>();
  private final CountDownLatch go = new CountDownLatch(1);

  private final List<Harnesses.Server> servers = new ArrayList<>();

  private Harnesses.Server server;
  private AskHarness<String, String, WhoHears> parent;
  private TellHarness<String> told;

  private static BoundCodecFactory<Saved, byte[]> envelope() {
    try {
      var generator = KeyGenerator.getInstance("AES");
      generator.init(256, new SecureRandom());
      var keys = new JceDataKeyProvider("test", Map.of("test", generator.generateKey()));
      return EnvelopeCodec.builder(keys).buildBoundFactory(Saved::toBytes);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @AfterEach
  void close() {
    go.countDown();
    servers.forEach(Harnesses.Server::close);
  }

  /**
   * A parent that is asked, its subagent, whose tool waits for a person, and an agent that is told.
   * Each is encrypted as given, or not at all if null. The told agent's model waits to be let go.
   */
  private void start(
      BoundCodecFactory<Saved, byte[]> parentKey, BoundCodecFactory<Saved, byte[]> childKey) {
    server = Harnesses.server();
    servers.add(server);
    var factory = server.factory;
    Approver person =
        request -> {
          inbox.add(request);
          return Awaited.deferred();
        };
    var lookUp = Harnesses.tool("look_up", call -> ToolResult.of(call, "stolen " + marker));
    var childModel =
        new ScriptedModel(context ->
            context.activeTurn().exchanges().isEmpty()
                ? Samples.calls(new Block.ToolCall("c", "look_up", "{\"card\":\"" + marker + "\"}"))
                : Samples.answer("fraud " + marker));
    var child =
        factory
            .harness(childType.value())
            .input(Check.class)
            .instructions("You check for fraud. " + marker)
            .inference(childModel, OPTIONS)
            .tool(
                lookUp,
                person,
                tools -> tools.enricher(request -> request.evidence("note", marker)));
    var parentModel =
        new ScriptedModel(context ->
            context.activeTurn().exchanges().isEmpty()
                ? Samples.calls(
                    new Block.ToolCall("p", "check_fraud", "{\"order\":\"" + marker + "\"}"))
                : Samples.answer("refused " + marker));
    var parentSettings =
        factory
            .harness(parentType.value())
            .input(String.class)
            .facts(
                ReturnFact.class,
                facts ->
                    facts.fromInput((input, context) -> context.establish(new ReasonGiven(input))))
            .instructions("You handle returns. " + marker)
            .inference(parentModel, OPTIONS);
    var toldModel =
        new ScriptedModel(context -> {
          toldShown.add(((Block.Text) context.activeTurn().input().getFirst()).text());
          pass(go);
          return Samples.answer("noted " + marker);
        });
    var toldSettings =
        factory
            .harness(toldType.value())
            .input(String.class)
            .instructions("You take notes. " + marker)
            .inference(toldModel, OPTIONS)
            .history(HistoryContributor.capped(100_000), past -> List.of());
    if (childKey != null) {
      child.encryption(childKey);
    }
    if (parentKey != null) {
      parentSettings.encryption(parentKey);
      toldSettings.encryption(parentKey);
    }
    var subagent =
        child.answer(String.class).subagent("check_fraud", "Checks an order for fraud.").build();
    parent =
        parentSettings
            .tool(subagent, Approver.allow())
            .deliver(
                WhoHears.class, (recipient, outcome) -> outcomes.put(recipient.address(), outcome))
            .build();
    told = toldSettings.backlogPolicy(BacklogPolicy.replaceBy(input -> input)).build();
  }

  private static void pass(CountDownLatch gate) {
    try {
      if (!gate.await(LIMIT.toSeconds(), TimeUnit.SECONDS)) {
        throw new IllegalStateException("never let go");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private WhoHears who(String name) {
    return new WhoHears(name + "-" + marker);
  }

  private AskOutcome<String> outcomeFor(String name) {
    var address = who(name).address();
    await().atMost(LIMIT).until(() -> outcomes.containsKey(address));
    return outcomes.get(address);
  }

  private ApprovalRequest request(int number) {
    await().atMost(LIMIT).until(() -> inbox.size() >= number);
    return inbox.get(number - 1);
  }

  /** Two asks, of which the first waits for a person and the second behind it. */
  private void askTwiceAndWait() {
    parent.ask(parentAgent, "broken " + marker, who("one"));
    request(1);
    parent.ask(parentAgent, "broken " + marker, who("two"));
  }

  private void tellTwice() {
    told.tell(toldAgent, "first " + marker);
    await().atMost(LIMIT).until(() -> !toldShown.isEmpty());
    told.tell(toldAgent, "second " + marker);
  }

  private void approveBoth() {
    for (int number = 1; number <= 2; number++) {
      var request = request(number);
      server
          .factory
          .replies()
          .approve(
              childType, request.agentId(), request.idempotencyKey(), ApprovalResult.approved());
      outcomeFor(number == 1 ? "one" : "two");
    }
  }

  private void letTheToldFinish() {
    go.countDown();
    await().atMost(LIMIT).until(() -> toldShown.size() == 2);
  }

  private static String answerOf(AskOutcome<String> outcome) {
    return ((AskOutcome.Answered<String>) outcome).value();
  }

  private static UUID uuid(String instanceId) {
    return UUID.fromString(instanceId);
  }

  /** Every value that lies in a {@code BYTEA} column for these agents, but for the hashes. */
  private List<Row> rows() {
    var jdbc = JdbcClient.create(Harnesses.dataSource());
    var rows = new ArrayList<Row>();
    for (AgentType type : List.of(parentType, childType, toldType)) {
      var name = type.value();
      jdbc.sql("SELECT * FROM nessy_backlog WHERE agent_type = ?")
          .param(name)
          .query(row -> {
            var agent = row.getObject("agent_id", UUID.class);
            var id = row.getObject("id", UUID.class);
            rows.add(
                new Row(
                    "nessy_backlog.input",
                    new Saved.Input(name, agent, id),
                    row.getBytes("input")));
            if (row.getBytes("recipient") != null) {
              rows.add(
                  new Row(
                      "nessy_backlog.recipient",
                      new Saved.Recipient(name, agent, id),
                      row.getBytes("recipient")));
            }
          });
      jdbc.sql("SELECT * FROM nessy_owed WHERE agent_type = ?")
          .param(name)
          .query(row -> {
            rows.add(
                new Row(
                    "nessy_owed.recipient",
                    new Saved.Recipient(
                        name,
                        row.getObject("agent_id", UUID.class),
                        row.getObject("input_id", UUID.class)),
                    row.getBytes("recipient")));
          });
      jdbc.sql("SELECT * FROM nessy_content WHERE agent_type = ?")
          .param(name)
          .query(row -> {
            rows.add(
                new Row(
                    "nessy_content.body",
                    new Saved.Content(
                        name,
                        row.getObject("agent_id", UUID.class),
                        HexFormat.of().formatHex(row.getBytes("hash"))),
                    row.getBytes("body")));
          });
      jdbc.sql("SELECT * FROM nessy_fact WHERE agent_type = ?")
          .param(name)
          .query(row -> {
            rows.add(
                new Row(
                    "nessy_fact.body",
                    new Saved.Fact(
                        name,
                        row.getObject("agent_id", UUID.class),
                        row.getObject("id", UUID.class)),
                    row.getBytes("body")));
          });
      jdbc.sql("SELECT * FROM nessy_approval_task WHERE agent_type = ?")
          .param(name)
          .query(row -> {
            rows.add(
                new Row(
                    "nessy_approval_task.evidence",
                    new Saved.Evidence(
                        name,
                        row.getObject("agent_id", UUID.class),
                        row.getObject("idempotency_key", UUID.class)),
                    row.getBytes("evidence")));
          });
      for (String machine : List.of(name, name + " deliveries", name + " after turns")) {
        jdbc.sql("SELECT * FROM pawl_instance WHERE state_machine = ? AND state IS NOT NULL")
            .param(machine)
            .query(row -> {
              rows.add(
                  new Row(
                      "pawl_instance.state",
                      new Saved.Snapshot(
                          name,
                          uuid(row.getString("instance_id")),
                          machine,
                          row.getInt("state_events")),
                      row.getBytes("state")));
            });
        jdbc.sql("SELECT * FROM pawl_event WHERE state_machine = ?")
            .param(machine)
            .query(row -> {
              rows.add(
                  new Row(
                      "pawl_event.body",
                      new Saved.Event(
                          name,
                          uuid(row.getString("instance_id")),
                          machine,
                          // The version that the event took its state machine to.
                          row.getInt("seq") + 1),
                      row.getBytes("body")));
            });
        jdbc.sql("SELECT * FROM pawl_task WHERE state_machine = ?")
            .param(machine)
            .query(row -> {
              rows.add(
                  new Row(
                      "pawl_task.body",
                      new Saved.Task(
                          name,
                          uuid(row.getString("instance_id")),
                          machine,
                          row.getObject("id", UUID.class)),
                      row.getBytes("body")));
            });
      }
    }
    return rows;
  }

  private static boolean holds(byte[] bytes, String text) {
    return new String(bytes, ISO_8859_1).contains(text);
  }

  /** The columns, of all that hold bytes, in which some row of any agent holds the text. */
  private static List<String> columnsHolding(String text) {
    var jdbc = JdbcClient.create(Harnesses.dataSource());
    var columns =
        jdbc.sql(
                """
                SELECT table_name || '.' || column_name FROM information_schema.columns
                WHERE data_type = 'bytea' AND table_schema = current_schema()
                  AND (table_name LIKE 'nessy%' OR table_name LIKE 'pawl%')
                """)
            .query(String.class)
            .list();
    assertThat(columns).containsAll(COLUMNS);
    return columns.stream()
        .filter(column -> {
          var at = column.split("\\.");
          return jdbc.sql(
                      "SELECT count(*) FROM " + at[0] + " WHERE position(? IN " + at[1] + ") > 0")
                  .param(text.getBytes(UTF_8))
                  .query(Integer.class)
                  .single()
              > 0;
        })
        .toList();
  }

  private static Set<String> columnsOf(List<Row> rows) {
    return rows.stream().map(Row::column).collect(Collectors.toSet());
  }

  @Test
  void everything_an_agent_does_works_when_encrypted() {
    start(ONE_KEY, ONE_KEY);
    go.countDown();
    askTwiceAndWait();
    assertThat(
            server.factory.work().status(parentType, parentAgent).waitingApprovals().stream()
                .map(request -> request.evidence().get("note").asString())
                .toList())
        .containsExactly(marker);

    // Another server takes over, with nothing but what is saved.
    server.close();
    start(ONE_KEY, ONE_KEY);
    tellTwice();
    approveBoth();
    letTheToldFinish();

    assertThat(answerOf(outcomeFor("one"))).isEqualTo("refused " + marker);
    assertThat(answerOf(outcomeFor("two"))).isEqualTo("refused " + marker);
    assertThat(server.factory.knowledge(parentType, parentAgent, ReturnFact.class).all())
        .containsExactly(new ReasonGiven("broken " + marker));
    assertThat(server.factory.turns(parentType, parentAgent)).hasSize(2);
    assertThat(toldShown).containsExactly("first " + marker, "second " + marker);
  }

  @Test
  void no_saved_bytes_can_be_read_without_it() {
    start(ONE_KEY, ONE_KEY);
    askTwiceAndWait();
    tellTwice();

    assertThat(columnsOf(rows())).isEqualTo(COLUMNS);
    assertThat(columnsHolding(marker)).isEmpty();

    approveBoth();
    letTheToldFinish();
    assertThat(columnsHolding(marker)).isEmpty();
    // An envelope begins with these.
    var after = rows();
    assertThat(after).isNotEmpty();
    assertThat(after).allMatch(row -> row.bytes()[0] == 'J' && row.bytes()[1] == 'C');
  }

  @Test
  void a_row_holds_nothing_that_was_said() {
    start(ONE_KEY, ONE_KEY);
    askTwiceAndWait();
    tellTwice();
    approveBoth();
    letTheToldFinish();

    // Two turns each of the parent, its subagent and the told agent.
    await().atMost(LIMIT).until(() -> rowsOf("nessy_agent_turn").size() == 6);

    // A known path is written with the first turn that takes it, so the turns' rows are enough.
    var known = rowsOf("nessy_known_trajectory");
    assertThat(known).isNotEmpty();
    var rows = rowsOfTurns();
    assertThat(rows).isNotEmpty();
    assertThat(rows).noneMatch(row -> row.contains(marker));
    // The names of tools are there to be read.
    assertThat(rows).anyMatch(row -> row.contains("look_up"));
  }

  /** Every row of a turn and of a known path, of these agents, as text. */
  private List<String> rowsOfTurns() {
    return Stream.concat(
            rowsOf("nessy_agent_turn").stream(), rowsOf("nessy_known_trajectory").stream())
        .toList();
  }

  private List<String> rowsOf(String table) {
    var jdbc = JdbcClient.create(Harnesses.dataSource());
    var types = List.of(parentType.value(), childType.value(), toldType.value());
    return jdbc.sql("SELECT t::text FROM " + table + " t WHERE t.agent_type IN (:types)")
        .param("types", types)
        .query(String.class)
        .list();
  }

  @Test
  void a_parent_and_its_subagent_can_have_different_ones() {
    start(ONE_KEY, ANOTHER_KEY);
    go.countDown();
    askTwiceAndWait();
    var waiting = rows();
    tellTwice();
    approveBoth();
    letTheToldFinish();

    assertThat(answerOf(outcomeFor("two"))).isEqualTo("refused " + marker);
    var childKey =
        waiting.stream().filter(row -> row.saved().agentType().equals(childType.value())).toList();
    // The question and who it is for are saved in the subagent's rows, with the subagent's.
    assertThat(columnsOf(childKey)).contains("nessy_owed.recipient", "nessy_content.body");
    assertThat(childKey)
        .allSatisfy(row -> {
          assertThat(ANOTHER_KEY.create(row.saved()).decode(row.bytes())).isNotEmpty();
          var parents = ONE_KEY.create(row.saved());
          var bytes = row.bytes();
          assertThatThrownBy(() -> parents.decode(bytes)).isInstanceOf(DecryptionException.class);
        });
    var parents =
        waiting.stream().filter(row -> row.saved().agentType().equals(parentType.value())).toList();
    assertThat(parents).isNotEmpty();
    assertThat(parents)
        .allSatisfy(
            row -> assertThat(ONE_KEY.create(row.saved()).decode(row.bytes())).isNotEmpty());
  }

  @Test
  void bytes_moved_to_another_row_or_agent_are_refused() {
    start(ONE_KEY, ONE_KEY);
    askTwiceAndWait();
    tellTwice();

    var rows = rows();

    assertThat(columnsOf(rows)).isEqualTo(COLUMNS);
    for (Row row : rows) {
      assertThat(ONE_KEY.create(row.saved()).decode(row.bytes())).isNotEmpty();
      // Where else it could be put: any other row, and the same row of another agent.
      var elsewhere = new ArrayList<Saved>(rows.stream().map(Row::saved).toList());
      // A waiting input's recipient is the same thing once its turn has begun.
      elsewhere.removeIf(row.saved()::equals);
      elsewhere.add(moved(row.saved()));
      var bytes = row.bytes();
      assertThat(elsewhere)
          .allSatisfy(other -> {
            var codec = ONE_KEY.create(other);
            assertThatThrownBy(() -> codec.decode(bytes)).isInstanceOf(DecryptionException.class);
          });
    }
  }

  /** The same row of the same type, but of another agent. */
  private static Saved moved(Saved saved) {
    var other = UUID.randomUUID();
    return switch (saved) {
      case Saved.Input(var type, var agent, var id) -> new Saved.Input(type, other, id);
      case Saved.Recipient(var type, var agent, var id) -> new Saved.Recipient(type, other, id);
      case Saved.Content(var type, var agent, var hash) -> new Saved.Content(type, other, hash);
      case Saved.Fact(var type, var agent, var id) -> new Saved.Fact(type, other, id);
      case Saved.Evidence(var type, var agent, var key) -> new Saved.Evidence(type, other, key);
      case Saved.Summary(var type, var agent, var id) -> new Saved.Summary(type, other, id);
      case Saved.Event(var type, var agent, var machine, var version) ->
          new Saved.Event(type, other, machine, version);
      case Saved.Snapshot(var type, var agent, var machine, var version) ->
          new Saved.Snapshot(type, other, machine, version);
      case Saved.Task(var type, var agent, var machine, var task) ->
          new Saved.Task(type, other, machine, task);
    };
  }

  @Test
  void no_two_things_saved_have_the_same_bytes_to_belong_to() {
    var agent = UUID.randomUUID();
    var id = UUID.randomUUID();
    var things = new ArrayList<Saved>();
    for (String type : List.of("a", "ab")) {
      things.add(new Saved.Input(type, agent, id));
      things.add(new Saved.Recipient(type, agent, id));
      things.add(new Saved.Content(type, agent, id.toString()));
      things.add(new Saved.Fact(type, agent, id));
      things.add(new Saved.Evidence(type, agent, id));
      things.add(new Saved.Summary(type, agent, id));
      for (String machine : List.of("a", "a deliveries")) {
        things.add(new Saved.Event(type, agent, machine, 1));
        things.add(new Saved.Event(type, agent, machine, 11));
        things.add(new Saved.Snapshot(type, agent, machine, 1));
        things.add(new Saved.Task(type, agent, machine, id));
      }
    }
    things.add(new Saved.Input("a", id, agent));

    var bytes = new HashSet<String>();
    things.forEach(thing -> bytes.add(HexFormat.of().formatHex(thing.toBytes())));

    assertThat(bytes).hasSameSizeAs(things);
  }

  @Test
  void the_same_content_is_saved_once() {
    var type = Harnesses.freshType();
    var agent = AgentId.random();
    var contents =
        new Contents(
            new JdbcTemplate(Harnesses.dataSource()),
            new Codecs(type, ONE_KEY),
            Harnesses.transactions());
    List<Block> said = List.of(new Block.Text(marker));

    var first = contents.put(agent, said);
    var second = contents.put(agent, said);

    assertThat(second).isEqualTo(first);
    assertThat(
            JdbcClient.create(Harnesses.dataSource())
                .sql("SELECT count(*) FROM nessy_content WHERE agent_id = ?")
                .param(agent.value())
                .query(Integer.class)
                .single())
        .isOne();
    assertThat(contents.get(agent, List.of(first))).containsEntry(first, said);
  }

  @Test
  void the_same_fact_is_established_once() {
    start(ONE_KEY, ONE_KEY);
    go.countDown();
    askTwiceAndWait();
    approveBoth();

    assertThat(
            JdbcClient.create(Harnesses.dataSource())
                .sql("SELECT count(*) FROM nessy_fact WHERE agent_id = ?")
                .param(parentAgent.value())
                .query(Integer.class)
                .single())
        .isOne();
  }

  @Test
  void an_agent_takes_one_encryption() {
    var config = new HarnessConfig().encryption(ONE_KEY);

    assertThatThrownBy(() -> config.encryption(ANOTHER_KEY))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("the encryption is set twice");
  }

  /** A key service that can be down for the kinds of thing a test names. */
  private static final class KeyService implements BoundCodecFactory<Saved, byte[]> {

    final AtomicInteger refused = new AtomicInteger();
    volatile Predicate<Saved> down = saved -> false;

    @Override
    public Codec<byte[]> create(Saved saved) {
      var real = ONE_KEY.create(saved);
      return new Codec<>() {
        @Override
        public byte[] encode(byte[] value) {
          reach(saved);
          return real.encode(value);
        }

        @Override
        public byte[] decode(byte[] bytes) {
          reach(saved);
          return real.decode(bytes);
        }
      };
    }

    private void reach(Saved saved) {
      if (down.test(saved)) {
        refused.incrementAndGet();
        throw new KeyAccessException("the key service is down");
      }
    }
  }

  @Test
  void a_key_service_that_is_down_for_a_while_loses_no_work() {
    var keys = new KeyService();
    var first = new CountDownLatch(1);
    server = Harnesses.server();
    servers.add(server);
    var heard = new Harnesses.Outcomes<String>();
    var model =
        new ScriptedModel(context -> {
          pass(first);
          return Samples.answer("done");
        });
    var harness =
        server
            .factory
            .harness(parentType.value())
            .input(String.class)
            .instructions("You answer.")
            .inference(model, OPTIONS)
            .encryption(keys)
            .deliver(Harnesses.Ref.class, heard)
            .build();
    var one = Harnesses.ask(harness, parentAgent, "one");
    await().atMost(LIMIT).until(() -> model.shown.size() == 1);
    var two = Harnesses.ask(harness, parentAgent, "two");

    // Neither what waits nor who is to hear can be read.
    keys.down = saved -> saved instanceof Saved.Input || saved instanceof Saved.Recipient;
    var nobody = Harnesses.Ref.fresh();
    assertThatThrownBy(() -> harness.ask(parentAgent, "lost", nobody))
        .isInstanceOf(KeyAccessException.class);
    first.countDown();
    await().atMost(LIMIT).until(() -> keys.refused.get() > 4);

    assertThat(heard.all).isEmpty();
    assertThat(Harnesses.rowsWaiting(parentAgent)).isOne();

    keys.down = saved -> false;

    assertThat(answerOf(heard.of(one))).isEqualTo("done");
    assertThat(answerOf(heard.of(two))).isEqualTo("done");
    assertThat(heard.to(nobody)).isEmpty();
  }

  @Test
  void what_a_backlog_policy_writes_back_keeps_its_row_when_encrypted() {
    server = Harnesses.server();
    servers.add(server);
    var model =
        new ScriptedModel(context -> {
          pass(go);
          return Samples.answer("noted");
        });
    BacklogPolicy<String> writingAllBack =
        (waiting, arriving) -> {
          var next = new ArrayList<>(waiting.all());
          next.add(arriving);
          waiting.rewrite(next);
        };
    var harness =
        server
            .factory
            .harness(toldType.value())
            .input(String.class)
            .instructions("You take notes.")
            .inference(model, OPTIONS)
            .encryption(ONE_KEY)
            .backlogPolicy(writingAllBack)
            .build();
    harness.tell(toldAgent, "first");
    await().atMost(LIMIT).until(() -> model.shown.size() == 1);
    harness.tell(toldAgent, "second");
    var before = waitingRows();

    harness.tell(toldAgent, "third");

    assertThat(before).hasSize(1);
    assertThat(waitingRows()).hasSize(2).startsWith(before.getFirst());
  }

  /** The id and the saved bytes of each input that waits for the told agent, in order. */
  private List<String> waitingRows() {
    return JdbcClient.create(Harnesses.dataSource())
        .sql("SELECT id, input FROM nessy_backlog WHERE agent_id = ? ORDER BY place")
        .param(toldAgent.value())
        .query(
            (row, n) -> row.getString("id") + " " + HexFormat.of().formatHex(row.getBytes("input")))
        .list();
  }

  @Test
  void a_record_that_cannot_be_decrypted_for_the_moment_is_not_unreadable() {
    var family = RecordFamily.facts(ReturnFact.class);
    var down = new KeyAccessException("the key service is down");

    assertThatThrownBy(() ->
            family.read(() -> {
              throw down;
            }))
        .isSameAs(down);
  }

  @Test
  void a_record_that_can_never_be_decrypted_is_unreadable() {
    var family = RecordFamily.facts(ReturnFact.class);
    var lost = new DecryptionException("no");

    assertThatThrownBy(() ->
            family.read(() -> {
              throw lost;
            }))
        .isInstanceOf(RecordFamily.UnreadableRecord.class);
  }

  @Test
  void no_name_of_a_class_is_saved() {
    start(null, null);
    askTwiceAndWait();
    tellTwice();
    var before = rows();
    approveBoth();
    letTheToldFinish();
    var rows = new ArrayList<>(before);
    rows.addAll(rows());

    assertThat(columnsOf(rows)).isEqualTo(COLUMNS);
    for (String name :
        List.of(
            "Idle",
            "Inferring",
            "AwaitingActions",
            "Perform",
            "TakeNext",
            "DeliverOutcome",
            "AfterTurn",
            "RecordTurn",
            "HandedOver",
            "Finished",
            "TurnEnded",
            "Deliver",
            "Work",
            "Began",
            "Stopped",
            "ReasonGiven",
            "WhoHears",
            "CallRecipient")) {
      assertThat(rows).as(name).noneMatch(row -> holds(row.bytes(), name));
    }
  }
}
