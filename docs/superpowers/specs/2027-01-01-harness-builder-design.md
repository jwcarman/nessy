# The harness builder, and where a turn's outcome goes

Status: approved by James, 2027-01-01. Built on the `next-generation` branch.

The Spring Boot starter's spec and plan are changed to match before any more of the starter is built. See "What this does to the starter".

## What it is for

Building a harness becomes a path with a few forks. The steps taken decide what comes out, and the
compiler keeps apart what does not belong together. One question decides the fork: **does this particular
input need an outcome of its own?**

- **No:** the agent is *told*. Inputs may be combined while they wait.
- **Yes:** the agent is *asked*, by the application or by another agent. Every ask names who hears how it
  turned out, gets a turn of its own, and is never combined with another.

Today an answer goes to a mailbox, where somebody has to look for it. The alert that it is there lives in one
server's memory, the answer expires after 14 days even if its question is still waiting, and every server
listens for every open subagent call. This replaces all of that with one saved delivery.

**Goals**

- Every ask that commits is delivered an outcome, whatever happens to the turn or the servers.
- What cannot work together cannot be written down.
- A simple agent never meets the parts it does not use.

**Not goals**

- More than one recipient for one ask.
- Branches of a history, or a commit for each turn.
- Cancelling an ask that waits, or refusing one because the agent is busy.

## What was settled first

James, 2027-01-01:

- An agent id is one history of inference. The model may change along it. Unrelated work has its own id.
- A turn is one input and everything the model has to react to because of it. It is never split: new input
  enters at a turn boundary, however long the turn takes.
- Delivery is not a step of the turn. The agent goes on to its next input while a delivery is still being
  tried. If the model should know whether something worked, it is a tool call, and otherwise it is delivery.
- The core's rules for a turn do not change.
- Pawl needs no change. Turns and deliveries are ordinary saved tasks on 0.4.0. No ask waits for its answer,
  so nothing has to run inline in the caller's thread.

## The path

```
harness(name)
  └ input(type, how it is shown)
      └ facts(type, ...)                     optional, rejoins the path
          └ instructions(text)
              └ tools and other settings     any number, any order
                  │
                  ├ build()                                         TellHarness<I>
                  ├ backlogPolicy(policy) ─ build()                 TellHarness<I>
                  ├ deliver(recipient type, handler) ─ build()      AskHarness<I, String, R>
                  └ answer(type)
                      ├ deliver(recipient type, handler) ─ build()  AskHarness<I, O, R>
                      └ subagent(name, description) ─ build()       Subagent
```

```java
TellHarness<Reading> monitor = factory.harness("monitor")
    .input(Reading.class, InputRenderer.text(Reading::summary))
    .instructions("You watch the sensors.")
    .tool(alert, askAPerson)
    .backlogPolicy(BacklogPolicy.replaceBy(Reading::sensor))
    .build();

Subagent pricing = factory.harness("pricing")
    .input(PriceQuestion.class, InputRenderer.text(PriceQuestion::text))
    .instructions("You work out prices.")
    .answer(Quote.class)
    .subagent("get_price", "Works out a price for an order")
    .build();

AskHarness<Claim, Decision, Recipient> claims = factory.harness("claims")
    .input(Claim.class, claim -> List.of(
        new Text(claim.description()),
        Media.of("image/jpeg", claim.photo())))
    .facts(ClaimFact.class, facts -> facts
        .fromInput((claim, context) -> context.establish(new ReasonGiven(claim.reason())))
        .shownAs(KnowledgeRenderer.eachFact(ClaimFact::sentence)))
    .instructions("You settle damage claims.")
    .tool(pricing, Approver.allow())
    .toolMethods(new Refunds(), askAPerson, tools -> tools
        .enricher((request, context) -> ...)
        .offerWhen((tool, context) -> context.knowledge().has(OrderConfirmed.class)))
    .answer(Decision.class)
    .deliver(Recipient.class, (recipient, outcome) -> ...)
    .build();

claims.ask(agentId, claim, new Email("pat@example.com"));
```

A sketch of these types, with agents like these, was compiled with Java 25, so the forks and the type
inference work as drawn. The combinations the forks
rule out did not compile.

### The steps

| Step | Rule |
|---|---|
| `harness(name)` | The name is the agent type, under which everything is saved. |
| `input(type)` | Shown to the model as `String.valueOf(input)`, as today. |
| `input(type, renderer)` | An `InputRenderer` gives text, pictures and documents in any mix. `InputRenderer.text(function)` is for one piece of text. It cannot be a second overload of `input`: Java cannot tell the two lambdas apart. |
| `facts(type, ...)` | Opens `fromInput` and `shownAs`, which do what `factsFromInput` and `knowledgeRenderer` do today. Offered only between the input and the instructions, since the settings after it are typed to the facts. |
| `instructions(text)` | Needed, and not blank. |
| `tool`, `toolSource`, `toolMethods` | What the agent can use. See Tools. |
| other settings | `inference`, `enricher`, `history` and `turnPolicy`, as they are today. `listener` takes a `TurnListener`: see Listening to a turn. `encryption` is new: see How things are saved. |
| `build()` | Makes and registers the harness. Nothing exists before it. Calling it twice fails, since the name is then taken. |

What the compiler cannot know is still checked by `build()`: a model is set here or for every harness, the
name is free, no two tools share a name, subagents included, no tool method wants
other facts than the agent has, and the model accepts its options.

`AskHarness` has no type for facts. Whoever asks has no reason to know of them.

Facts stay as they are: only input and a successful tool call establish them. An enricher reads them and
adds evidence to one approval request. Enrichers and `offerWhen` work without facts, and then find none.

### Tools

```java
.tool(lookup, Approver.allow())                            // one Tool of Varve's
.tool(pricing, Approver.allow())                           // a Subagent
.toolSource(McpToolSource.of(client), askAPerson)          // several
.toolMethods(new OrderTools(), Approver.allow())           // an object with @ToolMethod methods
```

Each has a second form with a `Customizer<ToolsConfig<F>>` last. The short form is a default method that
calls the other. A retry policy is given in those settings, and its own form goes. Without facts, `F` is
`Void`, and what the settings see of knowledge is empty.

`toolMethods` makes the tools of the object's `@ToolMethod` methods and fills in a `ToolContext` parameter
itself. `build()` compares what each method asks for with the agent's facts:

| The method takes | Facts of that type | Other facts, or none |
|---|---|---|
| no `ToolContext`, or `ToolContext<?>` | works | works |
| `ToolContext<ClaimFact>` | works | refused, naming the method and both types |

An object with no such method is refused too. The harness depends on `varve-tool-annotation`.

`ToolContexts` is no longer public. A plain `AnnotatedTools` still works as a tool source, with parameter
resolvers of the application's own if it has any. Its methods cannot take a `ToolContext`: Varve refuses to
make such a tool, since nothing fills the parameter in.

## Asking

```java
public interface AskHarness<I, O, R> {
  void ask(AgentId agentId, I input, R recipient);
}
```

- It saves the input and the recipient together, in the caller's transaction if there is one.
- Asks on one id run one at a time, in the order asked. There is nothing to configure.
- If it throws, or the transaction rolls back, nothing was asked and nothing is delivered. It throws for what
  `tell` throws for today, and for a recipient that is null or does not read back equal to what was written.

### The recipient

Whatever the application needs to finish the job: an address, a channel, the number of an invoice.

- A record, or a sealed interface of records. `deliver` refuses anything else.
- It is saved as Nessy's own types are, with Jackson's type names. A sealed interface says how with
  `@JsonTypeInfo(use = Id.NAME, property = "type")` and names each record, with `@JsonSubTypes` or
  `@JsonTypeName`. `deliver` refuses one that leaves a record without a name of its own, so the name of a
  class is never what is saved, and a class can be renamed or moved. A single record needs no name, since
  `deliver` says what it is.
- The name is inside what the codec writes. No column repeats it, so the stored bytes are all there is, and
  a codec that encrypts would hide it too.
- Facts are saved the same way, and `facts(..)` has the same rule.
- It belongs to one turn. The handler gets the recipient that came with that turn's input and no other.
- It waits in the backlog beside its input, moves to the turn when the turn starts, and is deleted once
  delivered.
- It is never in the history, never shown to the model, and never quoted in a log or an error.
- It is stored as plain JSON, as inputs are, unless the application adds encryption. So it should hold an
  address or an id, and never a password or a token. Its Javadoc and the README say so.

### The handler

```java
.deliver(Recipient.class, (recipient, outcome) -> ...)
.deliver(Recipient.class, (recipient, outcome, delivery) -> ...)
```

`delivery` has the agent id, the turn, and a `key` that is the same each time this outcome is delivered.

The outcome is the harness's own `AskOutcome<O>`: `Answered`, `Refused` or `Failed`, each with the
turn's stats. An answer that does not fit the type, or was cut off, is `Failed`.
`Expired` goes, because nothing expires. `Terminated` goes too, because nothing in this harness can
terminate an agent yet. It comes back with whatever can.

## Delivery

**Every ask that commits is delivered an outcome.**

1. The turn's last event and the delivery task are saved in one transaction.
2. Any running server with that harness takes the task, reads the outcome from the history and the recipient
   from its row, and calls the handler. No transaction of ours is open then.
3. When the handler returns, the recipient's row is deleted and the task is done.
4. If it throws, or the server dies, the delivery is tried again.

What follows from that:

- **It can happen more than once.** A server may die after the email went out. The key lets a receiver
  spot the repeat.
- **It can happen out of order.** One that is being retried does not hold up the next.
- **An attempt has the harness's usual time**, 10 minutes. One that takes longer may be running twice.
- **It is given up on** after 100,000 tries or a year, as work of this kind is today. That is logged as an
  error and the row is kept.
- **A recipient that cannot be read**, because its type was renamed or removed, is a failed try. It is logged
  as an error by its type's name, and succeeds once a deploy can read it.
- Like all other work, no delivery happens before `HarnessFactory.start()`.

### An input that cannot be used

The input is rendered when it is sent, and if that fails, the sender is thrown to and nothing is saved. Once
it is accepted, an input that cannot be used ends its turn as failed: one that cannot be read, rendered or
made into facts when its turn begins. It does not matter whether it was told or asked, or what was thrown. No
model is called, the history shows that there was an input that could not be used, the outcome of an asked one
is delivered as `Failed` without quoting the input, and the next input starts.

So a bad deploy fails the inputs whose turns begin while it is running.

## Subagents

A `Subagent` is an agent that other agents use as a tool. Its input type is the tool's input and its answer
is the tool's result. To the model it is a tool like any other.

- It is not a harness: nobody runs it. It has no public methods, and only an agent it was given to can start
  it.
- Its name and description for the model are given once, by the subagent, and no longer by each parent.
  The name must differ from those of the parent's other tools.
- A parent adds it with `tool(pricing, approver)`. Its approver is asked about each call, and the
  harness's own enrichers apply. It can have settings of its own, like any tool. The `subagent(..)`
  setting goes.
- Both come from one factory, as today. That is one database, which is what lets a call and its subagent
  start together and the answer take effect exactly once. An agent of another application is an ordinary
  tool.
- Each call is a new agent with an empty history and no facts. What it should know goes in its input.

**Its recipient is the call that asked.** Nessy saves that itself, in the same transaction that starts the
subagent, in the same place as an application's recipient. Delivering gives the outcome to the parent's
call, and the parent's turn goes on. What the parent's model reads does not change.

- A call the parent no longer waits for ignores the outcome, and the delivery is done.
- A parent still gives up after as long as an approval may wait.
- Delivery needs a server that has the parent's harness too. On one that does not, the try fails and
  another server takes it up.
- Nobody listens for answers any more.

An asked harness can no longer be a subagent. Each kind does one job, and since every call is a new agent, the
two uses never shared more than their set-up.

## Listening to a turn

What an agent does can be watched as it happens, on agents that are asked and agents that are told:

```java
.listener(TurnListener.of(l -> l
    .onTextDelta((agentId, event) -> page(agentId).append(event.text()))
    .onToolCallRequested((agentId, event) -> page(agentId).working(event.toolName()))
    .onTurnEnded((agentId, event) -> page(agentId).done())))
```

`TurnListener` has one method, `void on(AgentId agentId, TurnEvent event)`. `TurnListener.of(..)` makes one of
handlers for the events it names. Several handlers for one event run in the order they were added. `async()`
gives a listener a thread of its own for each event, and then order is not kept.

`TurnEvent` is a sealed interface of nine records. Each has the id of its turn, `turnId()`, as its first
component, which the table leaves out:

| | |
|---|---|
| `TurnStarted` | a turn began |
| `ModelCalled` | a model call began, one made again included: a new draft |
| `TextDelta(text)`, `ThinkingDelta(text)` | words as they come; thinking only where the vendor sends it |
| `ToolCallRequested(callId, toolName)` | the model asked for a tool |
| `ApprovalRequested(callId, toolName)` | the call waits for somebody to decide |
| `ToolCallCompleted(callId, toolName, failed)` | the call is over; a denial is a failure |
| `SubagentEvent(callId, event)` | an event of the subagent that the call went to, however deep. Its turn is the parent's, and the event inside has the subagent's |
| `TurnEnded` | the turn is over, however it ended |

- **Events say what happened and no more.** Apart from the deltas they carry no content: no arguments, results,
  inputs or reasons. Those are in the saved turn.
- **Listeners watch, and nothing depends on them.** An event may be lost, or told twice. The reply goes to the
  recipient, which is guaranteed, and asking for an approval is the approver's work.
- The code that does a thing tells it: the task that calls the model, asks the approver or runs the tool. No
  task is saved to tell a listener. So a page may hear of a call just before it is saved.
- `TurnStarted` and `TurnEnded` are told once the turn's start and end are saved, so a page that hears
  `TurnEnded` can read the finished turn. One turn's end may be heard after the next one's start, and
  the turn's id tells them apart.
- `ApprovalRequested` is told once `work()` lists the approval, so a page that hears it can read what waits.
- A listener that throws is logged, and the others still hear. It fails no turn.
- `.listener(..)` may be called more than once. Those of `HarnessConfig` hear every harness, and an agent's own
  are added to them.
- A `SubagentEvent` goes only to the listeners of the parent's own builder, under the parent's id. Those of
  `HarnessConfig` already hear the subagent itself, so each event reaches them once.
- The model is always asked with its words streamed, whether anybody listens or not.
- `TurnEnded` is a signal and not the `whenTurnEnds` callback, which goes.

To reach a browser, which may be connected to another server and may come back after a break, the module
`nessy-narration-odyssey` has a listener that puts each event on the agent's own Odyssey stream:

```java
.listener(new OdysseyTurnListener(streams, CHAT))

streams.resume(CHAT, agentId, lastEventId)     // in the page's endpoint, a SseEmitter
```

## A chat

A chat works as `chat-web` on main does. It is an agent that is told, with `OdysseyTurnListener`, and its page
needs these:

| The page | |
|---|---|
| sends a message | `chat.tell(id, message)` |
| watches | `streams.resume(CHAT, id, lastEventId)` |
| reads what was said | `factory.turns(CHAT, id)`, every turn by its id, oldest first, the one under way included |
| reads what the agent is doing, and what waits for a person | `factory.work().status(CHAT, id)` |
| answers an approval | `factory.replies().approve(request.agentType(), request.agentId(), key, result)` |

The page draws itself from what it reads, and reads again when a turn ends or an approval is asked for. The
stream only shows words and progress sooner, so nothing is lost when an event is. The approver puts its answer
off and keeps nothing, because Nessy keeps what waits.

`AgentWork` and `AgentStatus` are the types main has. `status(CHAT, id).waitingApprovals()` has the approvals of
the chat's subagents too, however deep, because the page cannot know a subagent's id. Each request says its own
agent type, agent id and key, and is answered with those.

### What a person approves

```java
.tool(email, deferring, t -> t
    .describeAction((tool, arguments) -> "Send an email to " + arguments.get("to").asString()))
```

`describeAction` is a setting of a tool, and takes the tool's descriptor and the call's arguments as JSON. It
writes the line that a person reads before approving, `ApprovalRequest.action()`. The line is made once, when
the model asks for the call, and saved with it, so that what was read is what is on record. Without it, the
line is the tool's name and its arguments.

As on main, it is made one line and cut to the same lengths. If it throws, the call is refused and the approver
is not asked, because there is nothing to consent to. If it gives nothing, the line is the tool's name. It is a
setting and no part of the tool, because what a tool says of itself is no control over it.

### Features

A feature is one object that gives a harness everything an optional module needs there. As on main, it is a
`Customizer<HarnessConfig>`.

```java
factory.feature(c -> NotebookTools                   // every agent, subagents too
    .feature(new JdbcNotebook(dataSource, c.agentType(), codecs))   // one notebook for each type
    .customize(c));

factory.harness("chat")
    ...
    .feature(summarized.feature())                  // this agent
```

- Features are applied first, those of the factory before the agent's own, and then the agent's settings. Where
  there is one value, such as the history, the agent's setting wins. Tools and listeners add up, and a tool given
  twice is refused.
- Two features that set the same single value on one agent are refused by `build()`.
- A feature cannot replace the instructions, or set the input or the facts. It reads `HarnessConfig.agentType()` to keep what
  it saves apart.
- It names the approver of each tool it adds.
- The factory takes its features before the first `harness(..)`, and refuses one after it, so that no agent is
  without one by accident.
- `SummarizedHistory.feature()` is the first. The notebook and the plan follow when they are moved to this harness.

### What the model is shown

Every stratum of Varve's `InferenceContext` can be
added to, on a harness and by a feature:

```java
factory.harness("chat")
    ...
    .state("profile",  (agentId, turn) -> profiles.of(agentId))
    .memory("similar", (agentId, turn) -> search.closeTo(turn.input()))
    .ambient("plan",   (agentId, turn) -> plans.current(agentId))

config.instructions("Keep notes on what the user tells you.");     // a feature
```

- Each is a Varve `Section`, and the name is its `kind`: lower-case words joined by hyphens. Two with one name in
  one stratum are refused by `build()`. Nothing is shown for one that gives nothing.
- State and memory are read once, when a turn starts, and saved with it, so that they stay the same for the whole
  turn. Ambient is read before every model call.
- Instructions are plain text without a name. What is added follows the harness's own after a blank line, and is
  fixed when the harness is built.
- Facts are shown as they are today, next to these. Summaries and history are set with `history(..)`.

A turn that was refused, or whose model call failed for good, is left out of what the model sees, and what its
tools did still stands. A state section named
`refused-turns`, after `knowledge` and before the application's own state, names the newest 10 tool calls of the
refused turns before the one under way, oldest first, and how each came out: `succeeded`, `failed`, `denied` or
`no result`. It says nothing else: no argument, result, input or reason. A name that no vendor takes is left out. It is
made from the agent's events at the start of a turn, and the name is the harness's own in state.

## How things are saved

### Ids

Every row Nessy saves has a UUID that Nessy makes before it is written, of version 7, so ids made later sort
later. No id ever comes from the database.

- Inputs that wait are taken in the order of their ids. Ids made on one server are in order as long as its clock
  is not set back. Two inputs told to one agent on two servers at nearly the same moment are ordered by those
  servers' clocks.
- Facts are read in the order of the event each was established at, and then of their ids. No clock matters,
  because the facts of one event are saved together.

### The codec

Nessy makes the root codec. It knows how every one of its types is written, and names each with a fixed
name, the agent's own state included, so none of its classes' names is ever saved. An application cannot
replace it.

An application may add encryption, which is given what each value belongs to:

```java
factory.harness("claims")
    ...
    .encryption(EnvelopeCodec.builder(keys).buildBoundFactory(Saved::toBytes))
```

It is a `BoundCodecFactory<? super Saved, byte[]>`, of Codec 0.13.0. `Saved` is Nessy's own sealed interface,
with a record for each thing that is saved. Each has the agent's type and id, and what else tells its row from
any other:

| Record | What else |
|---|---|
| `Input` | the input's id |
| `Recipient` | the id of the input it came with, which stays the same when its turn begins |
| `Content` | the hash of the content |
| `Fact` | the fact's id |
| `Evidence` | the key of the call that waits for approval |
| `Summary` | the summary's id |
| `Event`, `Snapshot`, `Task` | which of the agent's state machines, and the version or the task's id |

- `toBytes()` is different for any two things saved, and what was encrypted with it is only read with it. So a
  value moved to another row is refused.
- The last three stand for what Pawl keeps. Pawl's own `Saved` is turned into them and never shown, and one
  `Pawl` serves every agent, each with its own encryption.
- It is a setting like the others, so it can be given to one agent or, with the settings for every harness, to
  all of them. An agent's own replaces that one.
- A subagent has its own. What its parent asks it is saved with the subagent's, and not with the parent's.
- Whatever compares or hashes saved bytes does so before it is applied, since encrypting one thing twice
  gives different bytes. A hash of plain content can still confirm a guess of it.
- Every payload is saved through Codec, in the optional modules too. What keeps something of an agent's history
  gets the agent's encryption from `PastTurns.encryption()`, so that it is set once. Summaries do this.
- Streams are saved by Substrate, through the Codec it is given. They are encrypted there, for example with
  `substrate-crypto`, and not by this setting.
- Ids, agent types, tool and call ids and counts stay readable columns.
- A value it cannot read for the moment, as when a key service is down, is tried again and is not taken for
  one that can never be read. An input whose turn begins while the key service is down ends its turn as failed.
- Changing it makes what was saved before unreadable, unless it can read both.

## Backlog policies

`BacklogPolicy`, `Coalescing` and `BacklogItem` are used as they are in `nessy-api`, with the same names and
all their ready-made policies. Choosing one commits the harness to being told. Without one, every input is
kept in order.

- The policy runs in `tell`'s transaction, with the agent's backlog locked, and sees only what is waiting. A
  running turn is never touched.
- An input the policy makes, such as by merging, is saved as it is.
- If the policy throws, `tell` throws and nothing is saved.
- `tell` answers `Accepted` even if the policy drops the input, as that type already says.

An asked agent has a backlog too. It has no policy, because an input that may be dropped or merged cannot be
promised an outcome.

Changing a harness from asked to told while asks wait or deliveries are owed is refused by `build()`, as it
is today. So is changing between asked and subagent.

## What goes

| | |
|---|---|
| `create(..)` and `createAsk(..)`, all four | the builder |
| `PendingAnswer`, `AskHarness.answer(id)`, `whenAnswered` | the handler |
| `keepAnswersFor` | nothing expires |
| `HarnessFactory.of(.., MailboxFactory)` | no mailboxes |
| `nessy-harness`'s use of Substrate | none is left. The Odyssey module still uses it. |
| `Narration`, `Narrated`, `NarrationListener` and the rest of them | `TurnEvent` and `TurnListener` |
| `whenTurnEnds` | see below |

**`whenTurnEnds` goes, and nothing replaces it.** It is an older, weaker form of this: one callback, no
recipient, and a raw turn to pick apart. Whoever needs to hear how a turn ended asks.

Waiting for an answer is no longer something the harness does. An application that wants to can complete a
future from its handler.

The tables change, and the development database is made again.

## New on the API surface

James has said yes to all of these.

1. `HarnessFactory.harness(String)` and the builder's steps. The steps are types nested in one
   interface, `HarnessBuilder`, and nobody needs to name them.
2. `AskHarness<I, O, R>` with `void ask(..)`.
3. `Subagent`, a final class with nothing public on it.
4. `OutcomeHandler<R, O>`, the three-argument handler, and `Delivery`, its last argument.
5. `InputRenderer.text(..)`.
6. `FactsConfig<I, F>`, which has `fromInput` and `shownAs`.
7. `HarnessConfig` loses its type parameters. It keeps only what suits every agent, and is what the
   settings for every harness are given.
8. `encryption(BoundCodecFactory<? super Saved, byte[]>)`, on the builder and on `HarnessConfig`, and the
   sealed interface `Saved` with its records.
9. `TurnListener`, `TurnListenerConfig` and the nine records of `TurnEvent`. `listener(TurnListener)`, on the
   builder and on `HarnessConfig`.
10. `tool(Tool, ..)`, `tool(Subagent, ..)`, `toolSource(..)` and `toolMethods(..)`, each with and without
   settings. `ToolContexts` goes from the public API.
11. `SequencedMap<TurnId, Turn> HarnessFactory.turns(AgentType, AgentId)` and `HarnessFactory.work()`.
12. `describeAction(BiFunction<ToolDescriptor, JsonNode, String>)` on `ToolsConfig`.
13. `BoundCodecFactory<Saved, byte[]> PastTurns.encryption()`.
14. `HarnessFactory.feature(Customizer<HarnessConfig>)` and the same on the builder's settings,
    `HarnessConfig.agentType()`, and `SummarizedHistory.feature()`.
15. `state`, `memory` and `ambient`, each with a name, on the builder's settings and on
    `HarnessConfig`, and `HarnessConfig.instructions(String)`.

## What this does to the starter

- **Settings for every harness** become `List<Customizer<HarnessConfig>>`, where the approved spec has
  `Customizer<HarnessConfig<?, ?>>`. They hold `inference`, the tool methods, `enricher` without facts,
  `history`, `turnPolicy` and `listener`. The order and the rule for history stay. The rule for
  `keepAnswersFor` goes, and so does leaving out beans meant for one kind of agent, since there is only
  one type left.
- **The mailboxes go**: the bean, the 30-day default, and Substrate among the dependencies. The harness and the
  starter no longer wait for Substrate 0.13.0 to be published.
- **Stopping gets simpler.** Nobody waits for an answer and nobody listens for subagents. A delivery that is cut
  off is made again after the next start, about 10 minutes later.
- **Starting** loses its one exception, `whenAnswered`.
- `Subagent` beans are never lazy, like the harnesses.
- The example's asked agent delivers to a row in the example's database.

Tasks 1 and 2 of the starter's plan, the new Pawl and `start()`, stay as built.

## Approaches

**Where an outcome goes**

| | | Verdict |
|---|---|---|
| **A. A recipient with each ask, and one handler for each harness** | the compiler sees that neither is forgotten | **chosen**, by James |
| B. Mailboxes, as today | an answer can be fetched by id, but the alert is not durable and answers expire | turned down |
| C. Events, with handlers registered by type | several handlers, but each has to work out whom the event is for | turned down: it grew into A |

**How a harness is made**

| | | Verdict |
|---|---|---|
| **A. A stepped builder** | the kind follows from the steps | **chosen**, by James |
| B. A method for each kind, with one settings object | fewer types, but wrong settings are found only at startup | turned down |

## How it is proved

Against real Postgres with a scripted model, as the harness's tests are.

**The path**

- Each way through it makes its kind of harness, and each works.
- That the forks close each other off is checked by compiling small snippets that must fail: `deliver` after
  `backlogPolicy`, `backlogPolicy` after `answer`, `build` right after `answer`, and `facts` after
  `instructions`.

**Delivery**

- Answered, refused, failed, stopped by the turn policy, cut off, and not fitting the type: each is delivered
  once, with the right recipient.
- Three asks on one id are answered in order, each to its own recipient.
- A server stopped at each point between the ask and the end of the delivery: the outcome still arrives.
- A handler that fails twice is called a third time with the same key. The next input starts meanwhile.
- A rolled-back ask delivers nothing and runs nothing.
- An accepted input that cannot be used ends its turn as failed, no model is called, and the one behind it
  runs. The outcome of an asked one is delivered as `Failed`.
- A recipient that cannot be read is delivered after a restart with a harness that can read it.
- Once delivered, the recipient is in no table. No recipient is ever in a log.

**Tools**

- Each kind works, with and without settings, and a subagent can be offered only at times.
- A method that wants other facts than the agent has, or facts when it has none, is refused by `build()`.
- One object can give its tools to two agents, and each call gets the context of its own agent.
- Two tools with one name are refused, also when one is a subagent.

**Subagents**

- A parent gets its subagent's answer, refusal and failure, also when everything restarts in between, and
  when the subagent calls another.
- An outcome that comes too late changes nothing and is not tried again.

**Backlog policies**

- Every ready-made policy, against the database. The tests in the released version are followed.
- Two tells at once to one agent, with a policy that reads the whole backlog, lose nothing.

## Later

- Tools that answer later, such as one that waits for a person, an outside system or an agent of another
  application. Today only a subagent can.
- Parameter resolvers of the application's own on `toolMethods`, for an object that also takes a `ToolContext`.
- Cancelling a waiting ask. It would be delivered an outcome of its own.
- Several recipients for one ask, each with its own delivery.
- The ready-made policy approver of the released version.
- A test that changes the model partway through a history.
- Metrics and traces, as the released version has, after the starter and before this replaces it. Wired in as Pawl
  does it, with `.observations(ObservationRegistry)` and no wrappers, and nothing reported without one. Each library
  reports what it does itself: Varve's providers the model calls with their usage, Pawl the tasks and how often they
  are made again, which it does already, and `HarnessFactory` the turns, tool calls, approvals, refused turns and
  what waits. The factory passes its registry on to its `Pawl`. Varve's part is work in Varve.

## Left to the builder

- How the tables hold a recipient, whether an application's or a parent's call, so long as the two cannot be
  mistaken for each other.
- How a backlog keeps its order once something can be put first.
- How a turn that cannot use its input is written in the history, so long as the core's rules do not change.
- The wording of messages.
