<p align="center">
  <img src="brand/mascot/nessy-mascot-512.png" alt="Nessy mascot" width="320">
</p>

# Nessy

[![CI](https://github.com/jwcarman/nessy/actions/workflows/maven.yml/badge.svg)](https://github.com/jwcarman/nessy/actions/workflows/maven.yml)
[![Maven Central](https://img.shields.io/maven-central/v/org.jwcarman.nessy/nessy-engine)](https://central.sonatype.com/namespace/org.jwcarman.nessy)
[![Javadoc](https://javadoc.io/badge2/org.jwcarman.nessy/nessy-api/javadoc.svg)](https://javadoc.io/doc/org.jwcarman.nessy/nessy-api)
[![Docs](https://img.shields.io/badge/docs-jwcarman.org%2Fnessy-blue)](https://jwcarman.org/nessy/)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://opensource.org/licenses/Apache-2.0)
[![Java](https://img.shields.io/badge/dynamic/xml?url=https://raw.githubusercontent.com/jwcarman/nessy/main/pom.xml&query=//*[local-name()='maven.compiler.release']/text()&label=Java&color=orange)](https://openjdk.org/)

[![Maintainability Rating](https://sonarcloud.io/api/project_badges/measure?project=jwcarman_nessy&metric=sqale_rating)](https://sonarcloud.io/summary/new_code?id=jwcarman_nessy)
[![Reliability Rating](https://sonarcloud.io/api/project_badges/measure?project=jwcarman_nessy&metric=reliability_rating)](https://sonarcloud.io/summary/new_code?id=jwcarman_nessy)
[![Security Rating](https://sonarcloud.io/api/project_badges/measure?project=jwcarman_nessy&metric=security_rating)](https://sonarcloud.io/summary/new_code?id=jwcarman_nessy)
[![Vulnerabilities](https://sonarcloud.io/api/project_badges/measure?project=jwcarman_nessy&metric=vulnerabilities)](https://sonarcloud.io/summary/new_code?id=jwcarman_nessy)
[![Quality Gate Status](https://sonarcloud.io/api/project_badges/measure?project=jwcarman_nessy&metric=alert_status)](https://sonarcloud.io/summary/new_code?id=jwcarman_nessy)
[![Coverage](https://sonarcloud.io/api/project_badges/measure?project=jwcarman_nessy&metric=coverage)](https://sonarcloud.io/summary/new_code?id=jwcarman_nessy)

An agent harness framework for Java.

> **This branch is the next generation of Nessy, and it is not finished.** Nothing on it is released.
> The [documentation site](https://jwcarman.org/nessy/) describes the released version, which is on
> `main`.

An agent type is a harness. It has instructions, a model, tools, and one Postgres database that
holds its agents. [Varve](https://github.com/jwcarman/varve) talks to the models.
[Pawl](https://github.com/jwcarman/pawl) runs the work and takes it up again after a restart.

## An agent

```java
public class OrderTools {

  @ToolMethod("Looks up the status of an order")
  public String orderStatus(@Schema(description = "The order number") String order) {
    return "Order " + order + " has shipped";
  }
}
```

```java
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
```

`tell` saves the input and returns. The agent takes its turn on the factory's threads. What was said
is read back with `factory.turns(new AgentType("support"), customer)`.

- `dataSource` is Postgres. Nessy and Pawl name their table changelogs in
  `META-INF/migratory.properties`. In Spring Boot, migratory runs them at startup. Elsewhere, run
  them yourself.
- No work starts before `factory.start()`. Close the factory to stop it.
- `tell` joins your transaction if there is one. It must be read committed.
- The input is rendered when it is sent, and if that fails, `tell` throws and nothing is saved. Once
  it is accepted, an input that cannot be used ends its turn as failed.
- Each parameter of a `@ToolMethod` needs Swagger's `@Schema(description = ..)`, and the code needs
  compiling with `-parameters`, so that the model is told what to fill in.
- `AskOutcome` below is `org.jwcarman.nessy.harness.AskOutcome`.

## Told, asked, or a subagent

A **told** agent is the one above. Inputs wait in order. A `backlogPolicy(..)` can merge or drop the
ones that wait.

An **asked** agent gives every ask its own turn and its own outcome. The ask names a recipient, and
the harness's handler is told how it turned out.

```java
record Email(String address) {}

record Quote(String item, int cents) {}
```

```java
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
                case AskOutcome.Refused<Quote> _, AskOutcome.Failed<Quote> _ -> apologize(email);
              }
            })
        .build();

quotes.ask(AgentId.random(), "Ten blue widgets", new Email("pat@example.com"));
```

Leave out `answer(..)` for a plain text answer. Try your model first: some local servers stop
calling tools once they are given the shape of an answer.

A **subagent** is an agent that another agent uses as a tool. Make both with the same factory.

```java
record PriceQuestion(String item, int count) {}
```

```java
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
```

The parent's turn waits for the subagent's answer. Nothing is held while it waits.

## Who approves

Every tool names an approver. `Approver.allow()` lets each call run. An approver that defers leaves
the call waiting for a person. `describeAction` writes the line that the person reads.

```java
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
```

Nessy keeps what waits, so the approver saves nothing. Read it, and answer it later, from any server:

```java
for (ApprovalRequest request : factory.work().waitingApprovals()) {
  factory
      .replies()
      .approve(
          request.agentType(),
          request.agentId(),
          request.idempotencyKey(),
          ApprovalResult.approvedBy("pat")); // or ApprovalResult.denied("why")
}
```

An approval waits 10 days. Nessy does not check who answers, so guard the endpoint that does.

## Seeing it work

A turn listener hears what happens, on the builder or for every harness:

```java
.listener(
    TurnListener.of(
        l ->
            l.onToolCallRequested((agentId, event) -> log.info("calls {}", event.toolName()))
                .onTurnEnded((agentId, event) ->
                    log.info("done {}: {}", agentId, event.trajectory().rounds()))))
```

An event may be lost or told twice, so nothing should depend on one. For a page in a browser,
`nessy-narration-odyssey` puts the events on an [Odyssey](https://github.com/jwcarman/odyssey)
stream that any server can write and a browser can resume:

```java
AgentType type = new AgentType("support");

// on the builder
.listener(new OdysseyTurnListener(streams, type))

// in the page's endpoint
return streams.resume(type, agentId, lastEventId);
```

`streams` is `new AgentStreams(odyssey, ttl)`.

## Metrics and traces

Give your Micrometer `ObservationRegistry` to the factory, which hands it to Pawl and to the tools,
and to the provider that calls the model:

```java
HarnessFactory factory = HarnessFactory.of(dataSource, transactions).observations(registry);
InferenceProvider model =
    AnthropicProvider.of(config -> config.fromEnv().observations(registry));
```

The factory's goes before the first `harness(..)`. Nothing is reported without a registry. Every
turn that is over is reported with its times, its model and tool calls and how it ended, and every
approval a person was waited for with its answer. Register `NessyMetrics` and `NessyTracing` ahead
of Micrometer's own handlers to get them: see [Observability](docs/guides/observability.md), which
has Nessy's names. Varve's are in [its guide](https://jwcarman.org/varve/guides/observability/), and
Pawl's in [its own](https://jwcarman.org/pawl/guides/observability/).

## What each turn did

Every turn leaves a row in `nessy_agent_turn` with the path it took: the tools it called, round by
round, what each call came to, and how the turn ended. `nessy_known_trajectory` holds every path an
agent type has taken for a label, once. A task saves the row just after the turn ends, and there
is nothing to turn on. These are the turns of the last day that took a path their type had never taken for their
label:

```sql
SELECT agent_type, agent_id, turn_id, label, outcome, trajectory
  FROM nessy_agent_turn
 WHERE novel AND ended_at >= now() - INTERVAL '1 day'
 ORDER BY ended_at;
```

Paths are told apart by label too. A label says what kind of work an input is, and is the input's
class name unless the builder is told otherwise:

```java
.inputLabel(question -> question.count() > 100 ? "price:bulk" : "price:retail")
```

A label is one of a few values, never what the input says: it is saved in plain text.
[Trajectories](docs/concepts/trajectories.md) says more.

## Features

A feature gives a harness everything an optional module needs. Give it to one harness:

```java
.feature(NotebookTools.feature(new JdbcNotebook(dataSource, type, codecs)))
.feature(PlanTools.feature(new JdbcPlans(dataSource, type, codecs)))
.feature(SummarizedHistory.with(dataSource, transactions, model, options).feature())
```

`type` is the harness's `AgentType`, and `codecs` is a
[Codec](https://github.com/jwcarman/codec) `CodecFactory`, such as `JacksonCodecFactory`.

Or to every harness, before the first `harness(..)`:

```java
factory.feature(
    config -> config.ambient("today", (agentId, turn) -> LocalDate.now().toString()));
```

A feature is a `Customizer<HarnessConfig>`, so yours can add tools, listeners, and the rest.

## What the model is shown

Besides the instructions and the conversation, you can add named sections:

```java
.state("account", (agentId, turn) -> accounts.summary(agentId))
.memory("similar", (agentId, turn) -> search.closeTo(turn.input()))
.ambient("now", (agentId, turn) -> Instant.now().toString())
```

| | For | Read |
|---|---|---|
| `state` | how things stand | once, when a turn starts |
| `memory` | what is recalled because it bears on the input | once, when a turn starts |
| `ambient` | what merely happens to be so | before every model call |

The history is capped at 100,000 input tokens unless `history(..)` says otherwise. `nessy-summaries`
summarizes the turns that fall out. The whole history stays stored. An agent can also keep typed
facts, with `facts(..)`: tools establish them, and the model and the approvers read them.

## Encryption

`encryption(..)` encrypts what is saved about a harness's agents. With `EnvelopeCodec` from
`org.jwcarman.codec:codec-crypto`, and a `DataKeyProvider` of your own:

```java
BoundCodecFactory<Saved, byte[]> encryption =
    EnvelopeCodec.builder(keys).buildBoundFactory(Saved::toBytes);

factory.feature(config -> config.encryption(encryption)); // every harness

// or on one harness's builder
.encryption(encryption)
```

It does not reach everything:

- A notebook's or a plan's own store takes a `CodecFactory`. Give it one that encrypts.
- Odyssey's streams are saved by Substrate. Add `substrate-crypto` and set its
  `substrate.crypto.shared-key` property. It has its own key.
- Ids, agent types, tool names, counts and labels stay readable. The two tables of paths are not
  encrypted.
- A hash of each piece of plain content is saved beside it. Somebody who can read the database can
  use it to confirm a guess of the content.

## Outcomes

What an application that asks must know:

- A handler may be called more than once for one outcome. `Delivery.key()` is the same each time, so
  use it to spot a repeat:

  ```java
  .deliver(
      Email.class,
      (email, outcome, delivery) -> outbox.sendOnce(delivery.key(), email, outcome))
  ```

- Outcomes can arrive out of order. One that is being tried again does not hold up the next.
- A handler that throws is called again. It has 10 minutes. It is given up on after 100,000 tries or
  a year, which is logged as an error, and the recipient is kept.
- A recipient is a record, or a sealed interface of records. It is saved with the input as plain
  JSON unless you encrypt. Put an address or an id in it, never a password or a token.

## Examples and modules

- [`chat-web`](nessy-examples/chat-web/README.md): a chat page on a told agent, with approvals, a
  notebook, a plan, summaries and a resumable stream. Its README says which model it expects.

  ```bash
  ./mvnw -q -pl :nessy-example-chat-web -am install -DskipTests
  ./mvnw -q -pl :nessy-example-chat-web spring-boot:run
  ```

- [`policy`](nessy-examples/policy/README.md): an approver that asks Open Policy Agent. It needs
  Docker and no model.

To use this branch, build it with Java 25 (`./mvnw install -DskipTests`), then depend on
`org.jwcarman.nessy:nessy-harness:0.9.0-SNAPSHOT` and one Varve provider, such as
`org.jwcarman.varve:varve-anthropic:0.3.0`.

| Module | What it is for |
|---|---|
| `nessy-harness` | the harness: tell, ask, subagents, approvals, facts, listeners |
| `nessy-summaries` | summaries of long conversations |
| `nessy-test` | testing agents: a scripted model, and an agent to wait for |
| `nessy-memory-notebook` | notes an agent keeps and recalls |
| `nessy-planning` | a plan an agent writes and works through |
| `nessy-narration-odyssey` | turn events as resumable streams, for a browser |
| `nessy-api` | the shared types, such as `AgentId`, `Approver` and `BacklogPolicy` |
| `nessy-core`, `nessy-backend-spi` | the agent's state machine and what it records |
| `nessy-approval-risk`, `nessy-approval-policy`, `nessy-approval-policy-opa` | approvers: by risk, by policy, by Open Policy Agent |
| `nessy-prompt`, `nessy-prompt-spring`, `nessy-prompt-mustache` | prompts as templates |
| `nessy-embedding-spi`, `-openai`, `-gemini`, `-bedrock`, `-voyage` | text into vectors |
| `nessy-inference-spi`, `nessy-tool-mcp` | the released engine's model and MCP tool types; `nessy-harness` does not take them |
| `nessy-bom` | versions |

For the tools of an MCP server, use Varve's `varve-tool-mcp` with
`.toolSource(McpToolSource.of(client), approver)`.

[ROADMAP.md](ROADMAP.md) says where Nessy is headed.

## Contributing

Contributions are welcome. See [CONTRIBUTING.md](CONTRIBUTING.md) for how to
get started, and [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md) for the standards
we hold this project to. Please report security issues per
[SECURITY.md](SECURITY.md) rather than filing a public issue.

## License

Nessy is licensed under the [Apache License 2.0](LICENSE).

## The name

> **What's in a name?** Look at the middle of the word *har****ness***: the
> name was hiding inside the thing the whole time. And once your agent
> framework is named Nessy, the mascot picks itself: a certain famously
> elusive resident of Loch Ness, here wearing (what else?) a harness. Like
> her namesake, she's mostly calm water on the surface with a great deal
> going on underneath.
