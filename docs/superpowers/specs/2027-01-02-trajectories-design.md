# Trajectories

Status: built. Approved by James, 2027-01-02, with the four decisions at the end as written.

Main gives every turn a fingerprint of the path it took, and says when an agent type takes a path it never
took before. The new harness works the path out, in `nessy-core`, and then throws it away. This brings the rest
over, and tells listeners the path as well.

Main's design stays the authority on what a trajectory *is*: `2026-10-07-trajectory-fingerprinting-design.md`
and `2026-10-08-trajectory-novelty-design.md`. Nothing here changes what is counted, or how it is hashed.

**Goals**

- Every turn leaves a row, always, with nothing to install.
- An application hears the whole path when a turn ends, and can act on it.
- The same turn has the same hash as on main.

**Not goals**

- Reading trajectories back through Nessy's API. The tables are there to be queried.
- Telling a listener that a path is new.
- Deleting the rows of agents that are long done.

## One change from what we discussed

**James asked whether a listener could save the row. The code says it should not.** A listener would lose more
than the one turn a crash can take:

- Closing a harness drops what its listeners have not been told yet. So an ordinary restart can lose rows.
- Events beyond 10,000 waiting are dropped.
- Listeners run on a thread of their own, where no trace span is open. The fingerprint could not be put on one.

All three are right for a listener, which nothing may depend on. They are wrong for a record of every turn.

So the row is saved by **a small Pawl task of its own**, planned when the turn ends, as the delivery of its
outcome is. It is saved with the turn's end, so it survives a crash and a restart, and it is tried until it is
done. It holds up nothing: neither the delivery nor the next input waits for it. The cost is one more short task
for each turn.

Listeners still get the whole path. That part is as discussed.

## What a listener hears

`TurnEnded` carries the trajectory:

```java
record TurnEnded(TurnId turnId, Trajectory trajectory) implements TurnEvent {}
```

```java
public record Trajectory(List<Round> rounds, TurnOutcome outcome, Fingerprint fingerprint) {

  /** The calls the model asked for together. Their order says nothing. */
  public record Round(List<Call> calls) {}

  public record Call(ToolName tool, CallOutcome outcome) {}

  public enum CallOutcome { SUCCESS, FAILED, DENIED }
}

public record Fingerprint(short version, String hash) {}
```

```java
TurnListener.of(l -> l.onTurnEnded((agentId, event) -> {
  if (event.trajectory().outcome() == TurnOutcome.FAILED) {
    alerts.turnFailed(agentId, event.trajectory().rounds());
  }
}))
```

- Both types are in `org.jwcarman.nessy.api`, beside `TurnOutcome`. `Fingerprint` is what `Trajectory` is today:
  the version and the 64 hex characters.
- The path is worked out only if somebody listens.
- It says nothing of arguments, results or answers. It does say the names of tools.
- It reaches whoever the events reach: a parent's listeners, inside `SubagentEvent`, and a page that is sent the
  events through Odyssey.
- A turn whose input could not be used made no calls, so it has no rounds, and its outcome is `FAILED`.
- As for every event, one can be lost, or told twice.

It does not say *why* a turn failed, only that it did. That is a gap of its own, in `Turn.Result.Failed` too, and
is not closed here.

## What is saved

The two tables of main, with the same names and columns, made by `nessy-harness`:

- **`nessy_agent_turn`**: a row for each turn. When its input arrived, when it started and ended, the path as JSON,
  the fingerprint, the label, whether the path was new, the outcome, and how many rounds, tool calls and model
  calls it took.
- **`nessy_known_trajectory`**: every path an agent type has taken for a label, once, with when it was first seen.
  It names no agent, so a path stays known if its turns are deleted one day.

Everything comes from the turn's saved events. The task folds them with `nessy-core`, exactly as the agent did.

Both inserts are in one transaction. The known path is written first, with `ON CONFLICT DO NOTHING`: if it was
stored, the path is new. Then the row, also with `ON CONFLICT DO NOTHING`. So a task that is done again changes
nothing, and the row keeps what it first said.

Two turns that take the same new path at the same time cannot both be new, because the second waits for the
first.

**The rows are not encrypted, whatever `.encryption(..)` says**, as on main. They hold the names of tools, labels,
counts and times. That is why a label is a category and never content.

Subagents have rows too, under their own agent type.

## Labels

`inputLabel` comes back, as a setting of the builder, with main's rules:

```java
.inputLabel(invoice -> "invoice:" + invoice.problem())
```

```java
/** What kind of work an input is: one of a few values, never what the input says. */
Settings<I, F> inputLabel(Stringifier<I> label);
```

- Without one, the label is the simple name of the input's class, as now.
- It is made one line and cut to 256 characters.
- If it throws, or gives nothing, the class name is used, and a warning names the agent type. A label never fails
  a turn. One that leaves the transaction unable to commit is treated as the input renderer is when it does that.
- Inputs that were combined while they waited have one label, that of the combined input.
- It is not on `HarnessConfig`. A feature does not know the type of the input.

Novelty is counted for each label. An agent that does several kinds of work should have one.

## Traces

Main also puts the fingerprint, "new", the outcome and the counts on the current span. Here that is the span of
the task that saves the row, in the same trace as the rest of the turn, or in one linked to it if a person was
waited for.

There are no spans until the harness takes `.observations(registry)`. So **the tags come with that step**, and keep
main's names, `nessy.trajectory.*` and `nessy.turn.*`. They go on spans only, and never on metrics.

## What changes where

- **`nessy-api`**: `Trajectory` as above. `Fingerprint` is new.
- **`nessy-core`**: names only. `TurnTrajectory.fingerprint` returns a `Fingerprint`. The states, the fold, the saved
  JSON and the hash are not touched. `TurnRecorder`, which nothing uses, is deleted.
- **`nessy-backend-spi`**: `AgentTurn` and `AgentTurns` are deleted, and so are `DirectBackend` and `QueuedBackend`,
  which hand them out. Besides `TurnRecorder`, no code on this branch uses any of the four.
- **`nessy-harness`**: the event, the task, the two tables and `inputLabel`.
- **Web chat**: nothing. Its agents do one kind of work, and the page ignores what it does not know.
- **Docs**: the README's list of events and the CHANGELOG. `docs/concepts/trajectories.md` needs only its parts on
  where the row is saved and on `AgentTurns`.

## What the tests show

- Turns of known shapes have the hashes that main's tests pin.
- A turn with two rounds, a failed call and a denied call has the right row, and the event says the same.
- The first turn on a path is new and the second is not. Under another label it is new again.
- Two agents that take a new path at the same moment leave exactly one row that says it is new.
- A task that is done twice leaves one row, still marked new.
- A server that stops after a turn is saved, and before its row is, leaves the row to the next one.
- A row that cannot be saved holds up neither the delivery nor the next input.
- Every outcome has a row: answered, truncated, refused, failed and stopped. So does an input that could not be
  used.
- A label that throws, is blank, or is too long does what is said above, and the turn goes on.
- With encryption on, a row holds nothing of the input, the arguments, the results or the answer.
- `TurnEnded` is written to JSON and read back whole, within a `SubagentEvent` too.

## What James decided

1. **The row is saved by a task and not by a listener.** See "One change from what we discussed".
2. **New public names:** `Fingerprint`, and `Round`, `Call` and `CallOutcome` inside `Trajectory`.
3. **`nessy-core` changes in names only**, though the rule is that it does not change for us. The other way is to
   leave `Trajectory` meaning the hash, and call the path something else.
4. **Deleting the four old backend types now**, and not with the other leftovers.
