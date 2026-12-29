# TellHarness First Slice Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** One `TellHarness`, end to end: Nessy's own core, run by Pawl, with Varve talking to the model.

**Architecture:** `nessy-core` holds today's state machine, moved and not changed. `PawlCore` is a thin Pawl `Decider` over it. `AgentTasks` performs an `AgentEffect`: asks the model, asks approvers, calls tools. `Contents` stores content, `Transcript` turns events back into Varve turns, `Backlog` feeds the next turn, and `TellHarnessFactory` puts them together.

**Tech Stack:** Java 25, Varve 0.1.0-SNAPSHOT, Pawl 0.2.0, codec 0.12.0 in `nessy-harness`, Jackson 3, Spring JDBC, Postgres, Migratory, JUnit 6, AssertJ, Awaitility, Mimeo.

**Spec:** `docs/superpowers/specs/2026-12-29-tell-harness-first-slice-design.md`

**What is there already:** `nessy-harness` holds an earlier version with its own rules. Its `AgentRules`, `AgentState`, `AgentEvent`, `AgentCommand`, `AgentTask`, `Action` go. Its `Backlog`, `RunningTellHarness`, `TellHarnessFactory`, `HarnessReplies`, `Bindings`, `Timing` and tests are kept and adapted.

## Global Constraints

- The core is moved, not improved. Only the two additions the spec names. Any other change the work seems to need: stop and report NEEDS_CONTEXT.
- Existing core tests are not edited, beyond what moving them to another module needs.
- Public types of `nessy-harness` are only those in "Public API". Everything else is package-private. Where `nessy-api` has a type, use it.
- No `@SuppressWarnings`, star imports, inline fully-qualified names, or mocking library. No `Thread.sleep` in tests except inside the process that is killed on purpose.
- Tests are named in `snake_case` sentences, with `@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)`, and grouped with `@Nested` where there are groups. Exception-assertion lambdas hold exactly one call that can throw.
- Tests that need Postgres are `@Tag("container")` and use `Mimeo.newDatabase()`. Tests that need a real model are `@Tag("live")`.
- Agent ids and type never leave Nessy. Nessy's own logs hold no arguments, content, results or vendor text: a refusal logs "The model refused.", a failed model call its kind at WARN and its reason at DEBUG.
- Javadoc says what is, in plain words. No history, no roads not taken.
- Scoped builds only, by artifact id: `./mvnw -q -pl :<module> -am test -Dnessy.excludedGroups=live`. Never two Maven processes at once in this worktree. Check exit codes, never grep for success. The whole reactor is run once, by the controller, at the end.
- Before each commit: `./mvnw -q spotless:apply license:format`. Commit messages end with `Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>`. Nothing is pushed.

## Public API

From `nessy-api`, as they are: `AgentType`, `AgentId`, `IdempotencyKey`, `Customizer`, `Awaited`, `Approver`, `ApprovalRequest`, `ApprovalResult`, `ReplyOutcome`, `TellOutcome`, `TurnPolicy`. In `org.jwcarman.nessy.harness`:

```java
public interface InputRenderer<I> { List<Block.InputContent> render(I input); static <I> InputRenderer<I> asString(); }   // Varve's Block
public interface Replies { ReplyOutcome approve(AgentType type, AgentId id, IdempotencyKey key, ApprovalResult result); }
public interface TellHarness<I> { TellOutcome tell(AgentId agentId, I input); }
public final class TellHarnessFactory implements AutoCloseable {
    static TellHarnessFactory of(DataSource dataSource, PlatformTransactionManager transactions);
    <I> TellHarness<I> create(AgentType type, Class<I> inputType, Customizer<TellHarnessConfig<I>> customizer);
    Replies replies();
    void close();
}
public final class TellHarnessConfig<I> {   // every method returns this
    instructions(String); inference(InferenceProvider, InferenceOptions); inputRenderer(InputRenderer<I>); turnPolicy(TurnPolicy);
    tools(ToolSource, Approver); tools(ToolSource, Approver, TaskPolicy); whenTurnEnds(BiConsumer<AgentId, Turn>);
}
```

## Review Focus

1. A model repeats a call id in one response. The core files calls by id, and Varve's `Exchange` would throw. It is a failed model call, logged at ERROR, and tried again. (Task 4)
2. `whenTurnEnds` keeps throwing. It is called again later, and the agent goes on to its next input. (Task 4)
3. A person answers an approval twice, after its deadline, or before the approver has returned `deferred()`. The tool runs at most once, and a late answer is `Ignored`. (Task 4)
4. An input that renders when told but not when its turn begins, renders to a list holding null, or can't be read back. The sender hears it or the input waits; it is never accepted and stranded, and never blocks later senders. (Task 4)
5. A late answer to the first model call of a turn arrives while the second is due. The core checks only the turn, so Pawl has to be what ignores it. (Task 3)

---

### Task 1: Move the core

**Files:** create `nessy-core/pom.xml` (`<module>nessy-core</module>` before `nessy-engine` in the root `pom.xml`; add it wherever `nessy-engine` is listed: `nessy-bom`, `nessy-coverage`). `git mv` from `nessy-engine` main: `engine/core/*` and `engine/agent/OutstandingAction`. From its tests: `engine/core/*`, and any helper they need, except a test that needs another part of the engine, which stays where it is. Packages do not change. `nessy-engine` depends on `nessy-core`.

- [ ] **Step 1:** Count the tests that run today in `nessy-engine`'s `core` package, from the Surefire report files.
- [ ] **Step 2:** Move. No line of a moved Java file changes.
- [ ] **Step 3:** `./mvnw -q -pl :nessy-core,:nessy-engine -am test`. The same number of core tests pass, now across the two modules.
- [ ] **Step 4:** Commit `refactor(core): the state machine has a module of its own`.

### Task 2: The two additions

**Files:** `AgentCommand`, `AgentState` in `nessy-core`; new tests `AgentStateRetryTest`, `AgentStateRefusalsTest`.

**Interfaces, produced:**

```java
/** A model call failed and is to be made again. */
record RetryInference(TurnId turn, FailedAttempt attempt, boolean answerOnly) implements AgentCommand
int AgentState.refusals()    // turns in a row that ended refused; Terminal answers 0
static AgentState idle(Seq at)    // unchanged: no refusals
```

- `RetryInference` in `Inferring` for its own turn: event `InferenceAttempted`, effect `Infer(turn, answerOnly)`. Everywhere else it is ignored, `Terminal` included.
- `refusals` is a component of `Idle`, `Inferring` and `AwaitingActions`. Each keeps a constructor without it, so no caller or test changes. `InferenceRefused` adds one. `InferenceAnswered` and `ActionsRequested` set it to zero. `InferenceFailed`, `InferenceAttempted` and `TurnStopped` leave it.

- [ ] **Step 1:** Write the tests: retry writes one event with its usage, asks again, keeps `answerOnly`, and counts in `TurnStats` and the trajectory; a retry for another turn is ignored; every line of the refusal rule; replaying the events gives the same count.
- [ ] **Step 2:** See them fail. **Step 3:** Implement. **Step 4:** `:nessy-core` and `:nessy-engine` pass, with no existing test edited.
- [ ] **Step 5:** Commit `feat(core): retry a model call, and count refusals`.

### Task 3: The core on Pawl

**Files:** in `nessy-harness`: create `PawlCore`, `StoredJson` (replaces `Json`); tests `PawlCoreTest`, `StoredJsonTest`. `nessy-harness` gains `nessy-api` and `nessy-core`. The old rules stay until Task 4, so everything compiles.

**Interfaces, produced:**

```java
sealed interface AgentTask {
  record Perform(AgentEffect effect)
  record ReportTurn(TurnId turn)
  record TakeNext() }
final class PawlCore implements Decider<AgentState, AgentCommand, AgentEvent, AgentTask>   // name the new task type PerformTask until Task 4 if the old AgentTask is in the way
  PawlCore(TurnPolicy policy, List<Duration> retryPauses)
final class StoredJson { static final CodecFactory CODECS }
```

- `initial()` is `AgentState.idle(Seq.NONE)`. `apply` is `state.apply(event)`. `decide` is `state.execute(command, policy, now)`, with each effect as a `Perform`. The `Infer` of a `RetryInference` is planned after the pause for the retry it is: `retryPauses` by the number of `InferenceAttempted` since the last other event is not known to the state, so use the turn's `trajectory().retries()`, capped at the last pause.
- An event that ends a turn (`TurnTrajectory.endingOf`) also plans `ReportTurn(turn)` and `TakeNext`. A `Terminal` state gets `ignore()` for `StartTurn` and `Terminate`, since Pawl calls the rules for whatever arrives.
- `StoredJson` round-trips every state, event and task, and Varve's content. The core has no Jackson annotations on its states and gets none: use mixins, and a key serializer for `Map<CallId, …>`.

- [ ] **Step 1:** `PawlCoreTest`, with `PawlFixture`: a turn with two calls, one approved and one denied; a retry with its pause; a turn stopped by its policy; `ReportTurn` and `TakeNext` after each of the five endings; a repeated answer changes nothing; and the engine's own check that replaying gives the same state.
- [ ] **Step 2:** `StoredJsonTest`: every arm of `AgentState`, `AgentEvent`, `AgentEffect` and `AgentTask`, found by reflection over the permitted subclasses so that a new arm fails the test.
- [ ] **Step 3:** One container test on a real Pawl machine for Review Focus 5: a model call whose first attempt answers after its second has, once the turn has gone round, is ignored.
- [ ] **Step 4:** Red, implement, green, commit `feat(harness): Nessy's core, run by Pawl`.

### Task 4: The harness on the core

**Files:** delete the old rules and the types `nessy-api` has; create `Contents`, `Transcript`, `Conversions`; adapt `AgentTasks`, `RunningTellHarness`, `HarnessReplies`, `Backlog`, `Bindings`, `TellHarnessConfig`, `TellHarnessFactory`; changelog; adapt every test.

Decisions:

- **Tables:** `nessy_backlog` gains `arrived_at TIMESTAMP WITH TIME ZONE`. `nessy_content(agent_type, agent_id, hash BYTEA, body BYTEA)`, primary key the first three. Edit the existing changeset: nothing has shipped.
- **`Contents`:** `PayloadRef put(AgentId, List<? extends Block>)`, content-addressed by SHA-256 of the bytes, insert or do nothing; `Map<PayloadRef, List<Block>> get(AgentId, Collection<PayloadRef>)` in one query. Content is stored before the command that points to it. A missing one throws.
- **`Transcript`:** events to Varve turns: the finished ones and the active one. A result, a denial, a failure and a call still open when a turn was stopped each have a `ToolResult`, in the order the model asked. All content in one query.
- **Starting a turn:** `StartTurn(ref, label, arrivedAt, now)`, with the input's simple class name as its label.
- **`Infer`:** does nothing unless the state is `Inferring` for that turn. `answerOnly` sets `ToolChoice.ANSWER`. `TRANSIENT` and `UNKNOWN` are `RetryInference` until there have been three tries of this call, counted by the `InferenceAttempted` events at the end of the history; then, and for `PERMANENT`, `CompleteInference` with `Failed`. A repeated call id is an `UNKNOWN` failure. Each call gets a new `IdempotencyKey` by its position. Pawl policy `retrying(3)`, for crashes only; abandoned is `Failed`. No `InferenceRequestManifest` yet: `Optional.empty()`.
- **An action line** is `name(arguments)`, cut to `ToolConfig.DEFAULT_LINE_LIMIT` with `Truncator.dropMiddle()`. A result line is its text, cut the same way.
- **`Approve`:** as today's `ApprovalHandler`: an unknown tool is `ToolFailed` with "there is no tool named '<name>'"; facts are copied after the approver answers; `Deferred` is `tellAndAwaitReply(DeferApproval)`, or `done()` if the state shows it was answered meanwhile. Policy `retrying(3)`, total `timing.approvalPatience`. Abandoned is `ToolFailed(NOT_AUTHORISED, "Nobody approved it.")`.
- **`CallTool`:** once, or the binding's policy. A result with `failed` is `ToolFailed(FAILED, its text)`. Abandoned is `ToolFailed` with "Nobody knows whether this was done. It may have been. Check before trying it again.": `FAILED` if it threw or returned null, `PAST_DEADLINE` if it never came back or ran out of time.
- **`Replies.approve`:** in one transaction that joins the caller's: the backlog lock first, then the open question from `machine.awaitingReply(agent)` whose `Approve` has that key. Found: `machine.reply`, `Accepted` is `Applied`, anything else `Ignored`. Not found, but the state shows the call awaiting approval: `machine.tell`. Otherwise `Ignored`.
- **Kept from the earlier version:** objects in the backlog; one lock per agent; a trial rendering in `tell`; `ReportTurn` and `TakeNext` as separate tasks, both with a total timeout of 365 days.
- **From the review of the earlier version** (`task-2-review.md` in the workspace): findings 1, 2, 3, 5 and 6, with its tests.

- [ ] **Step 1:** Adapt the tests first: spec tests 1, 2, 5, 7, 8 and 9, the review's tests, Review Focus 1 to 4, and the logging rule.
- [ ] **Step 2:** Red, implement, green three times in a row.
- [ ] **Step 3:** Commit `feat(harness): TellHarness on Nessy's core`.

### Task 5: Crashes, restarts and crowds

**Files:** tests `CrashTest`, `RestartTest`, `CrowdTest`, `LocalModelTest`; main code only where a test finds a bug.

- [ ] **Step 1:** `RestartTest`: spec test 3 (defer, close the factory, open a new one, approve twice, tool ran once) and spec test 10.
- [ ] **Step 2:** `CrashTest`: spec test 4. A child JVM on the same class path calls `Runtime.halt(42)` while in a model call, and in a second test while in a run-once tool that first adds a row to a table. The parent then opens the same agent type with a short `Timing.attempt`. The model call is made again and the turn is answered. The tool's row count stays 1, the model is told that nobody knows, the turn is answered, and the agent takes its next input.
- [ ] **Step 3:** `CrowdTest`: spec test 6. Six threads, 20 inputs each, one agent: 120 turns, each input once, each thread's in order. Again with two factories on the same database, as two servers.
- [ ] **Step 4:** `LocalModelTest`, `@Tag("live")`: an OpenAI-compatible server at `nessy.live.base-url` (default `http://localhost:1234/v1`) and model `nessy.live.model`, skipped by assumption without that property. Told to pay an invoice, the agent reads it with one tool, pays with another that needs a deferred approval, and answers; a second input asks what it paid, which it can know only from its history.
- [ ] **Step 5:** Run the module's tests; format; commit `test(harness): crashes, restarts and crowds`.
