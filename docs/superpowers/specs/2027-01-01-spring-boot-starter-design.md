# The Spring Boot starter

Status: approved by James, 2027-01-01, `close(Duration)` included. For the `next-generation` branch.
Nothing is built.

## What it is for

A Spring Boot application should get a working agent from one dependency, a few properties and one bean
for each kind of agent. Today the new harness has no Spring support, so an application would have to
put together the database, the mailboxes, the providers and the shutdown itself.

```yaml
spring.datasource.url: jdbc:postgresql://localhost:5432/app
anthropic.api-key: ${ANTHROPIC_API_KEY}
nessy.provider: anthropic
nessy.model: claude-opus-5-6
```

```java
@Bean
TellHarness<String> triage(HarnessFactory agents, TicketTools tickets) {
  return agents.create(new AgentType("triage"), String.class, config -> config
      .instructions("You triage support tickets.")
      .tools(AnnotatedTools.of(tickets), Approver.allow()));
}

@Bean
AskHarness<PriceQuestion, Quote> quotes(HarnessFactory agents) {
  return agents.createAsk(new AgentType("quotes"), PriceQuestion.class, Quote.class,
      config -> config.instructions("You quote prices."));
}
```

**Goals**

- Tell and ask both work with no wiring beyond the above.
- An application can replace any bean the starter makes.
- Stopping the application takes a bounded time and loses nothing that was saved.

**Not goals**

- Agents described in properties. An agent is always a bean written in Java.
- Anything the harness itself cannot do yet.

## Approaches

| | What it means | Verdict |
|---|---|---|
| **A. The starter makes the factory, the application makes the agents** | as above | **chosen**, by James, 2027-01-01 |
| B. The same, with no default model and no settings for every harness | smaller, and each agent names its model in code | turned down: a change of model would be a change of code |
| C. Agents from properties or annotations | less Java for the simplest agent | never offered: types, tools and approvers belong in code |

## New on the API surface

James has said yes to all three.

1. **Settings for every harness.** `HarnessFactory.of(..)` gains an overload of each public form, with a
   last parameter `List<Customizer<HarnessConfig<?, ?>>> everyHarness`.
2. **A default model:** `nessy.provider` and `nessy.model`.
3. **`HarnessFactory.close(Duration limit)`**: stops within a time the caller chooses. See "Stopping".

There is no new public type in the harness. The starter's own classes are its auto-configuration and
`NessyProperties`.

## Modules

| Module | Holds |
|---|---|
| `nessy-spring-boot/autoconfigure`, artifact `nessy-spring-boot-autoconfigure` | the code |
| `nessy-spring-boot/starter`, artifact `nessy-spring-boot-starter` | dependencies only |

The names and folders are those of the released version. The starter brings:

- `nessy-spring-boot-autoconfigure` and `nessy-harness`
- `varve-spring-boot-starter`, which makes the providers. The application adds the Varve module of its
  vendor, such as `varve-anthropic`.
- `varve-tool-annotation`, for `AnnotatedTools`
- `substrate-core`, `substrate-postgresql` and codec's Jackson support with its auto-configuration, which
  together make the `MailboxFactory`
- `migratory-spring-boot-starter`, `spring-boot-starter-jdbc` and the Postgres driver

It does **not** bring `nessy-summaries`, the notebook, planning or Odyssey.

Both modules go in the BOM. Like the harness, they stay out of publishing until Substrate 0.13.0 is
released.

## The beans

| Bean | Made when | Notes |
|---|---|---|
| `HarnessFactory` | there is one `DataSource` and one `PlatformTransactionManager`, and no `HarnessFactory` bean | given the `MailboxFactory` if there is exactly one, and can then make agents that are asked |
| `Replies` | there is no `Replies` bean | from the `HarnessFactory` bean, whoever made it |

- The tables are made before the factory: it depends on database initialization, which is how migratory
  runs. An application that makes them itself sets `migratory.enabled=false`.
- With no database there is no factory, and an agent bean fails with Spring's usual message about a
  missing bean.
- `spring.main.lazy-initialization=true` leaves `HarnessFactory`, `TellHarness` and `AskHarness` beans
  out. A lazy agent would leave its saved work undone until somebody used it.

### Mailboxes keep answers long enough

Substrate lets a mailbox live 30 minutes unless told otherwise. An agent keeps answers for 14 days, so as
things stand every `createAsk` would fail. The starter makes 30 days the default for
`substrate.mailbox.max-ttl`. What the application sets in `application.yml`, the environment or on the
command line wins over the starter's, and the starter's wins over Substrate's. (A setting in an
application's own `@PropertySource` loses to Substrate's today, and that stays so.) If an agent wants more, `createAsk` fails with the message it has today, which names the
property.

The answers have to be in the database the agents use, or a question could be saved without the place for
its answer. The starter's mailboxes are. An application that brings another `MailboxFactory` takes that on.

## The default model

| Set | Result |
|---|---|
| both | every agent that does not call `inference(..)` uses that provider with `InferenceOptions.of(model)` |
| neither | each agent names its own, or fails as it does today |
| one of them | the application does not start, and the message names both properties |

- Blank counts as not set.
- `nessy.provider` is the name of an `InferenceProvider` bean. Varve names each by its id, and an
  application's own bean works the same way, which is how a test puts in a scripted model.
- If no bean has the name, the application does not start, and the message lists the names there are.
- No other model setting is a property. An application that wants an output limit everywhere gives
  settings for every harness.

## Settings for every harness

```java
@Bean
Customizer<HarnessConfig<?, ?>> house() {
  return config -> config.turnPolicy(TurnPolicy.calls(10, 12));
}
```

Applied to each agent in this order, in which a later one wins:

1. the default model
2. every `Customizer<HarnessConfig<?, ?>>` bean, in Spring's order
3. the agent's own

What is added rather than set (tools, enrichers, listeners) adds up. Two settings need a rule of their own,
because the harness refuses them today:

- **History.** Setting it twice is refused. An agent's own history now replaces one given for every harness,
  together with its summaries. Setting it twice inside one agent's customizer, or twice among the
  settings for every harness, is still refused.
- **`keepAnswersFor`.** A told agent refuses it. Given for every harness, it applies to the asked agents
  and the told ones pass over it. A told agent that sets it itself is still refused.

Only beans declared as exactly `Customizer<HarnessConfig<?, ?>>` are used. Spring would also hand over a
`Customizer<HarnessConfig<String, Void>>`, which is meant for one kind of agent and would fail in another,
so the starter leaves those out.

A bean of this kind cannot use an agent bean, for instance to make it a subagent of all the others:
the agents need the factory and the factory needs this bean.

### Listeners

Every `NarrationListener` bean hears every agent, in Spring's order. One that should hear a single
agent is given to that agent with `listener(..)` and is not made a bean. For the reason above, a listener
bean cannot use an agent bean either.

### An application with its own factory

The default model, these customizers and the listeners all go in when the factory is made. So an
application that makes its own `HarnessFactory` gets none of them, and gives its factory what it wants. If
any of them is there and unused, the starter logs one warning that names them.

### Odyssey

This is enough for Odyssey: an application that has an `OdysseyNarrator` bean gets its stream with nothing
more. What is left for later is making that bean for it.

## Starting

An agent starts as soon as its bean is made, and takes up saved work at once. That may be before the web
server is up and before the rest of the application is ready. Everything an agent uses is given to its bean,
so it is there. The guide says that a tool must not reach for a bean in any other way.

## Stopping

As things stand, stopping goes wrong in three ways:

- `HarnessFactory.close()` closes one harness after another, each for up to 10 minutes, and those not yet
  reached go on taking work.
- Spring sees that each agent bean can be closed and closes it itself, one by one.
- Spring may close something a tool uses while an agent is still working.

### In the harness

```java
/** Stops within the limit. What has not ended by then is left behind. */
public void close(Duration limit)
```

- It begins to close every harness at once, rather than in turn. Each stops taking new work within a
  moment. Pawl has no call that only stops taking work, so a step may still be taken in that moment,
  which is harmless, and Pawl does not have to change.
- Within a harness the order stays as it is: first the agents' own work, then the work after turns, so that
  a turn that ends within the limit can still be summarized. At the limit, whatever has not been
  told to stop is told, the work after turns included, so that nothing goes on taking work.
- Listening for subagents must not hold this up. Today it is waited for, with no limit, before the
  agents are told to stop.
- Those waiting for an answer are let go last, as today.
- It waits for what is running, in all of them together, until everything has ended or the limit is up.
  The limit covers the whole call, work after turns included.
- What is still running at the limit is not interrupted for that reason. Pawl still interrupts an attempt
  that is out of its own time, and listeners are still interrupted, as today. It runs on virtual threads, so it
  does not keep the process alive. If the process does live on, what it then comes to is saved if the
  database is still there.
- It logs a warning that says how many harnesses were still at work.
- Zero is allowed: tell everything to stop and do not wait. A negative limit is an `IllegalArgumentException`.
- `close()` still waits for as long as it takes, and now closes the harnesses together too. Either form
  called again after `close(limit)` has returned does nothing and returns at once.
- The harnesses it makes are no longer `AutoCloseable` and have no public `close` or `shutdown`, which are
  the names Spring looks for. Only the factory stops them. Neither interface ever offered it.

### In the starter

- When the application stops, the starter calls `close(limit)` before Spring destroys any bean, and after
  the web server has stopped taking requests.
- The limit is `spring.lifecycle.timeout-per-shutdown-phase`, the time Spring already gives a web
  server to finish. It is 30 seconds unless set. There is no property of our own.
- If the application fails while starting, agents already at work are stopped within the same limit and
  before the first bean is destroyed. Spring does not use its lifecycle for this when it is a bean that
  failed, so it takes a second way in.
- It does not take part when Spring pauses and resumes a context, as Spring's test support does, because a
  closed factory cannot be opened again. Checkpoint and restore (CRaC) is not supported.
- A `HarnessFactory` the application made itself is stopped the same way, and Spring's own closing of it
  then finds nothing to do.

**The whole stop can take longer than the limit.** The web server has its own 30 seconds first, and then
the agents have theirs. In the worst case that is a little over a minute, and Kubernetes kills a process after
30 seconds unless told otherwise. The guide says to fit the two together. A kill costs what is described
below and no more.

**A web request that is waiting for an answer is let go at once**, before the web server finishes its
requests, because Substrate ends all waiting first. The caller gets an error. The question is saved and
its answer can be fetched later by its id.

### What a cut-off costs

Nothing saved is lost, but it is not free. This is the same as when the process is killed:

- The step that was cut off is taken up again only when its attempt is out of time, **about 10 minutes
  later** for a model call. Other agents carry on at once.
- The model call is made again and paid for again.
- A tool that runs once is not run again. The model is told that what came of it is not known.

The guide says so, and that an application with long model calls may want a longer limit.

## Left out, and why

| | |
|---|---|
| Odyssey's streams | next, since a chat page needs them. A bean written by hand works already. |
| Summaries | work, and are set up in the agent's own code |
| Notebook, planning | not connected to the new harness yet |
| Traces and metrics, encryption | the harness has no place for them yet |
| A page of open approvals | the harness cannot list them yet |

## How it is proved

All against real Postgres, with a scripted model and no network, as the harness's tests are.

**In the harness**

- Settings for every harness come before the agent's own, which win. Added ones add up.
- The two rules for history and the one for `keepAnswersFor`, both ways.
- `close(limit)` with a model call that never returns comes back within the limit. So does a second
  call, and `close()` after it.
- With two harnesses at work, the wait is that of the slower one and not the sum. After `close(limit)`
  has returned, and a moment for it to be seen, neither takes new work, nor does the work after turns.
- A subagent listener that hangs does not use up more than the limit.

**In the auto-configuration**

- Each row of the two tables above: the beans, and the default model.
- An application's own `HarnessFactory`, `Replies` and `substrate.mailbox.max-ttl` win.
- `createAsk` works with nothing set about mailboxes.
- A customizer bean and a listener bean reach every agent, and the order of customizers holds. A
  customizer bean for one kind of agent reaches none by itself.
- An application with its own factory and a customizer bean is warned.
- A context that is paused and resumed still has working agents.
- Stopping the context during a model call that never returns ends within the limit, and no bean a tool
  uses is destroyed before the agents have stopped or the limit is up.
- A start that fails after an agent has begun also ends within the limit.
- Agents start under lazy initialization.
- Every property has its entry in the configuration metadata, by the same kind of test as in Clew.

**An example application**, `nessy-examples/support-desk`: one agent that is told, with a tool that needs
approval, and one that is asked, on the starter alone. Its test runs the application, lets the told agent
reach the approval, stops the application, starts it again on the same database, approves through `Replies`
and sees the turn finish. It also asks a question and reads the answer. A person can run it with a key and a
Compose file for Postgres.

## Docs

A README for the starter, and one for the example. The guides in `docs/` still describe the released version
and are rewritten in a piece of work of their own.

## Left to the builder

- How the 30-day default is put between the application's settings and Substrate's.
- The exact lifecycle phase, so long as it is after the web server and before any bean is destroyed.
- The wording of messages, so long as they name what this spec says they name.
- What the example's agents talk about.
