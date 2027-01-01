# Long Conversations Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** An agent's history stays within a cap by default, an application can choose what the model sees of the past, and an optional module keeps a timeline of summaries.

**Architecture:** One contributor supplies the history, and optionally one supplies summaries. They are asked for a turn's first model call only. What they chose is saved with that call's event, and later calls of the turn are built from that record. A saved task after each turn lets the summaries contributor do slow work. `nessy-summaries` is a module built only on that.

**Tech Stack:** Java 25, Varve 0.1.0, Pawl 0.2.0, codec 0.12.0, Spring JDBC, Postgres, Migratory, JUnit, AssertJ, Awaitility, Mimeo.

**Spec:** `docs/superpowers/specs/2026-12-31-long-conversations-design.md`

## Two changes to the spec

Writing the plan showed two places where the spec did not work as written. James approved both on 2027-01-01, and the
spec says so now.

1. **The summary module has to be given the database.** The spec has `SummarizedHistory.with(provider, options)`, but the module keeps tables of its own. So it becomes `SummarizedHistory.with(dataSource, transactions, provider, options)`, with the same two things `HarnessFactory.of` takes.
2. **Usage is saved only for the summarizer we supply.** `Summarizer` returns a `String`, so one that an application writes has no way to report usage. Its rows say that usage was not reported.

## Decided here, where the spec left it open

- **`lastInput` and `shownFrom`** come from the last call that the model answered or asked for actions in, or whose size was reported, if its size was reported: a call that failed after a cut would otherwise make the next turn cut again. A refusal with no size is passed over like a failure, since some vendors refuse a prompt with no usage. If its size was not reported, or there is no such call, turns are counted: `lastInput` is empty, and `shownFrom` is that of the last call of all. (Until the review of Task 8 it was always the last call with a size, so a vendor that stopped reporting sizes stopped all cutting.)
- **`shownFrom` is the oldest turn of the last unbroken stretch shown.** A turn left out breaks a stretch. One that was refused or is not over does not. So turns that were cut do not come back after a history with a gap, such as the first turn and then the newest.
- **`shownFrom` is the call's own turn when it showed no past.** So it is empty only before an agent's first call.
- **The line about earlier turns is added when any turn handed to the contributor was not shown.** Refused turns are never handed over, so leaving them out adds no line.
- **The line is recorded as a summary**, since that is where the model sees it. Its kind is `earlier-turns`.
- **The record's `ambient` holds what was said with the newest round of the turn.** Earlier rounds are in the records of the earlier calls.
- **Today's `tail` and `summarizedThrough` stay empty in the new harness.** The two new parts replace them.
- **`PastTurn.showing` refuses a turn that is not over, or that was refused.**
- **A contributor that breaks the rules is named in an ERROR log.** What a task throws is logged without its message, so the message alone would not be seen.
- **A summary module that has a lot to catch up on starts no new summary after 5 minutes,** saves what it has, and goes on after the next turn. An attempt is stopped at 10 minutes, and would otherwise lose everything each time.
- **All the module's sizes follow the limit:** kept whole, runs, and folding are each a quarter of it. "Long ago" is always at most 2,000 tokens.
- **A "long ago" that is too long counts as a failure.** The model is asked for at most 1,200 words, which leaves room.
- **The module measures a turn** at four characters to a token of its text, or at its reported size if that is larger. (Until the review of Task 8, only a turn with no reported size.)
- **The module has two tables.** The check that nobody else has saved needs a row for each agent.
- **Work after turns has a state machine of its own in the harness,** decided with James on 2027-01-01 while Task 5 was
  being built. Pawl shares ten places among all the work of an agent type, so slow summaries would have stopped turns.
  It also keeps the work to one at a time for an agent, so the module needs no claim.

## Global Constraints

- New public types in `org.jwcarman.nessy.harness` are only `HistoryContributor`, `SummariesContributor`, `PastTurns` and `PastTurn`. In `org.jwcarman.nessy.summaries` they are only `SummarizedHistory` and `Summarizer`. If the work seems to need another, stop and report NEEDS_CONTEXT.
- In `nessy-core` only the new `result` of a failed call is added. No rule changes.
- Nothing may change or delete a stored event or stored content.
- The model is never sent an agent id.
- No `@SuppressWarnings`, star imports, inline fully-qualified names, or mocking library. No `Thread.sleep` in tests.
- Tests are named in `snake_case` sentences, with `@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)`. Exception-assertion lambdas hold exactly one call that can throw. Assert that a collection isn't empty before an all-match or none-match on it.
- Tests that need Postgres are `@Tag("container")`. In `nessy-harness` they use `Harnesses`.
- Logs at INFO and above hold no inputs, answers, arguments, results, summaries or vendor's words.
- Javadoc says what is, in plain words. No history, no roads not taken.
- A changelog file that has been committed is never edited. A change is a new file.
- **The scoped build:** `./mvnw -q -T 4 -Dmaven.repo.local=/private/tmp/claude-501/s/661752700799/scratchpad/m2-rc -pl :nessy-harness -am test -Dnessy.excludedGroups=live`, with `:nessy-summaries` from Task 6 on. Never two Maven processes at once in this worktree. Check exit codes, never grep for success.
- **The controller runs the whole reactor after Task 1 and at the end.**
- Before each commit: `./mvnw -q -Dmaven.repo.local=<as above> spotless:apply license:format -pl <modules touched>`. Commit messages end with `Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>`. Nothing is pushed.

## Review Focus

1. A model call fails without a size right after a cut. The next turn starts the history at the same turn as before. (Task 2)
2. An agent's turns were all refused, or its last one was. Nothing breaks, the last turn that was not refused stays, and no line claims that turns are missing. (Tasks 2, 4)
3. The first attempt at a turn's first call fails and is made again. Both attempts show the same past. (Task 4)
4. Summaries are switched on for an agent with hundreds of old turns. Each round makes progress that is kept. (Task 8)
5. What a person wrote looks like one of our own lines in the text to be summarized. It is indented, so it cannot pass for one. (Task 7)

## Files

In `nessy-harness/src/main/java/org/jwcarman/nessy/harness/` unless a path is given; tests beside them in `src/test`.

| File | What it does |
|---|---|
| `…/backend/event/AgentEvent`, `…/engine/core/AgentCommand`, `AgentState` | the whole result of a failed call (Task 1) |
| `HistoryContributor`, `SummariesContributor`, `PastTurns`, `PastTurn` | public (Task 2) |
| `TurnEvents` | an agent's events, turn by turn, unread (Task 2) |
| `TurnSizes` | what each turn added, and the last size reported (Task 2) |
| `StoredPastTurns` | `PastTurns` over the stored events and content (Task 2) |
| `CappedHistory` | the default (Task 2) |
| `…/backend/event/InferenceRequestManifest` | two more parts (Task 3) |
| `CallRecords` | writes the record of a call, and reads the past back from one (Task 3) |
| `ShownPast` | the past as one turn is shown it (Task 3) |
| `Past` | asks the contributors, or the record (Task 4) |
| `nessy-summaries/` | the module (Tasks 6 to 8) |

---

### Task 1: Failed tool results are kept whole

**Files:**
- Modify: `nessy-backend/spi/…/backend/event/AgentEvent.java` (`ToolFailed`), `nessy-core/…/engine/core/AgentCommand.java` (`ToolOutcome.Failed`), `nessy-core/…/engine/core/AgentState.java:523`, `AgentTasks.java` (`call`)
- Test: `ToolEventKeyTest`, `AgentStateTest`, `StoredJsonTest`, `TellHarnessTest`

**Interfaces:**
- Produces: `AgentEvent.ToolFailed(Seq seq, TurnId turn, CallId callId, CallFailure kind, String message, Optional<PayloadRef> result, ObjectNode evidence, IdempotencyKey idempotencyKey)` and `AgentCommand.ToolOutcome.Failed(CallFailure kind, String message, Optional<PayloadRef> result, ObjectNode evidence)`. Each keeps a constructor with today's arguments, which means no result. So today's engine and the existing tests do not change.

- [ ] **Step 1: Write the failing tests.**

In `AgentStateTest`, a failed outcome with `Optional.of(PayloadRef.of("whole"))` is recorded with that reference. In `ToolEventKeyTest`, a null `result` becomes `Optional.empty()`, because events stored before have no such field. In `StoredJsonTest.events()`, a `ToolFailed` with a result is added beside the one without. In `TellHarnessTest`:

```java
@Test
void a_failed_result_is_kept_whole_while_the_model_reads_the_short_text() {
  // the tool returns new ToolResult(call.id(), List.of(new Block.Text("x".repeat(5_000)), PICTURE), true)
  var failed = the only AgentEvent.ToolFailed of the agent;
  assertThat(contents.get(agent, List.of(failed.result().orElseThrow())).values())
      .containsExactly(List.of(new Block.Text("x".repeat(5_000)), PICTURE));
  assertThat(failed.message()).hasSizeLessThanOrEqualTo(1_000);
  assertThat(what the model was shown for the call).isEqualTo(failed.message());
}

@Test
void a_failure_with_nothing_in_it_refers_to_nothing()   // result() is empty for an empty content list
```

- [ ] **Step 2: Run them.** Expected: they do not compile, as `result` does not exist.
- [ ] **Step 3: Add the field** to both records, pass it on in `AgentState`, and in `AgentTasks.call` put `result.content()` when the result failed and the content is not empty. Say in the Javadoc of `ToolFailed` that `message` is what the model reads and `result` is the whole of what the tool returned, when it returned something.
- [ ] **Step 4: Run** the scoped build, then `-pl :nessy-engine -am test` the same way. Expected: exit 0.
- [ ] **Step 5: Commit:** `feat: a failed tool result is kept whole`

---

### Task 2: What a contributor sees, and the cap

Nothing uses these yet. Task 4 puts them to work.

**Files:**
- Create: `HistoryContributor`, `SummariesContributor`, `PastTurns`, `PastTurn`, `TurnEvents`, `TurnSizes`, `StoredPastTurns`, `CappedHistory`
- Modify: `Transcript.java`
- Test: `TurnSizesTest`, `CappedHistoryTest`, `StoredPastTurnsTest` (container), `TranscriptTest`

**Interfaces:**
- Produces the four public types exactly as the spec writes them, and:

```java
/** One turn's events, oldest first, the one that started it included. */
record TurnEvents(TurnId id, List<AgentEvent> events) {
  static List<TurnEvents> split(List<AgentEvent> events);
  boolean over();
  boolean refused();
  List<Call> calls();        // the events that hold a manifest, in order

  record Call(TurnId turn, Usage usage, InferenceRequestManifest manifest) {}
}

/** Sizes as the vendor reported them. */
record TurnSizes(Map<TurnId, OptionalInt> added, Optional<TurnId> shownFrom, OptionalInt lastInput) {
  static TurnSizes of(List<TurnEvents> turns);
}

final class StoredPastTurns implements PastTurns {
  StoredPastTurns(AgentType type, AgentId agentId, List<TurnEvents> turns, Transcript transcript);

  /** Ours or not, and whether it is shown differently. */
  record StoredPastTurn(...) implements PastTurn {}
}

// Transcript: one query for all of them; a turn under way comes back with no result
Map<TurnId, Turn> read(AgentId agentId, Collection<TurnEvents> turns);
```

`Transcript.read(AgentId, List<AgentEvent>)` and `turn(..)` stay, built on the new method. `Story` goes in Task 4.

Until Task 3 adds the manifest's history, `TurnSizes` cannot tell what a call showed. So Task 3's first step, adding the two components to `InferenceRequestManifest`, is done here instead, with the signature given there.

- [ ] **Step 1: Write the failing tests for `TurnSizes`,** from hand-made events:

| Test | Expect |
|---|---|
| `a_turn_adds_what_the_next_first_call_grew_by` | first calls 1,000 then 1,700, the second showing the same past plus the turn: 700 |
| `a_turn_after_which_the_past_changed_adds_what_its_own_calls_grew_by_and_its_answer` | calls 1,000 and 1,400, answer 50: 450 |
| `the_last_turn_is_measured_by_its_own_calls` | as above |
| `a_count_that_shrank_is_not_used` | the next first call is smaller: its own calls are used |
| `a_turn_whose_calls_reported_nothing_has_no_size` | empty |
| `a_call_that_reported_no_size_is_passed_over_for_the_last_one_that_did` | 120,000 showing from turn 1, then a failed call showing from turn 4: `lastInput` 120,000, `shownFrom` 1 |
| `where_nothing_ever_reported_the_last_call_says_where_the_past_began` | `lastInput` empty, `shownFrom` of the last call |
| `a_call_that_showed_no_past_began_with_its_own_turn` | `shownFrom` is that turn |

"The same past plus the turn" means: the same summaries by reference, and the same list of turns and differently shown turns, followed by this turn unchanged, or by nothing if this turn was refused. A run of turns stands for the turns that are over and not refused between its ends.

- [ ] **Step 2: Write the failing tests for `CappedHistory`,** with a small fake `PastTurns`:

```java
@Test
void below_the_cap_the_past_goes_on_from_where_it_began() {
  // ten turns of 100, last input 900, shown from turn 3
  assertThat(ids(capped(1_000).history(past))).containsExactly(3, 4, 5, 6, 7, 8, 9, 10);
}

@Test
void past_the_cap_it_is_cut_to_about_half() {
  // ten turns of 100, last input 1_050, shown from turn 1
  assertThat(ids(capped(1_000).history(past))).containsExactly(7, 8, 9, 10);
}
```

And: exactly at the cap nothing is cut; the last turn stays when it alone passes the cap; no turns gives no turns; with no size reported 40 stay 40 and 41 become the newest 20; a cut followed by a failed call without a size begins at the same turn again; a cap of 0 is an `IllegalArgumentException`; a WARN is logged when what is left after all the turns shown is still over the cap, and the cap is in it. `toString()` is `HistoryContributor.capped(1000)`, which Task 4's error shows.

- [ ] **Step 3: Write the failing container tests for `StoredPastTurns`:** refused turns and the one under way are not in `turns()`; `last(3)` of two turns gives two; `turn()` reads only its own content (count the statements with a `JdbcTemplate` that counts); `showing(other)` keeps the id and size and gives `other`; `showing` of a turn that is not over, or refused, is an `IllegalArgumentException`.
- [ ] **Step 4: Run them.** Expected: they do not compile.
- [ ] **Step 5: Implement.** The rule of the cap, which the tests do not fully fix:

```java
List<PastTurn> shown = turns from past.shownFrom() on, or all if it is empty;
if (past.lastInput().isEmpty()) {
  return shown.size() > 40 ? the newest 20 : shown;
}
int size = past.lastInput().getAsInt();
if (size <= cap) return shown;
int first = 0;
while (first < shown.size() - 1 && size > cap / 2) {
  size -= shown.get(first++).tokens().orElse(0);
}
return shown.subList(first, shown.size());
```

- [ ] **Step 6: Run the scoped build.** Expected: exit 0.
- [ ] **Step 7: Commit:** `feat: what a history contributor sees, and the cap`

---

### Task 3: The record of what was shown

**Files:**
- Modify: `nessy-backend/spi/…/InferenceRequestManifest.java` (its shape is done in Task 2), `Contents.java`
- Create: `ShownPast`, `CallRecords`, and a version resource that the build fills in, as `nessy-engine`'s `EngineVersion` does
- Test: `InferenceRequestManifestTest`, `StoredJsonTest`, `CallRecordsTest` (container)

**Interfaces:**
- Produces:

```java
// InferenceRequestManifest: two more components, after ambient
List<Section> summaries, List<ShownTurns> history

/** Turns shown one after another. A turn shown differently is a run of its own. */
record ShownTurns(TurnRange turns, Optional<PayloadRef> instead) {}   // instead: only for a run of one

/** The past as one turn is shown it. */
record ShownPast(List<Section> summaries, List<Shown> turns) {        // Varve's Section
  static final Section NOTE =
      new Section("earlier-turns", "Earlier turns of this conversation are not shown.");

  record Shown(TurnId id, Turn turn, boolean differently) {}

  List<Turn> history();
  boolean summarized();      // whether there is any section but the NOTE
}

// Contents
PayloadRef putDocument(AgentId agentId, JsonNode document);
JsonNode getDocument(AgentId agentId, PayloadRef ref);

final class CallRecords {
  CallRecords(Contents contents, Transcript transcript, TransactionTemplate transactions);
  InferenceRequestManifest write(AgentId agentId, InferenceContext shown, InferenceOptions options, ShownPast past, List<TurnEvents> turns);
  ShownPast past(AgentId agentId, InferenceRequestManifest manifest, List<TurnEvents> turns);
}
```

`InferenceRequestManifest` keeps a constructor with today's ten arguments, which leaves the two new lists empty, and a null list read from older JSON becomes empty. An `instead` on a run of more than one turn is an `IllegalArgumentException`.

- [ ] **Step 1: Write the failing tests.**

```java
@Test
void the_past_reads_back_as_it_was_shown() {
  // turns 1 to 6 are over, 4 was refused; shown: 2, 3, 5 shown differently, 6; one summary and the note
  assertThat(records.past(agent, manifest, turns)).isEqualTo(shownPast);
  assertThat(manifest.history()).extracting(run -> run.turns().from().value()).containsExactly(2L, 5L, 6L);
}
```

And: turns 1, 2, 5 and 6 with only 4 refused are two runs, since turn 3 was left out; turns 1, 2, 3, 5 with 4 refused are one run; writing the same call twice adds no row to `nessy_content`; options whose properties were put in another order give the same reference; a document asked for as content, or the other way around, is an `IllegalStateException`; the instructions, the tools with the tool choice, the options, the answer shape, the state sections and the newest round's ambient sections are each stored and can be read back.

- [ ] **Step 2: Run them.** Expected: they do not compile.
- [ ] **Step 3: Implement.** The fixed shapes: a document is stored as `{"document": …}` beside today's `{"blocks": …}`, so no column is needed. Tools are `{"offers":[{"name","description","arguments","output"?}],"choice"}` in the order offered. Options are `{"model","maxOutputTokens"?,"properties"}` with the properties sorted by name. A turn shown differently is stored as a document holding Varve's own JSON for a `Turn`. A section's content is one `Block.Text`. All the writes of one record are in one transaction.
- [ ] **Step 4: Run the scoped build,** and `-pl :nessy-engine -am test`. Expected: exit 0.
- [ ] **Step 5: Commit:** `feat: a record of what each model call was shown`

---

### Task 4: The contributors at work

The review of this task is on Opus: it decides what every model call is shown.

**Files:**
- Create: `Past`
- Modify: `HarnessConfig`, `ShownContext`, `AgentTasks` (`infer`), `HarnessFactory`, `Tables` or `AgentTasks`'s constructor, `Transcript` (remove `Story`)
- Test: `LongConversationTest` (container), `ShownContextTest`, `HarnessConfigTest`, `AgentTasksTest`

**Interfaces:**
- Consumes: everything Tasks 2 and 3 produce.
- Produces:

```java
// HarnessConfig
public HarnessConfig<I, F> history(HistoryContributor history);
public HarnessConfig<I, F> history(HistoryContributor history, SummariesContributor summaries);

final class Past {
  /** From the record of the turn's first call, if it has one. Otherwise the contributors are asked. */
  ShownPast of(AgentId agentId, TurnId active, List<TurnEvents> turns);
  StoredPastTurns turns(AgentId agentId, List<TurnEvents> turns);   // Task 5 uses it too
}

// ShownContext
InferenceContext of(AgentId agentId, TurnId turn, List<AgentEvent> events, ShownPast past, Turn active);
```

- [ ] **Step 1: Write the failing tests in `LongConversationTest`.** Its model reports sizes: `Usage.input` is the total length of what it was shown, and a turn's text sets its size. They cover the spec's proofs 1 to 6:

```java
@Test
void a_long_life_is_cut_to_half_and_grows_again_and_between_cuts_each_call_begins_as_the_last_did() {
  // 60 turns, cap small enough for at least three cuts
  for each pair of calls in a row:
    either the later context begins with everything in the earlier one (instructions, tools, summaries, history), or it is a cut
  assertThat(cuts).hasSizeGreaterThanOrEqualTo(3);
  for each cut: assertThat(size after it).isLessThanOrEqualTo(cap / 2 + largest turn);
}
```

| Test | Expect |
|---|---|
| `a_turn_that_passes_the_cap_partway_is_not_cut_until_it_is_over` | five tool rounds over the cap: every call of the turn has the same history; the next turn's is shorter |
| `a_restart_in_the_middle_of_a_turn_shows_the_same_past` | the turn waits for an approval; a new factory has a contributor that returns nothing; the call after the approval shows the same summaries and history as the first |
| `a_first_call_that_fails_and_is_made_again_shows_the_same_past` | the contributor is asked once |
| `both_contributors_see_one_view_of_the_database` | another connection commits a row between the two: both read the count from before. They read through a `JdbcClient` on the factory's `DataSource` |
| `a_record_is_enough_to_rebuild_the_call` | for every call of a life with cuts, tools, knowledge that changes in a turn, and a turn shown differently: the context rebuilt from records, events and stored content equals the one the model got |
| `a_model_that_reports_no_sizes_has_its_turns_counted` | turn 42 is shown 20 turns |
| `the_line_is_there_only_when_turns_are_left_out` | no line before the first cut; the line after; no line when only a refused turn is missing; no line with a summaries contributor |
| `a_contributor_that_throws_fails_the_attempt_and_then_the_turn` | asked three times |
| `turns_out_of_order_or_twice_or_of_another_agent_are_refused` | the same, with an ERROR that says which |
| `only_the_turns_shown_are_read` | `last(1)` over 50 turns: the content read belongs to one past turn and the one under way |
| `a_tool_called_only_in_turns_left_out_is_offered_by_the_usual_rules` | a tool whose condition now says no is not offered; called in a shown turn, it is |
| `a_refuted_fact_is_told_of_for_the_turns_shown_and_with_summaries_for_all` | both halves |

In `HarnessConfigTest`, setting the history twice is an `IllegalArgumentException` whose message holds both contributors' `toString()`.

- [ ] **Step 2: Run them.** Expected: they do not compile.
- [ ] **Step 3: Implement.** In `infer`, in this order: split the events; `Past.of`; build the context; write the record; call the model; put the record on every outcome, the failed and retried ones included. `Past` runs the contributors in a `TransactionTemplate` of its own, read-only, at `ISOLATION_REPEATABLE_READ`. The model call and the writing of the record are outside it. The record is written before the model is called, so that no money is spent on a call that cannot be recorded.

`ShownContext` takes the turns the facts are told for from the past: all turns that were not refused if `past.summarized()`, and otherwise the turns shown, and always the one under way.

- [ ] **Step 4: Change `ShownContextTest` to the new signature** without changing what any test expects. Remove `Transcript.Story`.
- [ ] **Step 5: Run the scoped build.** Expected: exit 0.
- [ ] **Step 6: Commit:** `feat: contributors choose what the model sees of the past`

---

### Task 5: Work after a turn

**Files:**
- Modify: `AgentTask`, `Reports`, `PawlCore`, `AgentTasks`, `RunningTellHarness`, `HarnessFactory`
- Test: `PawlCoreTest`, `AgentTasksTest`, `StoredJsonTest`, `AfterTurnTest` (container)

**Interfaces:**
- Consumes: `Past.turns`.
- Produces: `AgentTask.AfterTurn()`, saved as `after-turn`; `Reports(boolean answer, boolean story, boolean summaries)`.

- [ ] **Step 1: Write the failing tests.** In `PawlCoreTest`: a turn that ends, in every way one can, plans `AfterTurn` after `TakeNext` if `summaries` is true, and not otherwise. In `AgentTasksTest`: its policy is `TaskPolicy.once(timing.attempt())`. In `AfterTurnTest`, the spec's proof 8 and what goes with it:

| Test | Expect |
|---|---|
| `it_is_given_the_turns_that_are_over_and_runs_in_no_transaction` | the turn that just ended is last in `turns()`; `TransactionSynchronizationManager.isActualTransactionActive()` is false |
| `one_that_throws_disturbs_nothing_and_is_not_tried_again` | the next two turns answer; it was called once per turn; one WARN per failure, without the exception's message |
| `one_that_hangs_does_not_hold_up_the_next_turn` | it waits on a latch; the next turn answers meanwhile |
| `a_harness_without_summaries_plans_no_such_task` | no `after-turn` task in `pawl_task` |

- [ ] **Step 2: Run them.** Expected: they do not compile.
- [ ] **Step 3: Implement.** Giving up is a WARN: `"{}/{}: the summaries contributor did not finish after a turn: {}"`, with `why(abandoned)`.
- [ ] **Step 4: Run the scoped build.** Expected: exit 0.
- [ ] **Step 5: Commit:** `feat: a summaries contributor can work after a turn`

---

### Task 5b: Its own state machine

**Files:**
- Create: `AfterTurns` (the rules: states, commands, events, task), `AfterTurnWork` (the task handler)
- Modify: `AgentTasks`, `RunningTellHarness`, `SummariesContributor` (Javadoc)
- Test: `AfterTurnsTest`, `AfterTurnTest` (container), `AgentTasksTest`, `StoredJsonTest`

**Interfaces:**
- Produces a second Pawl state machine for each agent type that has a summaries contributor, with the agent's id as the instance id. All of it is package-private.

| State | Command | Event | Next | Task |
|---|---|---|---|---|
| `Idle` | `TurnEnded` | `Began` | `Working(false)` | `Work` |
| `Working(false)` | `TurnEnded` | `AnotherEnded` | `Working(true)` | |
| `Working(true)` | `TurnEnded` | ignored | | |
| `Working(true)` | `Finished` | `Began` | `Working(false)` | `Work` |
| `Working(false)` | `Finished` | `Stopped` | `Idle` | |
| `Idle` | `Finished` | ignored | | |

- Its name is the agent type's, a space, and `after turns`, with `tasksAtOnce(5)`. An agent type may hold spaces, so one that ends in ` after turns` is an `IllegalArgumentException` when its harness is made. Otherwise it could share a name with another type's work.
- `Work` is `TaskPolicy.once(timing.attempt())`. It calls the contributor as Task 5 does, outside any transaction, and then tells `Finished`. Given up, it logs Task 5's WARN and tells `Finished` too, so an agent is never stuck in `Working`.
- `AgentTask.AfterTurn` only tells this machine `TurnEnded`. So it takes a moment, and its policy becomes the one that `TakeNext` has, since a lost one would be missed. Telling twice costs at most one call more.

- [ ] **Step 1: Write the failing tests.** In `AfterTurnsTest`, a row for each row of the table. In `StoredJsonTest`, every state, command, event and task. In `AfterTurnTest`, besides what is there:

| Test | Expect |
|---|---|
| `many_that_hang_do_not_hold_up_any_turn` | twelve agents of one type each end a turn while all calls hang: exactly five calls are made, every agent answers a second turn; once released, each of the twelve is called |
| `it_runs_one_at_a_time_for_an_agent_on_two_servers` | two factories, ten turns of one agent, calls that overlap are counted: never more than one |
| `turns_that_end_meanwhile_cause_one_more_call` | the first call waits while three turns end; after it, one call, which sees all four turns |
| `one_that_throws_is_followed_by_the_next` | the call after it is made when the next turn ends |
| `one_cut_off_by_its_time_is_followed_by_the_next` | with a short attempt time |

- [ ] **Step 2: Run them.** Expected: they do not compile.
- [ ] **Step 3: Implement.** The machine is started before the agents' own and closed after it.
- [ ] **Step 4: Run the scoped build.** Expected: exit 0.
- [ ] **Step 5: Commit:** `feat: work after turns has its own state machine`

---

### Task 6: The module, and where summaries are kept

**Files:**
- Create: `nessy-summaries/pom.xml`, with `nessy-harness`, `varve-core`, `spring-jdbc`, `migratory-spring-boot-starter` and `slf4j-api`, and for tests what `nessy-harness` uses for Postgres
- Modify: root `pom.xml` (module after `nessy-harness`), `nessy-coverage/pom.xml`
- Create: `nessy-summaries/src/main/resources/META-INF/migratory.properties` (`name=nessy-summaries`), `…/summaries/db/changelog.xml`, `…/db/changes/0001-create-tables.xml`
- Create: `nessy-summaries/src/main/java/org/jwcarman/nessy/summaries/SummaryStore.java`
- Test: `SummaryStoreTest` (container)

**Interfaces:**
- Produces:

```java
/** A summary and the turns it covers, both ends included. */
record Written(TurnId from, TurnId through, String text, Usage usage) {}   // nessy-api's Usage

/** The timeline: what is shown now, oldest first. The version goes up by one each time it is saved. */
record Timeline(List<Written> summaries, long version) {
  Optional<TurnId> through();
}

final class SummaryStore {
  SummaryStore(JdbcTemplate jdbc, TransactionTemplate transactions);
  Timeline read(AgentType type, AgentId agentId);

  /** Nothing is saved, and the answer is false, if somebody has saved since it was read. */
  boolean save(AgentType type, AgentId agentId, Timeline read, List<Written> summaries, Optional<Written> fold);
}
```

Tables: `nessy_summarized(agent_type, agent_id, version)`, keyed by type and id, and `nessy_summary(id, agent_type, agent_id, from_turn, through_turn, body BYTEA, model, input_tokens, output_tokens, cache_read_tokens, cache_write_tokens, reasoning_tokens, folded_into, written_at)`, with an index on type, id and from_turn. Counts that were not reported are null. An agent with no row is at version 0.

- [ ] **Step 1: Write the failing tests:** what is saved reads back in order, usage included; a fold replaces the summaries it covers in the timeline, and their rows are still there with `folded_into` set; summaries saved together with a fold that covers some of them read back right; `save` with a timeline that somebody else has saved over returns false and adds nothing, for a first save and a later one, and for a fold alone; of 20 threads that save over the same timeline one succeeds; a reader never sees the summaries of one version with the number of another; two types with one agent id do not mix.
- [ ] **Step 2: Run them.** Expected: the module does not exist, then it does not compile.
- [ ] **Step 3: Implement.** `save` is one transaction. It raises the version first, in one statement that changes no row if the version is not the one read, and stops there if none changed; then it adds the summaries, adds the fold, and points the rows it covers at it. `read` is one statement, so that it is right at any isolation level.

- [ ] **Step 4: Run the scoped build** with `-pl :nessy-summaries`. Expected: exit 0.
- [ ] **Step 5: Commit:** `feat: nessy-summaries, and where summaries are kept`

---

### Task 7: Writing a summary

It needs nothing from Task 6 but the module.

**Files:**
- Create: `Summarizer` (public), `ProseWriter`, `TurnText`, and `Writing`, which is what the module uses inside
- Test: `TurnTextTest`, `ProseWriterTest`

**Interfaces:**
- Produces `Summarizer` as the spec writes it, and:

```java
/** A summarizer that also says what it used. */
interface Writing {
  Text summarize(List<PastTurn> turns);
  Text fold(List<String> older);

  record Text(String text, Usage usage) {}

  static Writing of(Summarizer summarizer);      // its usage is Usage.unreported()
}

final class ProseWriter implements Writing {
  ProseWriter(InferenceProvider provider, InferenceOptions options);   // validates the options
}

final class TurnText {
  static String of(List<Turn> turns);
}
```

- [ ] **Step 1: Write the failing tests for `TurnText`.** The expected text for one turn with a call that worked and one that failed:

```
user: Pay INV-7.
    assistant: I already did.
assistant: Let me look.
assistant did: read_invoice({"number":"INV-7"}) -- succeeded: 410.00 EUR
assistant did: pay_invoice({"number":"INV-7"}) -- failed: Not done: too much
assistant: I could not pay it.
```

The second line is part of what the user wrote. And: a picture is `[image/png "scan.png"]`, or `[image/png]` with no name; a call and its result are each one line of at most 255 characters with the middle dropped, whatever line breaks they hold; a turn that failed ends with `(the assistant could not answer)`; vendor data is left out. Any line break that `\R` matches starts an indented line.

- [ ] **Step 2: Write the failing tests for `ProseWriter`,** with a scripted provider: one message, no tools, no history; the instructions are today's `ProseSummarizer.PROMPT` word for word; the message is the text, a blank line, and `Write the record of everything above now.`; the usage is passed on; a blank, truncated, refused or failed result is an `IllegalStateException`, and its message holds none of the text.
- [ ] **Step 3: Run them.** Expected: they do not compile.
- [ ] **Step 4: Implement.** `nessy-summaries` must not depend on `nessy-engine`, so the prompt is copied. The prompt for a fold:

```
You are given the records of several earlier parts of one long conversation, oldest first. Write one
shorter record that will be shown in place of them. It is the only trace of them that is kept in view.

Use at most 1,200 words. Keep it in order of time. Keep what may still matter: who people are, what was
decided and why, promises not yet kept, questions still open, and the exact names, numbers, identifiers
and dates that go with them. Leave out what is settled and has no bearing on anything later. Do not
describe the conversation as a conversation.
```

Its message is the records with a blank line between them, and the same closing line.

- [ ] **Step 5: Run the scoped build.** Expected: exit 0.
- [ ] **Step 6: Commit:** `feat: writing a summary, and folding several`

---

### Task 8: The timeline

The review of this task is on Opus: two writers, and turns that must be covered exactly once.

**Files:**
- Create: `SummarizedHistory` (public), `Timelines`, which holds the rules
- Test: `TimelinesTest`, `SummarizedHistoryTest` (container), `PublicTypesOnlyTest`

**Interfaces:**
- Consumes: Tasks 4 to 7.
- Produces:

```java
public final class SummarizedHistory {
  public static SummarizedHistory with(DataSource dataSource, PlatformTransactionManager transactions, InferenceProvider provider, InferenceOptions options);
  public SummarizedHistory limit(int tokens);               // a copy with another limit
  public SummarizedHistory summarizer(Summarizer summarizer);
  public HistoryContributor history();
  public SummariesContributor summaries();
}
```

- [ ] **Step 1: Write the failing tests for the rules** in `TimelinesTest`, which needs no database. With a limit of 1,000, so 250 is kept whole, 250 is a run and 250 is when to fold:

| Given | Expect |
|---|---|
| ten turns of 100, as in the rows below; last input 1,001, nothing summarized | runs 1–2, 3–4, 5–6, 7–8; 9 and 10 stay |
| last input 1,000 | nothing |
| last input 1,001, shown from turn 1, summarized through 6 | nothing: the call was made before those summaries were saved |
| last input 600, summarized through 6, shown from 9 | one run, 7–8: they were left out and are not summarized |
| a turn of 400 among small ones | it is a run of its own |
| one turn of 5,000 | nothing: the last turn stays |
| summaries of 90, 90 and 90 tokens | the first two are folded: the oldest until they make up half, and at least two |
| summaries of 80, 80 and 80 tokens | nothing is folded |
| history with last input 2,001, nothing summarized | cut by `HistoryContributor.capped(2_000)`, and the line is in the summaries |
| the same, but shown from a turn already summarized | not cut |

The line is `new Section("earlier-turns", "Some turns between these summaries and what follows are not shown.")`, last among the summaries. A summary is `new Section("summary", text)`.

- [ ] **Step 2: Write the failing container tests** for the spec's proofs 9 to 12, with a scripted model that reports sizes and a summarizer that writes which turns it was given:

```java
@Test
void over_a_long_life_every_turn_is_covered_exactly_once_in_every_call() {
  // 300 turns, at least three folds
  for each call: the turns its summaries name, followed by those in its history and the one under way,
      are 1, 2, 3 … without a gap or a repeat
}
```

| Test | Expect |
|---|---|
| `a_turn_that_starts_while_summaries_are_written_causes_no_second_round` | the summarizer waits on a latch through a whole turn; each turn is given to it once |
| `two_servers_that_finish_turns_of_one_agent_at_once_summarize_no_turn_twice` | two factories over 100 turns; the rows not folded cover each turn once |
| `while_summaries_fail_turns_are_left_out_at_twice_the_limit_and_a_later_success_fills_the_gap` | the line appears, then goes; every turn is covered again |
| `summaries_written_before_the_one_that_failed_are_saved` | runs 1 and 2 saved, 3 is tried again after the next turn |
| `a_blank_summary_is_a_failure` and `a_long_ago_of_more_than_2000_tokens_is_a_failure` | nothing saved of it; a WARN |
| `an_old_agent_is_caught_up_with_a_piece_at_a_time` | 200 turns from before; a round that runs out of its time, set by a package-private constructor, saves what it has; later rounds finish |
| `the_limit_is_logged_at_startup` | one INFO with the limit, when `history()` is called |

`PublicTypesOnlyTest` walks the module's `target/classes` and holds that every class is under `org/jwcarman/nessy/summaries`. The compiler does the rest, since everything else in the harness is package-private. It also holds that `nessy-engine`'s `ProseSummarizer` cannot be loaded.

- [ ] **Step 3: Run them.** Expected: they do not compile.
- [ ] **Step 4: Implement.** What is due after a turn:

```java
boolean current = through.isEmpty() || shownFrom > through;
boolean leftOut = some turn after through is before shownFrom;
if (!current || !(lastInput > limit || leftOut)) return nothing;
// of the turns from shownFrom on, keep the newest whose sizes add up to at most limit / 4, and always the last one;
// the rest are due
```

`afterTurn` reads the timeline, works out what is due, writes, folds, and saves once. If the save finds that somebody else has saved, what was written is dropped, with an INFO. It logs one WARN with the kind of exception if something failed, and never the message. In `history()`, the cut by rule 7 applies only if the last call is current. Both contributors read the timeline through a `JdbcTemplate` on the `DataSource` they were given, so they join the harness's transaction.

- [ ] **Step 5: Run the scoped build.** Expected: exit 0.
- [ ] **Step 6: Commit:** `feat: a timeline of summaries that covers every turn`

---

### Task 9: A live test, and what the documents say

**Files:**
- Create: `nessy-summaries/src/test/java/org/jwcarman/nessy/summaries/AnthropicSummariesTest.java`
- Modify: `CHANGELOG.md`, the spec

- [ ] **Step 1: Write the live test,** `@Tag("live")`, skipped without `-Dnessy.live.anthropic.model`, with the key where Anthropic's SDK looks for it, as `AnthropicModelTest` does. With a limit of 4,000, an agent is told in its first turn that the customer is Wilhelmina Okonkwo-Price of account 88-4471. Turns about other things follow until that turn is summarized and no longer in the history that the model is shown. Then it is asked for the name and the account number. Assert that both are in the answer, and that the first turn was not shown whole in that call. Print the usage of every call, summaries included: model, input, output, cache read, cache write and reasoning.
- [ ] **Step 2: Check that it is skipped** in the scoped build. **The controller does not run it:** it costs money and needs James's key. James is given the command.
- [ ] **Step 3: Write the changelog entries** under Unreleased: contributors and the cap, the record of each call, failed results kept whole, `nessy-summaries`.
- [ ] **Step 4: Update the spec:** its status, and what building it showed.
- [ ] **Step 5: Commit:** `docs: long conversations, as built`

## Models

| Task | Implementer | Review |
|---|---|---|
| 1, 2, 3, 5, 6, 7, 9 | Sonnet | Sonnet |
| 4, 5b, 8 | Sonnet | Opus |
| The whole branch | | Opus |

Small re-reviews of fixes are on Haiku, but never for Tasks 4, 5b and 8.
