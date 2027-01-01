# Long conversations

Status: approved by James, 2026-12-31. Nothing here is built yet.

An agent can live for years, and a model can only read so much. So something has to choose what the model
sees of the past. Nessy does not dictate that choice. It has a simple default, a place to put your own, and an
optional module with our opinion about summaries.

**The whole history is always stored.** Everything here only chooses what the model is shown. Nothing that
chooses may change or delete the record.

# Part one: contributors, in the harness

## What using it looks like

```java
// nothing to write: history is capped at 100,000 tokens, with no summaries

config.history(HistoryContributor.capped(200_000));      // the same rule, another number

config.history(past -> past.last(10));                   // your own rule; simple, but it moves every turn,
                                                         // so the vendor's cache cannot reuse the history

config.history(myHistory, mySummaries);                  // your own history, and the summaries that go with it
```

```java
@FunctionalInterface
public interface HistoryContributor {
  List<PastTurn> history(PastTurns past);
  static HistoryContributor capped(int tokens) { ... }
}

public interface SummariesContributor {
  List<Section> summaries(PastTurns past);
  default void afterTurn(PastTurns past) {}
}

public interface PastTurns {
  AgentType agentType();
  AgentId agentId();
  List<PastTurn> turns();            // every finished turn, oldest first
  List<PastTurn> last(int count);
  Optional<TurnId> shownFrom();      // the oldest turn shown in the last model call
  OptionalInt lastInput();           // how big the vendor said that call was
}

public interface PastTurn {
  TurnId id();
  OptionalInt tokens();              // what the turn added, by the vendor's count
  Turn turn();                       // what was said and done; read from the database when asked for
  PastTurn showing(Turn instead);    // the same turn, shown differently
}
```

`Turn` and `Section` are Varve's own.

## Who supplies what

| Part of the context | Who | Default |
|---|---|---|
| Instructions, tools, current turn | the harness | |
| State | the harness, from what the agent knows | as today |
| History | one contributor | the cap |
| Summaries | one contributor at most | none |

**Summaries always come with the history that fits them**, which is why there is no method that sets summaries
alone. If the summaries cover turns 1 to 400, history has to start at 401.

Setting the history twice fails at startup, and the message names both. So nobody can replace half of a pair
without noticing.

## The default: a cap, cut in steps

1. **When.** At the start of a turn, the last model call is checked. If the vendor reported more than 100,000
   input tokens for it, history is cut. Nothing is ever cut in the middle of a turn.
2. **How much.** The oldest turns are left out until the next call should come to about half the cap. Then
   history grows again. The last turn always stays.
3. **Why in steps.** Dropping one turn each time would change the start of the history on every turn, and the
   vendor's cache could never reuse it.
4. **Whole turns only**, so a tool request never loses its result.
5. **The model is told.** When there is no summaries contributor and older turns are left out, the harness adds
   one line in front of the history: *Earlier turns of this conversation are not shown.* The line never varies,
   so it costs the cache nothing.
6. **No reported size?** Then turns are counted: past 40, cut to 20. This also goes for a vendor that stops reporting
   sizes. A call that failed says nothing about that, so it is passed over.

**The cap is on the whole call**, instructions and tools included, because that is the only size a vendor
reports. If the instructions and tools alone are over the cap, each turn sees only the one before it, and the
harness logs a warning.

What the agent knows is not touched by a cut. A fact learned in a turn that is no longer shown is still known.
Today the model is also told when something it read in an earlier turn is no longer so. That goes on for the turns
it is shown, and for every turn when there are summaries, since a summary may repeat the old fact.

## How a turn's size is found

By how much the vendor's count grew from the turn's first call to the next turn's first call. If the past shown
changed between those two calls, or there is no next turn yet, it is what the turn's own calls grew by, plus its
answer. These sizes only decide where to cut, so they need not be exact.

## What the harness guarantees

1. **The past stays put during a turn.** Contributors are asked for the turn's first model call. Later calls of
   that turn are built from the saved record of the first, even on another server or after a restart.
2. **Both are asked against one view of the database**, in one short read-only transaction. A contributor that
   reads the same database joins it. So a summary saved between the two cannot make a turn appear twice or not at
   all. A contributor must not call a model there.
3. **Refused turns are never handed to a contributor**, since the vendor would refuse them again.
4. **A tool called in any turn that is shown stays offered.** One called only in turns that are left out is
   offered by the usual rules.
5. **A contributor that throws fails that attempt at the model call**, which is tried three times as today. The
   same goes for one that returns turns out of order, twice, or from another agent.
6. **Only what is shown is read.** The words of the other turns stay in the database. Today every call reads them
   all. The events themselves are still read in full.

## After a turn

Writing summaries takes a model call, so it cannot happen while the context is built. `afterTurn` is where it
goes. The harness calls it once a turn has ended, as a saved task of its own. It is outside any transaction, and
it may take as long as one attempt at a model call may, 10 minutes.

- It never delays the agent. The next turn may start before it is done. At most five run at once for an agent type on
  one server, in places of their own, so slow summaries never take those of model calls and tools. The others wait.
- It runs one at a time for an agent, on all servers together. If turns end while it runs, it runs once more
  afterwards, and not once for each. So a contributor does not have to think about a second one beside it. The one
  exception is a call that ran out of time and does not stop: it may still be finishing when the next one starts.
- It is tried once. If it throws, or the server dies, a warning is logged and the next turn's end is the next
  chance. So a contributor looks at everything that is due, not only at the turn that just ended.
- It is planned only when there is a summaries contributor.

A `NarrationListener` would not do here. It can miss an event, and has no way to read the turns.

## The record of what was shown

Today's Nessy saves, for each model call, what the model was shown. The new harness has the place for it and
leaves it empty. This fills it, and guarantee 1 depends on it.

The record is today's `InferenceRequestManifest`, with two additions, because history is no longer always one
unbroken run of unchanged turns:

- the summaries shown, each stored as content
- the turns shown, as runs of turn ids, and the stored content of each turn that was shown differently

Each part is filed by a hash of its content, so what does not change is stored once. `nessy_content` has to hold
JSON documents as well as blocks for this, as today's payload store does. Today's engine leaves the two
additions empty until it is deleted at cutover.

## Failed tool results are kept whole

When a tool reports a failure, its text is cut to 1,000 characters before it is saved, and images and files in
the result are lost. So the whole result is stored as content, and `ToolFailed` refers to it. The short text
stays on the event, and is still what the model reads. Failures with no result, such as a call that was never
run, stay as they are.

This changes an event of the core. It adds a field and changes no rule.

# Part two: our summaries, an optional module

`nessy-summaries` is a module of its own. It uses only what part one offers, so anybody could have written it.

```java
var summaries = SummarizedHistory.with(dataSource, transactions, provider, options);   // the model writes the summaries

config.history(summaries.history(), summaries.summaries());
```

The module keeps tables of its own, so it is given the same data source and transaction manager as `HarnessFactory`.

| Setting | Default |
|---|---|
| `limit(tokens)` | 100,000 |
| `summarizer(Summarizer)` | writes prose with the model given, using today's prompt |

## The rules

With a limit of 100,000:

1. **When.** After a turn, if the vendor reported more than 100,000 input tokens for its last call, or if that
   call left out turns that are not summarized. A call made before the newest summaries were saved does not
   count, or the same growth would be acted on twice.
2. **What stays whole.** The newest turns that fit in 25,000 tokens, and always the last one. Only turns that the
   last call showed can stay whole. One that was left out is always summarized, however small it is.
3. **What is summarized.** All older turns not yet summarized, in runs of whole turns of up to 25,000 tokens
   each. A turn bigger than that is a run of its own.
4. **Aging.** When the summaries themselves pass 25,000 tokens, the older half is folded into one "long ago"
   summary of at most 2,000 tokens. The next fold includes that one. So early detail fades, and the timeline
   still covers every turn, in order.
5. **One change at a time.** Everything written after one turn, a fold included, is saved together, so the
   vendor's cache is broken once and not several times.
6. **When writing fails.** The turns stay whole, a warning is logged, and the next turn's end tries again.
   Summaries that were written before the one that failed are saved.
7. **When it keeps failing.** At twice the limit, the oldest turns not summarized are left out by the default
   rule from part one: cut in steps, with a line that says so. A later summary can still fill the gap.

The timeline has two exceptions: turns left out by rule 7 until they are summarized, and refused turns.

The model has to be able to read more than twice the limit. The limit is logged at startup.

Summaries are measured at four characters to a token. The estimate only decides when to fold. A turn is measured
the same way here, or at the size the vendor's counts give it if that is larger, because those counts can miss what
the user wrote.

The limit should be well over twice what the instructions and tools take. Near half the limit, there is little room
left to grow into, and a summary is written after almost every turn. The documentation says so.

## Writing a summary

```java
public interface Summarizer {
  String summarize(List<PastTurn> turns);
  String fold(List<String> older);
}
```

The one supplied keeps what today's has been measured to need: the turns go in as plain text in one message with
no tools, a tool call is one line saying what it did and how it ended, and nothing a person said can pass for one
of our own lines. A summary that is blank or cut off is a failure.

Summaries are kept in a table of the module's own, with the turns covered and the model's usage. Usage
is known only for the summarizer supplied: one that an application writes returns text alone, so its rows say that
usage was not reported. A fold keeps the
originals, and the turns are always there, so summaries can be written again.

**One writer per agent.** The harness runs `afterTurn` one at a time for an agent, so nothing has to be claimed. Saving
still checks that nobody else has saved since the writer started, for the one that ran out of time. That costs a
wasted call and never covers a turn twice.

# How it is proved

With a scripted model that reports sizes, and real Postgres.

Part one:

1. An agent passes the cap, is cut to about half at the next turn, and grows again. Between cuts, each call
   begins exactly as the one before it did.
2. A turn that passes the cap partway through is not cut until it is over.
3. A restart in the middle of a turn, with a contributor that would now answer differently, shows the same past.
4. Something saved between the two contributors is seen by both or by neither.
5. With no reported sizes, turns are counted.
6. Every call's record is enough to rebuild what the model was shown, a turn shown differently included.
7. A failed tool result longer than 1,000 characters, with an image, can be read back whole.
8. `afterTurn` that throws or hangs does not disturb the agent.

Part two:

9. A turn that starts while summaries are being written does not cause a second round of them. Over a long
   scripted life with several folds, every turn is covered exactly once in every call.
10. Two servers finish turns of one agent at once, and no turn is summarized twice.
11. Summaries fail until twice the limit, turns are left out, and a later success fills the gap.
12. The module's source uses only public types of the harness.

One live test on Anthropic with a low limit: a name given in the first turn is still known after it has been
summarized, and the usage of every call is reported, cache reads included.

# What is a guess

None of these is measured, and all are easy to change: 100,000; cutting to half; a quarter kept whole; runs of a
quarter; 40 turns and 20; 2,000 tokens for "long ago". Our earlier tests found no cut rule that clearly wins, and
that how summaries are written matters more.

# What was approved

James approved the whole of this, and these six points by name:

1. **`PastTurns` and `PastTurn`**, which is how a contributor reads the past.
2. **`afterTurn`** on the summaries contributor.
3. **Summaries are always set together with their history**, by one method.
4. **The cap is on the whole call**, not on history alone.
5. **The two additions to the saved record**, and the new field on `ToolFailed`.
6. **The module's names:** `nessy-summaries`, `SummarizedHistory`, and `Summarizer` with its two methods.

On 2027-01-01, with the plan, James approved two changes: the module is given the data source and the transaction
manager, and usage is saved only for the summarizer supplied. The same day, while it was being built, `afterTurn` was
given a small state machine of its own in the harness, which replaced a claim in the module's tables.

# Not in this slice

- **Contributors for state, memory and extra information for a call.** They would follow the same pattern. Nothing
  needs them until the notebook and the plan are brought over.
- **A call that is too big for the model.** One huge turn, or a cap too high for a small model, still fails at the
  vendor. Such a call reports no size, so the next turn is not cut either, and the agent stays stuck until the cap
  is lowered. Lowering it only helps if an earlier call reported a size above the new cap.
- **Finding old turns on request**, such as a tool that searches the history.
- **Encrypting stored content**, which today's Nessy supports and the new harness does not yet.
