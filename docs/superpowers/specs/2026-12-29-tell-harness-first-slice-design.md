# The new Nessy, first slice: `TellHarness` on Varve and Pawl

Status: approved by James, 2026-12-29. Revised the same day on his ruling: the core state machine is
Nessy's own, and only what runs it changes.

## Nessy's core stays

`AgentState`, `AgentCommand`, `Decision`, `TurnTally`, `TurnTrajectory`, `TurnRecorder` and
`OutstandingAction` move from `nessy-engine` into a module of their own, `nessy-core`, with their tests and
without a change of package. Today's engine and the new harness run the same code. The events and effects
stay where they are, in `nessy-backend-spi`.

Pawl runs the core. Its `Decider` hands each command to `AgentState.execute` and each event to
`AgentState.apply`, and an `AgentEffect` is a Pawl task. Pawl replaces the effect dispatcher, the outbox,
the locks and the event store. Varve replaces the vendor modules.

Two things are added to the core. Nothing in it is changed or removed:

- **`AgentCommand.RetryInference`:** a model call failed and should be made again. It writes the
  `InferenceAttempted` event that exists today and asks for the call again. Today the dispatcher remembers
  failed attempts on the effect's row, and Pawl keeps no such thing.
- **The refusal count**, described below.

Nessy's `Usage` and `Failure` stay in the events. Varve's are converted as they arrive, until the old
vendor modules are deleted at cutover.

Any other change to the core needs James's yes first.

## What it proves

An agent is told something, calls tools that need approval, and finishes its turn. It survives a crash at
any point. Varve talks to the model and calls the tools, Pawl makes it durable, and Nessy does the rest.

## What using it looks like

```java
TellHarnessFactory harnesses =
    TellHarnessFactory.of(dataSource, transactionManager);

TellHarness<Invoice> clerk =
    harnesses.create(
        new AgentType("invoice-clerk"),
        Invoice.class,
        config -> config
            .instructions("You settle invoices.")
            .inference(provider, InferenceOptions.of(model))
            .inputRenderer(invoice -> List.of(new Text("Settle invoice " + invoice.number())))
            .tools(records, Approver.allow(), TaskPolicy.retrying(3))
            .tools(payments, askTheManager)
            .whenTurnEnds((agentId, turn) -> log.info("{} finished: {}", agentId, turn.result())));

clerk.tell(new AgentId(supplierId), invoice);   // returns once it is saved
```

`provider`, `InferenceOptions`, `Text` and `turn` are Varve's. `TaskPolicy` is Pawl's. `records` and
`payments` are Varve `ToolSource`s: one tool, an annotated object or an MCP server.

An approver that needs a person says so and returns. The answer comes later, from anywhere in the
application:

```java
Approver askTheManager = request -> {
  inbox.add(request);
  return Awaited.deferred();
};

harnesses.replies().approve(type, agentId, idempotencyKey, ApprovalResult.approvedBy("dana"));
```

## Public names

| Name | Where it comes from |
|---|---|
| `TellHarness`, `TellHarnessFactory`, `TellHarnessConfig` | `TellHarness` is approved. The other two follow today's `QueuedHarness…` |
| `AgentType`, `AgentId`, `IdempotencyKey`, `Approver`, `ApprovalRequest`, `ApprovalResult`, `Awaited`, `ReplyOutcome`, `TellOutcome`, `TurnPolicy`, `Customizer` | today's Nessy, the very same types from `nessy-api` |
| `InputRenderer`, `Replies` | today's Nessy, but the renderer makes Varve's content, and `Replies` has only `approve` until tools can answer late |
| `turnPolicy(...)` | today's Nessy, with its default of `TurnPolicy.calls(20, 25)` |
| **`whenTurnEnds(...)`** | **new.** Without it nobody could see an answer. It is saved work, so it may be called twice, and is called again if it throws |
| **`tools(source, approver)`** | **new shape.** Tools and approver go in together, so a tool without an approver doesn't compile |
| **`ToolsConfig`** | **new, 2026-12-30.** `tools(source, approver, tools -> ...)`: when they are offered, enrichers and a `taskPolicy` for the tools of one source |

Different rules for tools of one source use Varve's `only`: `.tools(mcp.only("search"), Approver.allow())`.

## How a turn goes

1. `tell` saves the input to the agent's backlog. If the agent is idle, it takes the front item and starts
   a turn, all in one transaction. It joins the caller's transaction if there is one.
2. Nessy builds the context and Varve asks the model. In this slice that is instructions, tools, the full
   history and the active turn.
3. For each tool call, Nessy asks the approver. A denial becomes a failed result the model can read.
4. Once approved, `toolbox.call(call)` runs the tool. Calls in one round run side by side.
5. When every call has a result, the model is asked again, unless the `TurnPolicy` says to answer now or
   to stop.
6. The turn ends, `whenTurnEnds` is called, and the next backlog item starts.

Each arrow between these steps is saved by Pawl. Content is stored on its own and the events point to it, as
today, so events and state stay small. The history a model sees is read from the events.

## Rules

- **Nothing runs without an approval.** The only way to a tool call is through a recorded approval.
- **Every call is finished before the model is asked again:** with a result, a denial, or as lost.
- **The model is told about a lost call, and the turn goes on.** If a tool throws or never comes back, and
  no tries are left, nobody knows whether it was done. Its result is a failure that says so: "Nobody knows
  whether this was done. It may have been. Check before trying it again." The event is today's `ToolFailed`:
  `PAST_DEADLINE` if it never came back, `FAILED` if it threw.
- **Tools run once unless told otherwise.** `TaskPolicy.retrying(n)` is for tools that are safe to repeat.
- **Refused is not failed.** A refusal ends the turn as Varve's `Refused`.
- **Each answer counts once.** The core checks the turn and the request an answer is for, and Pawl ignores an
  attempt that had been given up on.

## Counting refusals

The agent's saved state holds how many model calls in a row were refused. A refusal adds one. An answer,
tool calls or a cut-off answer sets it back to zero. A failed call leaves it alone, because it says nothing
either way. The model never sees the count.

This slice only counts. What happens at three in a row is a proposal, not settled:

1. Ask a harmless question with the same instructions and tools, and nothing else. If that is refused,
   the instructions or tools are the likely cause: pause the agent and tell the developer.
2. If it goes through, ask the refused question again without the history (and, once they exist, without
   summaries, state and memory). If that goes through, something left out is the likely cause: tell the
   developer which parts were left out.
3. If it is still refused, the question itself is the likely cause. Somebody has asked three things the
   model won't answer, and the agent carries on.

Any tool calls the model makes in these checks are not run.

## What the proof of concept got wrong, and the fix

| Bug | Fix |
|---|---|
| A slow model call was made three times, then failed | One attempt may take 10 minutes. After a crash, the call is retried once that time is up |
| A lost tool call left the agent stuck | The model is told, and the turn goes on |
| A slow tool was reported lost after two minutes | Each tool's timeout comes from its own policy, with 10 minutes as the default |
| Retried model calls left no usage | Every call's result is saved as an event. Nessy's rules decide on a retry: `TRANSIENT` and `UNKNOWN` are tried three times, `PERMANENT` never |

## Left out, and when it comes

- **Next:** compaction, then state, memory and ambient.
- **In a spec of its own:** knowledge and choosing which tools to offer, in
  `2026-12-30-agent-knowledge-design.md`. Annotated tool methods get the idempotency key there, on their
  `ToolContext`.
- **Before anything real runs on it:** acting on the refusal count, and telling the model what a refused turn's
  tools did.
- **In the core already, and not yet reachable from the harness:** `terminate`, tools that answer late, turn rows
  with their trajectories, input labels, action and result lines written by the application.
- **Later:** backlog policies, chapters, narration, tracing, encrypting what is stored, `AskHarness`, the Spring
  Boot starter.

## Where it goes

- Two new modules on the branch `next-generation`: `nessy-core`, and `nessy-harness` in package
  `org.jwcarman.nessy.harness`. Until cutover the old modules lose only the files that moved.
- It uses `varve-core` and `varve-tool` 0.1.0-SNAPSHOT, `pawl-core` and `pawl-postgres` 0.2.0, and codec
  0.12.0. The rest of Nessy stays on codec 0.10.0, so the new module sets its own version.
- It owns four tables, for the backlog, for content, for which Pawl task an open approval belongs to and for
  facts, created by a Migratory changelog like Nessy's other tables.
- The branch can't be released until Varve is, because it depends on a Varve snapshot.

## Done when

These pass on Postgres, with a scripted model:

1. A turn with two tool calls side by side ends with an answer, and the next turn sees the first in full.
2. A denied call never runs, and the model is told why.
3. An approval given after a restart lets the call run once.
4. A process killed during a model call, and during a tool call, picks up again. A run-once tool isn't
   run twice.
5. A lost call is told to the model, which can still answer, and the agent takes its next input.
6. Six threads telling one agent at once: every input is handled once, and each thread's stay in order.
7. An input told in a transaction that rolls back was never told.
8. A failed model call that is retried leaves the usage of both calls, and counts as two calls for the `TurnPolicy`.
9. A refused turn isn't in the next turn's context. Varve leaves it out since its commit d0e73af.
10. Two refusals in a row count as two, across a restart. A failed call leaves the count alone, and an
    answer sets it to zero.

11. Every test the core has today passes unchanged, in its new module.

Then one run against a local Qwen model.
