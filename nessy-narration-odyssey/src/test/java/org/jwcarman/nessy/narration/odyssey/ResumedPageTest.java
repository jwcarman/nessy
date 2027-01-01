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
package org.jwcarman.nessy.narration.odyssey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.zaxxer.hikari.HikariDataSource;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.jackson.JacksonCodecFactory;
import org.jwcarman.mimeo.Mimeo;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Narrated;
import org.jwcarman.nessy.api.Narration;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.core.StoryEvents;
import org.jwcarman.nessy.harness.HarnessFactory;
import org.jwcarman.nessy.harness.TellHarness;
import org.jwcarman.odyssey.autoconfigure.OdysseyProperties;
import org.jwcarman.odyssey.autoconfigure.SseProperties;
import org.jwcarman.odyssey.core.TtlPolicy;
import org.jwcarman.odyssey.engine.DefaultOdyssey;
import org.jwcarman.substrate.core.journal.DefaultJournalFactory;
import org.jwcarman.substrate.core.journal.JournalLimits;
import org.jwcarman.substrate.core.lifecycle.ShutdownCoordinator;
import org.jwcarman.substrate.core.memory.journal.InMemoryJournalSpi;
import org.jwcarman.substrate.core.memory.notifier.InMemoryNotifier;
import org.jwcarman.substrate.core.notifier.DefaultNotifier;
import org.jwcarman.substrate.core.transform.PayloadTransformer;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceNarrator;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.Schema;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Usage;
import org.jwcarman.varve.tool.Tool;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

/** A page that was closed during a turn picks its stream up and can put the story in order. */
@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class ResumedPageTest {

  private static final Duration LIMIT = Duration.ofSeconds(20);
  private static final Duration AN_HOUR = Duration.ofHours(1);
  private static final TtlPolicy TTL = new TtlPolicy(AN_HOUR, AN_HOUR, AN_HOUR);

  /** One Server-Sent Event as the page received it. */
  private record Frame(String id, String name, String data) {}

  @RestController
  static class Events {
    private final AgentStreams streams;
    private final AgentType type;
    private final AgentId agent;

    Events(AgentStreams streams, AgentType type, AgentId agent) {
      this.streams = streams;
      this.type = type;
      this.agent = agent;
    }

    @GetMapping("/events")
    SseEmitter events(@RequestHeader(name = "Last-Event-ID", required = false) String lastEventId) {
      return streams.resume(type, agent, lastEventId);
    }
  }

  /** Asks for a tool, then answers. It holds its first answer until it is let go. */
  private static final class HeldModel implements InferenceProvider {
    final CountDownLatch release = new CountDownLatch(1);
    private final AtomicBoolean asked = new AtomicBoolean();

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
      if (asked.compareAndSet(false, true)) {
        try {
          release.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException("interrupted while held", e);
        }
        return new InferenceResult.ToolCalls(
            List.of(new Block.ToolCall("a", "pay", "{}")), Usage.unreported("script"));
      }
      return new InferenceResult.Answer(
          List.of(new Block.Text("done")), Usage.unreported("script"));
    }

    @Override
    public InferenceResult infer(
        InferenceContext context, InferenceOptions options, InferenceNarrator narrator) {
      InferenceResult result = infer(context, options);
      if (result instanceof InferenceResult.Answer) {
        narrator.text("do");
        narrator.text("ne");
      }
      return result;
    }
  }

  private static final class Pay implements Tool {
    @Override
    public ToolDescriptor descriptor() {
      return new ToolDescriptor("pay", "Pays", new Schema("{\"type\":\"object\"}"));
    }

    @Override
    public ToolResult call(Block.ToolCall call) {
      return ToolResult.of(call, "paid");
    }
  }

  private final JsonMapper mapper = JsonMapper.builder().build();
  private final AgentType type = new AgentType("resumed-" + UUID.randomUUID());
  private final AgentId agent = AgentId.random();
  private final HeldModel model = new HeldModel();
  private final HikariDataSource database = connect();
  private final ShutdownCoordinator shutdown = new ShutdownCoordinator();
  private final AgentStreams streams = new AgentStreams(odyssey(), TTL);
  private final HarnessFactory factory =
      HarnessFactory.of(database, new DataSourceTransactionManager(database));
  private final MockMvc mvc =
      MockMvcBuilders.standaloneSetup(new Events(streams, type, agent)).build();

  private static HikariDataSource connect() {
    var fresh = Mimeo.newDatabase();
    var source = new HikariDataSource();
    source.setJdbcUrl(fresh.url());
    source.setUsername(fresh.username());
    source.setPassword(fresh.password());
    return source;
  }

  private DefaultOdyssey odyssey() {
    var codecs = new JacksonCodecFactory(mapper);
    var journals =
        new DefaultJournalFactory(
            new InMemoryJournalSpi(100),
            codecs,
            PayloadTransformer.IDENTITY,
            new DefaultNotifier(new InMemoryNotifier(), codecs),
            JournalLimits.defaults(),
            shutdown);
    return new DefaultOdyssey(
        journals,
        mapper,
        new OdysseyProperties(TTL, new SseProperties(Duration.ZERO, Duration.ofSeconds(30))));
  }

  @AfterEach
  void close() {
    model.release.countDown();
    factory.close();
    shutdown.stop();
    database.close();
  }

  private MvcResult open(String lastEventId) throws Exception {
    MockHttpServletRequestBuilder request = get("/events");
    if (lastEventId != null) {
      request.header("Last-Event-ID", lastEventId);
    }
    return mvc.perform(request).andReturn();
  }

  /** The events the page has received in full, leaving out comments and a half-written one. */
  private static List<Frame> frames(MvcResult page) {
    String body;
    try {
      body = page.getResponse().getContentAsString(StandardCharsets.UTF_8);
    } catch (UnsupportedEncodingException e) {
      throw new IllegalStateException(e);
    }
    int complete = body.lastIndexOf("\n\n");
    if (complete < 0) {
      return List.of();
    }
    return Arrays.stream(body.substring(0, complete).split("\n\n"))
        .filter(block -> block.startsWith("id:"))
        .map(block -> new Frame(field(block, "id"), field(block, "event"), field(block, "data")))
        .toList();
  }

  private static String field(String block, String name) {
    return block
        .lines()
        .filter(line -> line.startsWith(name + ":"))
        .map(line -> line.substring(name.length() + 1))
        .findFirst()
        .orElseThrow();
  }

  private List<Narrated> story(List<Frame> frames) {
    return frames.stream()
        .map(frame -> mapper.readValue(frame.data(), Narrated.class))
        .filter(narrated -> narrated.position().isPresent())
        .sorted(Comparator.comparing(narrated -> narrated.position().orElseThrow().seq()))
        .toList();
  }

  /** The agent's history as the database holds it. */
  private List<Narrated> saved() {
    return JdbcClient.create(database)
        .sql(
            "SELECT at, convert_from(body, 'UTF8') AS body FROM pawl_event"
                + " WHERE instance_id = ? ORDER BY seq")
        .param(agent.value().toString())
        .query((row, number) -> {
          AgentEvent event = mapper.readValue(row.getString("body"), AgentEvent.class);
          return Narrated.story(
              type,
              agent,
              StoryEvents.of(event),
              event.seq(),
              row.getObject("at", OffsetDateTime.class).toInstant());
        })
        .list();
  }

  @Test
  void a_page_that_resumes_gets_exactly_what_came_after_the_last_event_it_saw() throws Exception {
    factory.start();
    TellHarness<String> harness =
        factory.create(
            type,
            String.class,
            config ->
                config
                    .instructions("You pay bills.")
                    .inference(model, InferenceOptions.of("script"))
                    .tools(new Pay(), Approver.allow())
                    .listener(new OdysseyNarrator(streams)));
    MvcResult page = open(null);

    harness.tell(agent, "pay it");

    await()
        .atMost(LIMIT)
        .until(() -> frames(page).stream().anyMatch(frame -> frame.name().equals("turn-started")));
    List<Frame> seen = frames(page);
    String lastSeen = seen.getLast().id();

    model.release.countDown();
    await()
        .atMost(LIMIT)
        .until(() -> {
          List<Narrated> history = saved();
          return history.stream().anyMatch(one -> one.event() instanceof Narration.Answered)
              && story(frames(page)).size() == history.size();
        });
    MvcResult resumed = open(lastSeen);
    // Ends both connections once each has been sent all there is.
    streams.stream(type, agent).complete();
    page.getAsyncResult(LIMIT.toMillis());
    resumed.getAsyncResult(LIMIT.toMillis());

    List<String> all = frames(page).stream().map(Frame::id).toList();
    List<String> after = all.subList(all.indexOf(lastSeen) + 1, all.size());
    assertThat(after).isNotEmpty();
    assertThat(frames(resumed)).extracting(Frame::id).containsExactlyElementsOf(after);

    List<Narrated> history = saved();
    assertThat(story(Stream.concat(seen.stream(), frames(resumed).stream()).toList()))
        .containsExactlyElementsOf(history);
    assertThat(history)
        .extracting(narrated -> narrated.position().orElseThrow().seq().value())
        .containsExactlyElementsOf(LongStream.rangeClosed(1, history.size()).boxed().toList())
        .hasSize(5);
  }
}
