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
import static org.jwcarman.nessy.harness.Harnesses.QUICK;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.specular.TypeRef;
import org.jwcarman.substrate.BlockingSubscription;
import org.jwcarman.substrate.Subscriber;
import org.jwcarman.substrate.SubscriberConfig;
import org.jwcarman.substrate.Subscription;
import org.jwcarman.substrate.mailbox.Mailbox;
import org.jwcarman.substrate.mailbox.MailboxFactory;

/** Slots whose mailboxes fail for a moment. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class FailingMailboxTest {

  private final AtomicInteger deliveriesToFail = new AtomicInteger();
  private final AtomicInteger looksToFail = new AtomicInteger();
  private final Harnesses.Server server = Harnesses.server();
  private final HarnessFactory factory =
      HarnessFactory.of(
          Harnesses.dataSource(),
          Harnesses.transactions().getTransactionManager(),
          new Failing(server.mailboxes),
          QUICK);
  private final AskHarness<String, String> harness =
      factory.createAsk(
          Harnesses.freshType(),
          String.class,
          String.class,
          config ->
              config
                  .instructions("You answer.")
                  .inference(new ScriptedModel(_ -> Samples.answer("fine")), OPTIONS));

  @BeforeEach
  void start() {
    factory.start();
  }

  @AfterEach
  void close() {
    factory.close();
    server.close();
  }

  @Test
  void a_delivery_that_fails_is_made_again() throws InterruptedException {
    deliveriesToFail.set(1);

    var outcome = harness.ask(AgentId.random(), "well?").await(LIMIT);

    assertThat(deliveriesToFail).hasNegativeValue();
    assertThat(outcome)
        .get()
        .isInstanceOfSatisfying(
            AskOutcome.Answered.class, it -> assertThat(it.value()).isEqualTo("fine"));
  }

  @Test
  void a_listener_that_cannot_look_looks_again() {
    looksToFail.set(2);
    List<AskOutcome<String>> heard = new CopyOnWriteArrayList<>();

    harness.ask(AgentId.random(), "well?").whenAnswered(heard::add);
    await().atMost(LIMIT).until(() -> !heard.isEmpty());

    assertThat(looksToFail).hasNegativeValue();
    assertThat(heard).hasSize(1);
    assertThat(heard.getFirst()).isInstanceOf(AskOutcome.Answered.class);
  }

  /** Mailboxes of which the next few deliveries, or looks, fail. */
  private final class Failing implements MailboxFactory {

    private final MailboxFactory real;

    Failing(MailboxFactory real) {
      this.real = real;
    }

    @Override
    public <T> Mailbox<T> create(String name, Class<T> type, Duration ttl) {
      return real.create(name, type, ttl);
    }

    @Override
    public <T> Mailbox<T> create(String name, TypeRef<T> type, Duration ttl) {
      return real.create(name, type, ttl);
    }

    @Override
    public <T> Mailbox<T> connect(String name, Class<T> type) {
      return new FailingMailbox<>(real.connect(name, type));
    }

    @Override
    public <T> Mailbox<T> connect(String name, TypeRef<T> type) {
      return new FailingMailbox<>(real.connect(name, type));
    }
  }

  private final class FailingMailbox<T> implements Mailbox<T> {

    private final Mailbox<T> real;

    FailingMailbox(Mailbox<T> real) {
      this.real = real;
    }

    private static void failWhile(AtomicInteger left) {
      if (left.getAndDecrement() > 0) {
        throw new IllegalStateException("the mailboxes are away");
      }
    }

    @Override
    public void deliver(T value) {
      failWhile(deliveriesToFail);
      real.deliver(value);
    }

    @Override
    public void delete() {
      real.delete();
    }

    @Override
    public BlockingSubscription<T> subscribe() {
      failWhile(looksToFail);
      return real.subscribe();
    }

    @Override
    public Subscription subscribe(Subscriber<T> subscriber) {
      return real.subscribe(subscriber);
    }

    @Override
    public Subscription subscribeWith(Consumer<SubscriberConfig<T>> customizer) {
      return real.subscribeWith(customizer);
    }

    @Override
    public String key() {
      return real.key();
    }
  }
}
