# The slot and the stream

Status: approved by James, 2026-12-31, names included. Built on the `next-generation` branch, and not
released.

## Two things come out of an agent

| | What it carries | Built on | If it is lost |
|---|---|---|---|
| **Slot** | the one answer to one question | a Substrate mailbox | not acceptable: delivery is tried until it works |
| **Stream** | what happens along the way | Nessy's listeners, and Odyssey for browsers | acceptable: the agent's saved history is the record |

**Watch the stream, wait on the slot.** Nothing decides that an agent has finished by reading its stream.

An agent is asked or told, never both. A told agent has a stream and no slot. An asked agent has both.

# The slot

## What using it looks like

```java
AskHarness<PriceQuestion, Quote> quotes =
    harnesses.createAsk(
        new AgentType("quotes"),
        PriceQuestion.class,
        Quote.class,
        config -> config.instructions("You quote prices.").inference(provider, options));

PendingAnswer<Quote> pending = quotes.ask(new AgentId(customerId), question);

pending.await(Duration.ofSeconds(30));      // empty if there is no answer yet; wait again if you like
pending.whenAnswered(outcome -> ...);       // or be called
quotes.answer(pending.id());                // or find it later, from any server
```

```java
public interface AskHarness<I, O> {
  PendingAnswer<O> ask(AgentId agentId, I input);
  PendingAnswer<O> answer(String id);
}

public interface PendingAnswer<O> {
  String id();
  Optional<AskOutcome<O>> await(Duration limit) throws InterruptedException;
  void whenAnswered(Consumer<AskOutcome<O>> listener);
}
```

| `AskOutcome` | Meaning |
|---|---|
| `Answered(value, stats)` | the model answered, and the answer is an `O` |
| `Refused(category, stats)` | the model declined |
| `Failed(reason, stats)` | the turn ended without a usable answer |
| `Terminated()` | the agent was terminated before it could answer |
| `Expired()` | the answer is not there any more, or never came in the time answers are kept |

## The rules

1. **`ask` saves and returns.** The slot is opened in the transaction that saves the input. The question
   joins the agent's backlog and gets a turn of its own, in order. There is no `Busy`.
2. **Every turn that was asked for fills its slot once**, however the turn ends. This is a saved task: it is
   tried until it works, and a second delivery is dropped.
3. **Running out of patience changes nothing.** `await` returns empty, and the agent goes on. There is no
   `TimedOut`, and the core needs no change.
4. **Waiting inside a transaction throws**, because the question is not visible to the agent until it commits.
5. **`whenAnswered` lasts as long as the process.** After a restart, find the answer by its id.
6. **Answers are kept 14 days** unless set otherwise. That has to cover the backlog, the turn, its approvals
   (up to 10 days) and the time until somebody reads it.

## Typed answers

The harness makes a JSON schema from `O` and gives it to Varve. `String.class` means plain text and no
schema. An answer that does not fit, or was cut off, is `Failed`, and the model is not asked again.

## Subagents

To the model, another agent is a tool. Its approver is named like any other tool's:

```java
config.subagent("get_quote", "Gets a price for a customer.", quotes, Approver.allow())
```

- The input schema is made from the subagent's input type.
- The parent's call is put aside, as a deferred tool call is today. Nothing waits on a thread, and both
  agents can restart in the meantime.
- Each call gets a fresh agent, whose id is the call's idempotency key. A call that is tried again asks once.
- `Answered` becomes the tool's result. Every other outcome is a failed call, which the parent's model reads.

## Where the mailbox lives

The application gives the harness factory a Substrate `MailboxFactory`, as it gives it a `DataSource`. That is
the only place a Substrate type shows. Only a factory that makes asked agents needs one.

- **Postgres, in the agents' own database:** the slot and the input are saved together or not at all.
- **Anything else, such as Redis:** an ask that rolls back leaves an empty mailbox until it expires, which
  is harmless. An answer is as safe there as that store is, and one the store loses is `Expired`.

# The stream

## What using it looks like

```java
config.listener(new OdysseyNarrator(streams))
```

`NarrationListener`, `Narrated` and `Narration` stay as they are in `nessy-api`. So a console, a page and a
test all listen the same way, and Odyssey stays an optional module.

## Where the events come from

| Events | Source |
|---|---|
| Pieces of text and thinking | Varve's `InferenceNarrator`, passed to the model call |
| Asking the model, commentary, asking for approval | the harness, as it does them |
| Everything saved: turns starting and ending, calls requested, approved, finished, failed | the agent's saved events, translated by today's `StoryEvents` |

`StoryEvents` moves from `nessy-engine` to `nessy-core`, unchanged, so that both engines use it.

**Saved events are told after they commit.** Each step that saves events also plans a small Pawl task to tell
the listeners. If the step rolls back, so does the task. It is planned only when somebody listens, and is
tried once. Pawl needs nothing new.

**Order.** Two such tasks can overtake each other, which today's engine prevents and this does not. Every saved
event has its number in the agent's history, so a page can put them in order. Today's Odyssey module leaves
that number out, so it has to start sending it.

**A listener cannot hurt a turn.** One that throws is logged and forgotten.

# What has to be ready first

| | State on 2026-12-31 |
|---|---|
| Substrate on codec 0.12 | on its main branch, for 0.13.0; not released |
| Odyssey on codec 0.12 | not on its main branch yet |

The slot needs the first. The Odyssey module needs both. The harness's own listeners need neither.

A waiting Substrate subscriber also wakes once a second. That is fine for dozens of waits on a server,
not for thousands.

# How it is proved

With a scripted model and real Postgres. The spike did 1 to 5 once, and they are done again as real tests.

1. A typed answer comes back, and can be read again by its id, after a restart and from a second server.
2. A wait that runs out can be repeated, and the answer still comes.
3. Asks made at once each get their own answer.
4. An ask that rolls back leaves no input, slot or task.
5. A subagent waits for a person's approval through a restart, and nothing runs twice.
6. A process is killed between ending a turn and filling the slot. The slot is still filled.
7. A listener hears nothing of a step that rolled back, and one that throws does not disturb the turn.
8. A page that was closed picks up its stream where it left off, and can put the saved events in order.

One live test, on Anthropic and on a local model: tools and a typed answer together. A local Qwen stopped
calling tools when it was given an answer schema, so this is the known risk.

# What building it showed

- **LM Studio, given tools and an answer shape together, never called a tool.** `qwen4-35b-a3b` answered
  nothing and `gemma-4-26b` made up an amount, 4 tries of 4 each, while both called the tool when given no
  shape. So the live test on a local model fails there.
- **Sealed types must list their kinds.** A sealed type whose kinds are told apart by name, with no
  `@JsonSubTypes` to list them, is refused.
- **A saved event is told by whichever server takes its task**, so every server needs the same listeners.
- **Each subagent call leaves a whole agent in the tables for good.** Nothing removes it.

# What was decided

1. **Names:** `PendingAnswer`, `subagent(...)`, and `createAsk` next to `create`.
2. **`ask` returns a `PendingAnswer` directly**, and `Terminated` is one of the outcomes. So there
   is one set of arms, not two.
3. **`AskOutcome` in place of `Outcome`.** The name and four of the arms are today's. `Busy` goes and
   `Expired` is new. It is a new type in the harness, and today's goes at cutover.
4. **A fresh agent for every subagent call.** It remembers nothing from the call before.
5. **Saved events may arrive out of order**, with a number to sort them by.

# Not in this slice

- `terminate` itself, which both kinds of harness still lack. `Terminated` cannot happen until it exists.
- Tools other than subagents that answer later.
- Approvals, which have the same shape but already work.
- Stopping a turn because nobody is waiting any more.
