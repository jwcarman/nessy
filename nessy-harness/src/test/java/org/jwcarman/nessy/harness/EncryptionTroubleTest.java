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

import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import javax.crypto.KeyGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.BoundCodecFactory;
import org.jwcarman.codec.Codec;
import org.jwcarman.codec.crypto.EnvelopeCodec;
import org.jwcarman.codec.crypto.JceDataKeyProvider;
import org.jwcarman.codec.crypto.KeyAccessException;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.BacklogPolicy;
import org.jwcarman.nessy.api.tool.ApprovalResult;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolResult;
import org.springframework.jdbc.core.simple.JdbcClient;

/** What becomes of an agent when its key service fails, and of bytes that somebody moved. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class EncryptionTroubleTest {

  private static final BoundCodecFactory<Saved, byte[]> KEY = envelope();

  private final AgentType type = Harnesses.freshType();
  private final AgentId agent = AgentId.random();
  private final KeyService keys = new KeyService();
  private final Harnesses.Outcomes<String> heard = new Harnesses.Outcomes<>();
  private final List<Harnesses.Server> servers = new ArrayList<>();

  private static BoundCodecFactory<Saved, byte[]> envelope() {
    try {
      var generator = KeyGenerator.getInstance("AES");
      generator.init(256);
      var provider = new JceDataKeyProvider("test", Map.of("test", generator.generateKey()));
      return EnvelopeCodec.builder(provider).buildBoundFactory(Saved::toBytes);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A key service that can be down for some things, and that counts what it is asked to read. */
  private static final class KeyService implements BoundCodecFactory<Saved, byte[]> {

    final AtomicInteger refused = new AtomicInteger();
    final List<Saved> read = new CopyOnWriteArrayList<>();
    volatile Predicate<Saved> down = saved -> false;

    @Override
    public Codec<byte[]> create(Saved saved) {
      var real = KEY.create(saved);
      return new Codec<>() {
        @Override
        public byte[] encode(byte[] value) {
          reach(saved);
          return real.encode(value);
        }

        @Override
        public byte[] decode(byte[] bytes) {
          reach(saved);
          read.add(saved);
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

    void failForContent() {
      down = Saved.Content.class::isInstance;
    }

    /** Lets it fail for a while, and then brings it back. */
    void comeBackAfter(Duration outage) {
      await().atMost(LIMIT).until(() -> refused.get() > 0);
      await().pollDelay(outage).atMost(LIMIT).until(() -> true);
      down = saved -> false;
    }
  }

  @AfterEach
  void close() {
    servers.forEach(Harnesses.Server::close);
  }

  private Harnesses.Server server(Timing timing) {
    var server = Harnesses.server(timing);
    servers.add(server);
    return server;
  }

  private static String answerOf(AskOutcome<String> outcome) {
    assertThat(outcome).isInstanceOf(AskOutcome.Answered.class);
    return ((AskOutcome.Answered<String>) outcome).value();
  }

  @Test
  void a_model_call_is_still_made_when_the_key_service_was_down_for_some_seconds() {
    var model = new ScriptedModel(context -> Samples.answer("done"));
    var server = Harnesses.unstartedServer();
    servers.add(server);
    var harness =
        server
            .factory
            .harness(type.value())
            .input(String.class)
            .instructions("You answer.")
            .inference(model, OPTIONS)
            .encryption(keys)
            .deliver(Harnesses.Ref.class, heard)
            .build();
    var asked = Harnesses.ask(harness, agent, "one");
    keys.failForContent();
    server.factory.start();

    keys.comeBackAfter(Duration.ofSeconds(6));

    assertThat(answerOf(heard.of(asked))).isEqualTo("done");
  }

  /** Asks an agent whose only tool is this one, allowed by this approver. */
  private Harnesses.Ref askWithTool(Approver approver, AtomicInteger runs, Runnable whenRun) {
    var tool =
        Harnesses.tool(
            "pay",
            call -> {
              runs.incrementAndGet();
              whenRun.run();
              return ToolResult.of(call, "paid");
            });
    var model =
        new ScriptedModel(context -> {
          var exchanges = context.activeTurn().exchanges();
          return exchanges.isEmpty()
              ? Samples.calls(Harnesses.call("c", "pay"))
              : Samples.answer(exchanges.toString());
        });
    var harness =
        server(Harnesses.QUICK)
            .factory
            .harness(type.value())
            .input(String.class)
            .instructions("You pay.")
            .inference(model, OPTIONS)
            .tool(tool, approver)
            .encryption(keys)
            .deliver(Harnesses.Ref.class, heard)
            .build();
    return Harnesses.ask(harness, agent, "one");
  }

  @Test
  void a_tool_that_could_not_be_reached_for_want_of_a_key_is_run_once_there_is_one() {
    var runs = new AtomicInteger();
    var asked =
        askWithTool(
            request -> {
              keys.failForContent();
              return Awaited.ready(ApprovalResult.approved());
            },
            runs,
            () -> {});

    keys.comeBackAfter(Duration.ofMillis(500));

    assertThat(answerOf(heard.of(asked))).contains("paid");
    assertThat(runs).hasValue(1);
  }

  @Test
  void what_a_tool_returned_is_kept_when_the_key_service_is_down_for_a_moment() {
    var runs = new AtomicInteger();
    var asked = askWithTool(Approver.allow(), runs, keys::failForContent);

    keys.comeBackAfter(Duration.ofMillis(500));

    assertThat(answerOf(heard.of(asked))).contains("paid");
    assertThat(runs).hasValue(1);
  }

  @Test
  void an_approval_whose_evidence_can_never_be_read_still_runs_out_of_time() {
    var waiting = new CountDownLatch(1);
    var model =
        new ScriptedModel(context ->
            context.activeTurn().exchanges().isEmpty()
                ? Samples.calls(Harnesses.call("c", "pay"))
                : Samples.answer("done"));
    var timing =
        new Timing(
            Duration.ofSeconds(2),
            Duration.ofSeconds(3),
            Harnesses.QUICK.retryPauses(),
            Harnesses.QUICK.pollEvery());
    var harness =
        server(timing)
            .factory
            .harness(type.value())
            .input(String.class)
            .instructions("You pay.")
            .inference(model, OPTIONS)
            .tool(
                Harnesses.echo("pay"),
                request -> {
                  waiting.countDown();
                  return Awaited.deferred();
                })
            .encryption(keys)
            .deliver(Harnesses.Ref.class, heard)
            .build();
    var asked = Harnesses.ask(harness, agent, "one");
    await().atMost(LIMIT).until(() -> waiting.getCount() == 0);
    JdbcClient.create(Harnesses.dataSource())
        .sql("UPDATE nessy_approval_task SET evidence = 'lost' WHERE agent_id = ?")
        .param(agent.value())
        .update();

    assertThat(answerOf(heard.of(asked))).isEqualTo("done");
  }

  @Test
  void a_recipient_moved_to_another_turn_with_the_id_of_its_input_is_refused() {
    var open = new AtomicBoolean();
    var tried = new AtomicInteger();
    var model =
        new ScriptedModel(context ->
            Samples.answer("for " + ((Block.Text) context.activeTurn().input().getFirst()).text()));
    var harness =
        server(Harnesses.QUICK)
            .factory
            .harness(type.value())
            .input(String.class)
            .instructions("You answer.")
            .inference(model, OPTIONS)
            .encryption(keys)
            .deliver(
                Harnesses.Ref.class,
                (Harnesses.Ref recipient, AskOutcome<String> outcome, Delivery delivery) -> {
                  if (!open.get()) {
                    tried.incrementAndGet();
                    throw new IllegalStateException("not yet");
                  }
                  heard.deliver(recipient, outcome, delivery);
                })
            .build();
    var one = Harnesses.ask(harness, agent, "one");
    var two = Harnesses.ask(harness, agent, "two");
    await().atMost(LIMIT).until(() -> tried.get() >= 2 && owed() == 2);

    var moved =
        JdbcClient.create(Harnesses.dataSource())
            .sql(
                """
                UPDATE nessy_owed AS mine SET input_id = other.input_id, recipient = other.recipient
                FROM nessy_owed AS other
                WHERE mine.agent_id = ? AND other.agent_id = mine.agent_id
                  AND other.turn <> mine.turn
                """)
            .param(agent.value())
            .update();
    open.set(true);

    assertThat(moved).isEqualTo(2);
    await()
        .during(Duration.ofSeconds(8))
        .atMost(LIMIT)
        .untilAsserted(() -> {
          assertThat(heard.to(one)).noneMatch(got -> got.outcome().toString().contains("two"));
          assertThat(heard.to(two)).noneMatch(got -> got.outcome().toString().contains("one"));
        });
  }

  private int owed() {
    return JdbcClient.create(Harnesses.dataSource())
        .sql("SELECT count(*) FROM nessy_owed WHERE agent_id = ?")
        .param(agent.value())
        .query(Integer.class)
        .single();
  }

  @Test
  void a_backlog_policy_has_each_waiting_input_decrypted_once() {
    var go = new CountDownLatch(1);
    var model =
        new ScriptedModel(context -> {
          await().atMost(LIMIT).until(() -> go.getCount() == 0);
          return Samples.answer("noted");
        });
    BacklogPolicy<String> writingAllBack =
        (waiting, arriving) -> {
          var next = new ArrayList<>(waiting.all());
          next.add(arriving);
          waiting.rewrite(next);
        };
    var harness =
        server(Harnesses.QUICK)
            .factory
            .harness(type.value())
            .input(String.class)
            .instructions("You take notes.")
            .inference(model, OPTIONS)
            .encryption(keys)
            .backlogPolicy(writingAllBack)
            .build();
    harness.tell(agent, "first");
    await().atMost(LIMIT).until(() -> model.shown.size() == 1);
    harness.tell(agent, "second");
    keys.read.clear();

    harness.tell(agent, "third");

    var inputs = keys.read.stream().filter(Saved.Input.class::isInstance).toList();
    go.countDown();
    assertThat(inputs).hasSize(1);
  }

  @Test
  void a_recipient_whose_kind_was_changed_is_delivered_to_nobody() {
    var open = new AtomicBoolean();
    var tried = new AtomicInteger();
    var harness =
        server(Harnesses.QUICK)
            .factory
            .harness(type.value())
            .input(String.class)
            .instructions("You answer.")
            .inference(new ScriptedModel(context -> Samples.answer("done")), OPTIONS)
            .encryption(keys)
            .deliver(
                Harnesses.Ref.class,
                (Harnesses.Ref recipient, AskOutcome<String> outcome, Delivery delivery) -> {
                  if (!open.get()) {
                    tried.incrementAndGet();
                    throw new IllegalStateException("not yet");
                  }
                  heard.deliver(recipient, outcome, delivery);
                })
            .build();
    Harnesses.ask(harness, agent, "one");
    await().atMost(LIMIT).until(() -> tried.get() > 0);

    JdbcClient.create(Harnesses.dataSource())
        .sql("UPDATE nessy_owed SET recipient_kind = 'call' WHERE agent_id = ?")
        .param(agent.value())
        .update();
    open.set(true);

    await().during(Duration.ofSeconds(5)).atMost(LIMIT).until(() -> heard.all.isEmpty());
    assertThat(owed()).isOne();
  }

  @Test
  void the_answer_to_one_call_of_a_subagent_is_not_given_to_another() {
    var asked = new AtomicInteger();
    var go = new CountDownLatch(1);
    var factory = server(Harnesses.QUICK).factory;
    var child =
        factory
            .harness(Harnesses.freshType().value())
            .input(Question.class, question -> List.of(new Block.Text(question.text())))
            .instructions("You answer.")
            .inference(
                new ScriptedModel(context -> {
                  asked.incrementAndGet();
                  await().atMost(LIMIT).until(() -> go.getCount() == 0);
                  return Samples.answer(
                      "to " + ((Block.Text) context.activeTurn().input().getFirst()).text());
                }),
                OPTIONS)
            .encryption(keys)
            .answer(String.class)
            .subagent("check", "Checks.")
            .build();
    var model =
        new ScriptedModel(context ->
            context.activeTurn().exchanges().isEmpty()
                ? Samples.calls(
                    new Block.ToolCall("a", "check", "{\"text\":\"first\"}"),
                    new Block.ToolCall("b", "check", "{\"text\":\"second\"}"))
                : Samples.answer(context.activeTurn().exchanges().getFirst().toString()));
    var parent =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You ask.")
            .inference(model, OPTIONS)
            .encryption(keys)
            .tool(child, Approver.allow())
            .deliver(Harnesses.Ref.class, heard)
            .build();
    Harnesses.ask(parent, agent, "one");
    await().atMost(LIMIT).until(() -> asked.get() == 2);

    var moved =
        JdbcClient.create(Harnesses.dataSource())
            .sql(
                """
                UPDATE nessy_subagent_call AS mine SET call_id = other.call_id, task_id = other.task_id
                FROM nessy_subagent_call AS other
                WHERE mine.agent_id = ? AND other.agent_id = mine.agent_id
                  AND other.call_id <> mine.call_id
                """)
            .param(agent.value())
            .update();
    go.countDown();

    assertThat(moved).isEqualTo(2);
    await()
        .during(Duration.ofSeconds(5))
        .atMost(LIMIT)
        .untilAsserted(() ->
            assertThat(heard.all)
                .noneMatch(got ->
                    got.outcome().toString().contains("callId=a, content=[Text[text=to second")));
  }

  record Question(String text) {}
}
