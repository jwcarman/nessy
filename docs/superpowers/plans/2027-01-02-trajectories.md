# Trajectories: Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Every turn leaves a row with the path it took, `TurnEnded` tells listeners that path, and an application can label its inputs again.

**Architecture:** One class in `nessy-harness` folds a turn's saved events with `nessy-core` and gives everything known of its path. The event and the row are both made from it. The row is written by a Pawl task of its own, planned when the turn ends.

**Tech Stack:** Java 25, Pawl 0.4.0, Spring JDBC, Liquibase through Migratory, Postgres, JUnit, AssertJ, Awaitility.

**Spec:** `docs/superpowers/specs/2027-01-02-trajectories-design.md`

## Global Constraints

Those of `2027-01-01-harness-builder.md`. Also:

- In `nessy-core`, names only. The states, the fold, the saved JSON and the bytes that are hashed stay as they are.
- New public names are these and no others: `Fingerprint`, `Trajectory.Round`, `Trajectory.Call`, `Trajectory.CallOutcome`, and `inputLabel` on `HarnessBuilder.Settings`. All else is package-private.
- The tables are `nessy_agent_turn` and `nessy_known_trajectory`, with the columns, types, keys and index that main gives them.
- A label is at most 256 characters, cut by `Stringifier.dropTail(256)`.
- Nothing is saved or logged of the input, arguments, results or answer. A failure is logged by its class.
- No span tags. They come with `.observations(registry)`.
- No timers, waiting loops or limits around a database that is slow or fails. Pawl tries the task again.

## Review Focus

- The task runs again after its transaction was committed: the row is there once, and is still marked new.
- Two agents of one type end their first turn on the same path at the same moment: exactly one row is marked new.
- An input that cannot be used ends its turn with no model call: it has a row, and `TurnEnded` has a path with no rounds.
- A turn ended long ago is read from a history with many turns after it: the row is that turn's, not the last one's.
- A label or a tool name holds a NUL or half of a surrogate pair, which Postgres refuses: the row is saved all the same.

Each has its test in the task that owns the code.

---

### Task 1: The names

**Files:**
- Create: `nessy-api/src/main/java/org/jwcarman/nessy/api/Fingerprint.java`, and `FingerprintTest` from what is now `TrajectoryTest`
- Modify: `nessy-api/src/main/java/org/jwcarman/nessy/api/Trajectory.java`, `TrajectoryTest`
- Modify: `nessy-core/.../engine/core/TurnTrajectory.java` (return type and Javadoc of `fingerprint`), `AgentStateTrajectoryTest` and any other test that names the type
- Delete: `nessy-core/.../engine/core/TurnRecorder.java`, and `micrometer-observation` in `nessy-core/pom.xml`, which only it used
- Delete in `nessy-backend/spi`: `turn/AgentTurn.java`, `turn/AgentTurns.java`, `turn/AgentTurnTest.java`, `DirectBackend.java`, `QueuedBackend.java`. Delete nothing else there.

**Interfaces:**
- Produces:

```java
public record Fingerprint(short version, String hash) {}   // validated as Trajectory is today

public record Trajectory(List<Round> rounds, TurnOutcome outcome, Fingerprint fingerprint) {
  public record Round(List<Call> calls) {}                  // copied; not empty
  public record Call(ToolName tool, CallOutcome outcome) {}
  public enum CallOutcome { SUCCESS, FAILED, DENIED }
}

public static Fingerprint fingerprint(State state, TurnOutcome outcome)   // TurnTrajectory
```

- [ ] **Step 1: Write the failing tests.** In `TrajectoryTest`:
  - `a_trajectory_keeps_its_own_copy_of_the_rounds`: changing the lists it was made from changes nothing.
  - `a_round_without_a_call_is_refused`: `IllegalArgumentException`.
  - `a_trajectory_may_have_no_rounds`.
  - `a_trajectory_is_written_to_json_and_read_back`: with `JsonMapper.builder().build()`, equal after the round trip.

  `FingerprintTest` keeps the three checks of the hash under the new name.
- [ ] **Step 2: Run them, and see them fail to compile.** `./mvnw -q -pl :nessy-api test`
- [ ] **Step 3: Make the change, and the deletions.** The Javadoc of `Trajectory` says what is left out, and that the order of calls within a round says nothing.
- [ ] **Step 4: Run** `./mvnw -q -pl :nessy-core,:nessy-backend-spi,:nessy-harness -am clean test`. Expected: exit 0. `clean` matters, as a stale class would hide a leftover use.
- [ ] **Step 5: Commit** `refactor!: a trajectory is the path, and its hash is a fingerprint`

### Task 2: What `TurnEnded` says

**Files:**
- Create: `nessy-harness/.../harness/EndedTurn.java`, `EndedTurnTest.java`
- Modify: `TurnEvent.java`, `AgentTasks.java` (`DeliverOutcome`), `RunningTellHarness.java` (`endAsUnusable`), and every test that makes a `TurnEnded`, in `nessy-narration-odyssey` too
- Test: `TurnEventTest`, `ListenerTest`, `NestedSubagentTest`

**Interfaces:**
- Consumes: Task 1's types.
- Produces:

```java
/** What a turn that is over did, worked out from its saved events. */
record EndedTurn(
    TurnId turn, Seq endingSeq,
    Instant arrivedAt, Instant startedAt, Instant endedAt,
    String label, Trajectory trajectory, String json,
    int modelCalls, int modelRetries) {

  /** @throws IllegalStateException if the history holds no such turn, or it is not over */
  static EndedTurn of(List<Recorded<AgentEvent>> history, TurnId turn)

  /** The path of a turn that made no calls. */
  static Trajectory withoutCalls(TurnOutcome outcome)
}

record TurnEnded(TurnId turnId, Trajectory trajectory) implements TurnEvent {}
```

How `of` works: take the events from this turn's `TurnStarted` up to the one for which `TurnTrajectory.endingOf` is present. Fold all but the last onto `AgentState.idle(Seq.NONE)`. The state is then `AgentState.Inferring`, and its `trajectory()` and `stats()` give the rest. As in the deleted `TurnRecorder`, `modelCalls` is taken after `TurnTally.after(stats, ending)`, and `modelRetries` is `State.retries()`. `endedAt` is the ending's `Recorded.at()`. `json` is `TurnTrajectory.json`.

- [ ] **Step 1: Write the failing tests.** `EndedTurnTest`, over histories made by `PawlCore` or from `Stories`:
  - `a_path_has_the_hash_main_gives_it`. Rounds: `update_plan` and `days_until` together, then `update_plan`, then `send_email`, then `update_plan`, all succeeding, and answered. Hash: `9d3f150c41316fbff71edac6211bc6bf266d40a7039f9edd854bf68337895ed5`. In the first round `days_until` comes first. This hash was worked out apart from the Java, from the encoding main documents.
  - `a_turn_without_calls_that_failed`: no rounds, hash `c23f52a580e4d606ecc32d31180b7da43c238a394154f0aebfbfbd565fcb3feb`. `withoutCalls(FAILED)` equals it.
  - `a_failed_call_and_a_denied_call_are_told_apart`.
  - `every_way_to_end_has_its_outcome`: a parameterized test of the five.
  - `a_retried_model_call_is_counted_and_is_not_on_the_path`: 2 calls, 1 retry, no rounds.
  - `an_earlier_turn_is_read_from_a_history_that_went_on`: of three turns with different paths, the second.
  - `a_turn_that_is_still_open_is_refused`.
- [ ] **Step 2: Run** `./mvnw -q -pl :nessy-harness -am test -Dtest=EndedTurnTest -Dsurefire.failIfNoSpecifiedTests=false`, and see it fail to compile.
- [ ] **Step 3: Write `EndedTurn`, and run it green.**
- [ ] **Step 4: Write the failing tests of the event.**
  - `TurnEventTest`: `no_event_but_a_delta_carries_content` also allows `Trajectory.class`, and the JSON round trip covers a `TurnEnded` with two rounds, alone and in a `SubagentEvent`.
  - `ListenerTest.the_end_of_a_turn_says_the_path_it_took`: two calls in one round, one of them denied.
  - `ListenerTest.the_end_of_a_turn_whose_input_cannot_be_used_says_it_failed`: no rounds, `FAILED`.
  - `NestedSubagentTest`: the parent's listener hears the subagent's path, and not its own.
- [ ] **Step 5: Make the event carry it.** In `DeliverOutcome`, hand the event to `Audience.tellAfterCommit`, which makes it only if somebody listens, and whose failures reach nobody. First confirm that no transaction is open there, so that it is still told before the delivery. In `endAsUnusable`, use `withoutCalls(FAILED)`, which reads nothing.
- [ ] **Step 6: Run** `./mvnw -q -pl :nessy-harness,:nessy-narration-odyssey -am test -Dnessy.excludedGroups=live`. Expected: exit 0.
- [ ] **Step 7: Commit** `feat!: the end of a turn says the path it took`

### Task 3: The row

**Files:**
- Create: `TurnRows.java`, `TurnRowsTest.java`, `TrajectoryTest.java` in `nessy-harness`
- Create: `nessy-harness/src/main/resources/org/jwcarman/nessy/harness/db/changes/0007-create-agent-turn.xml`, and its `include` at the end of `changelog.xml`
- Modify: `AgentTask.java`, `PawlCore.java`, `AgentTasks.java`, `Tables.java`, `HarnessFactory.java`
- Test: `PawlCoreTest`, `AgentTasksTest`, `StoredJsonTest`, `CrashTest`, `DeliveryTest`, `EncryptionTest`, `SchemaTest`

**Interfaces:**
- Consumes: `EndedTurn.of`.
- Produces:

```java
/** Save the row of a turn that is over. */
record RecordTurn(TurnId turn) implements AgentTask {}      // saved as "record-turn"

final class TurnRows {
  TurnRows(JdbcOperations jdbc, AgentType type, TransactionTemplate transactions)
  void save(AgentId agentId, EndedTurn turn)
}
```

`save`, in one transaction: first `nessy_known_trajectory`, then `nessy_agent_turn`, both `ON CONFLICT DO NOTHING`. The turn is new if the first statement stored a row. The JSON is given as `CAST(? AS JSONB)`. In the label, a NUL and half of a surrogate pair become U+FFFD, as main's `TurnRecorder.columnSafe` does (`git show main:nessy-engine/src/main/java/org/jwcarman/nessy/engine/core/TurnRecorder.java`).

The change set is main's two tables and the index, with their comments changed to say that a task writes them. Read it with `git show main:nessy-backend/jdbc/src/main/resources/org/jwcarman/nessy/backend/jdbc/db/changes/0001-create-tables.xml`. Give the change sets ids that begin `nessy-harness-create-`.

`PawlCore` plans it for every ending, after `TakeNext` and before `AfterTurn`. Its policy is `untilDone`, as for `DeliverOutcome`. Given up on, it is logged as an error that names the agent and the turn.

- [ ] **Step 1: Write the failing tests of the table.** `TurnRowsTest`:
  - `a_row_says_what_the_turn_did`: every column, for a turn with two rounds, one failed and one denied call and one retry.
  - `the_first_turn_on_a_path_is_new_and_the_next_is_not`, `the_same_path_under_another_label_is_new`, `and_so_it_is_for_another_type`.
  - `a_turn_saved_twice_has_one_row_which_is_still_new`.
  - `of_two_turns_at_once_on_a_new_path_exactly_one_is_new`: two threads, both inside `save` before either commits.
  - `a_label_and_a_tool_name_that_postgres_cannot_hold_are_saved`: a NUL and a lone surrogate in each.
- [ ] **Step 2: See them fail, write the change set and `TurnRows`, and run them green.**
- [ ] **Step 3: Write the failing tests of the task.**
  - `PawlCoreTest`: the plans are `DELIVER, NEXT, RECORD`, and with summaries `DELIVER, NEXT, RECORD, AFTER`.
  - `TrajectoryTest.every_turn_leaves_a_row_with_nothing_set_up`: a told, an asked and a subagent harness, with no listener.
  - `TrajectoryTest.the_row_and_the_event_say_the_same`.
  - `TrajectoryTest.an_input_that_cannot_be_used_leaves_a_row`: `FAILED`, no rounds.
  - `CrashTest.after_a_turn_ended_but_before_its_row_was_saved_the_next_server_saves_it`, beside the one for the outcome.
  - `DeliveryTest.a_row_that_cannot_be_saved_holds_up_neither_the_outcome_nor_the_next_input`: make the insert fail through a `DataSource` of the test's own, as `CommittedCalls` does. Do not touch the shared tables.
  - `EncryptionTest.a_row_holds_nothing_that_was_said`: the row as text holds none of the markers put into the input, the arguments, the result and the answer. `RecordTurn` joins the names that `no_name_of_a_class_is_saved` checks.
  - `StoredJsonTest`: `RecordTurn` is saved and read back.
- [ ] **Step 4: See them fail, write the task, and run** `./mvnw -q -pl :nessy-harness -am test -Dnessy.excludedGroups=live`. Expected: exit 0. A test that counts an agent's open tasks may have to wait for one more.
- [ ] **Step 5: Commit** `feat: every turn leaves a row with the path it took`

### Task 4: Labels

**Files:**
- Create: `InputLabels.java`, `InputLabelsTest.java` in `nessy-harness`, ported from main (`git show main:nessy-engine/src/main/java/org/jwcarman/nessy/engine/harness/InputLabels.java`), package-private
- Modify: `HarnessBuilder.java`, `BuilderSteps.java` (`Chosen` with its `copy()` and `own(..)`, and the step), `RunningTellHarness.java`
- Test: `InputLabelsTest`, `HarnessBuilderTest`, `TrajectoryTest`, `AskedThenToldTest` or wherever an input that spoils the transaction is tested

**Interfaces:**
- Produces: `Settings<I, F> inputLabel(Stringifier<I> label)`, with the Javadoc of main's `QueuedHarnessConfig.inputLabel`, less what it says of "the story".

- [ ] **Step 1: Write the failing tests.**
  - `InputLabelsTest`: given; not given; throws, null and blank, each with the class name and one warning that has the type and not the message of what was thrown; two lines become one; 300 characters become the first 253 and `...`; an anonymous class has its full name.
  - `TrajectoryTest.a_row_has_the_label_of_its_input`, and `inputs_that_were_merged_have_the_label_of_the_merged_one`.
  - `a_label_that_spoils_the_transaction_ends_the_turn_as_the_renderer_does`: the label runs a statement that fails, and catches it.
  - `HarnessBuilderTest`: null is refused, and the last one given is used.
- [ ] **Step 2: See them fail, then build it.** In `start(..)`, ask for the label before the first `requireSound(..)`, which then covers it. `endAsUnusable` keeps the name of the input's class, as there is no input to label.
- [ ] **Step 3: Run** `./mvnw -q -pl :nessy-harness -am test -Dnessy.excludedGroups=live`. Expected: exit 0.
- [ ] **Step 4: Commit** `feat: an input can be given a label again`

### Task 5: The words, and the whole build

**Files:** `README.md`, `CHANGELOG.md`, `docs/concepts/trajectories.md`, the spec's status line, `ReadmeSamplesTest`

- [ ] **Step 1: README.** Where it shows `onTurnEnded`, show the path. Add a short part on the two tables, with one query that finds turns on new paths, and one on `inputLabel`. Every Java sample is in `ReadmeSamplesTest`.
- [ ] **Step 2: `docs/concepts/trajectories.md`.** Change only what is no longer so: a task saves the row just after the turn ends, `AgentTurns` is gone, `TurnEnded` carries the path, and the span tags are not there yet.
- [ ] **Step 3: CHANGELOG.** What is new, and that `Trajectory` changed its meaning.
- [ ] **Step 4: Format, then the whole build.** `./mvnw -q spotless:apply license:format`, then `./mvnw -q clean verify -Dnessy.excludedGroups=live`. Expected: exit 0, read from Maven itself and not from a command after it. Say how many tests ran.
- [ ] **Step 5: The web chat, live on the local model.** Ask the same kind of question twice, and then one that needs an approval, and deny it. Expected: three rows, of which the second is not new and the third has a `DENIED` call.
- [ ] **Step 6: Commit** `docs: trajectories in the new harness`

## Reviews

Tasks 1, 2, 4 and 5: Sonnet. Task 3: Opus, for the two statements under concurrency and the task that is done again. One final review of the branch since `b2ef38fbb`: Opus. Implementers: Sonnet throughout.
