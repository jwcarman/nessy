# TellHarness First Slice Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** One `TellHarness`, end to end, on Varve and Pawl, in the new module `nessy-harness`.

**Architecture:** `AgentRules` is a pure Pawl `Decider`: it says what a command means and which work follows. `AgentTasks` is the Pawl `TaskHandler`: it asks the model through Varve, asks approvers, calls tools, and reports turns. `Backlog` is one Postgres table that feeds the next turn. `TellHarnessFactory` puts them together.

**Tech Stack:** Java 25, Varve 0.1.0-SNAPSHOT, Pawl 0.2.0, codec 0.12.0, Jackson 3, Spring JDBC, Postgres, Migratory, JUnit 6, AssertJ, Awaitility, Mimeo.

**Spec:** `docs/superpowers/specs/2026-12-29-tell-harness-first-slice-design.md`

**Prior art, to read and not to copy blindly:** `~/IdeaProjects/agent-harness-poc/src/main/java/org/jwcarman/spike/harness` (`AgentLoop`, `AgentTasks`, `Json`, `Input`, `Backlog`) and its `TellTest`. The spec lists its known bugs. Pawl's guides: `git -C ~/IdeaProjects/pawl show origin/main:docs/guides/{tasks,replies,storage,writing-rules,testing}.md`.

## Global Constraints

- Only `nessy-harness` and the root `pom.xml` (`<module>` line) change. No old module is touched, and `nessy-harness` depends on none of them. It is not added to `nessy-bom` or `nessy-coverage`.
- Package `org.jwcarman.nessy.harness`, flat. Public types are only those named in the plan's "Public API". Everything else is package-private.
- No `@SuppressWarnings`, star imports, inline fully-qualified names, or mocking library. No `Thread.sleep` in tests except inside the process that is killed on purpose.
- Tests are named in `snake_case` sentences, with `@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)`, and grouped with `@Nested` where there are groups. Exception-assertion lambdas hold exactly one call that can throw.
- Tests that need Postgres are `@Tag("container")` and use `Mimeo.newDatabase()`, as `nessy-backend/jdbc`'s `JdbcBacklogTest` does. Tests that need a real model are `@Tag("live")`.
- Agent ids, tool arguments and message text are never sent to a provider as metadata. Agent id and type never leave Nessy.
- Javadoc says what is, in plain words. No history, no roads not taken.
- Build while iterating: `./mvnw -q -pl :nessy-harness test -Dnessy.excludedGroups=live`. Never two Maven processes at once in this worktree. Check exit codes, never grep for success.
- Before each commit: `./mvnw -q spotless:apply license:format`. Commit messages end with `Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>`. Nothing is pushed.

## Public API

```java
public record AgentType(String value)            // not blank, at most 64 characters, all of it valid in a Pawl name
public record AgentId(UUID value)                // + static AgentId random()
public record IdempotencyKey(UUID value)         // toString is the UUID
public interface Customizer<C> { void customize(C config); }
public interface InputRenderer<I> { List<Block.InputContent> render(I input); static <I> InputRenderer<I> asString(); }
public sealed interface Awaited<T> { record Ready<T>(T value); record Deferred<T>(); static ready(T); static deferred(); }
public interface Approver { Awaited<ApprovalResult> approve(ApprovalRequest request); static Approver allow(); }
public record ApprovalRequest(AgentType agentType, AgentId agentId, IdempotencyKey idempotencyKey, Block.ToolCall call, Instant deadline)
public sealed interface ApprovalResult { Optional<String> decidedBy(); record Approved(Optional<String> decidedBy);
    record Denied(String reason, Optional<String> decidedBy); static approved(); approvedBy(String); denied(String); deniedBy(String reason, String decidedBy) }
public interface Replies { ReplyOutcome approve(AgentType type, AgentId id, IdempotencyKey key, ApprovalResult result); }
public sealed interface ReplyOutcome { record Applied(); record Ignored(); }
public sealed interface TellOutcome { record Accepted(); }
public interface TellHarness<I> { TellOutcome tell(AgentId agentId, I input); }
public final class TellHarnessFactory implements AutoCloseable {
    static TellHarnessFactory of(DataSource dataSource, PlatformTransactionManager transactions);
    <I> TellHarness<I> create(AgentType type, Class<I> inputType, Customizer<TellHarnessConfig<I>> customizer);
    Replies replies();
    void close();
}
public final class TellHarnessConfig<I> {   // every method returns this
    instructions(String); inference(InferenceProvider, InferenceOptions); inputRenderer(InputRenderer<I>);
    tools(ToolSource, Approver); tools(ToolSource, Approver, TaskPolicy); whenTurnEnds(BiConsumer<AgentId, Turn>);
}
```

## Review Focus

1. A model repeats a call id in one response. Varve's `Exchange` would throw. It is a failed model call, logged at ERROR, and tried again. (Task 1)
2. `whenTurnEnds` keeps throwing. It is called again later, and the agent goes on to its next input. (Task 2)
3. A person answers an approval twice, or after it expired. The second answer is `Ignored`, and the tool runs once. (Task 2)
4. The renderer throws or renders nothing, or the input can't be read back. `tell` throws to its caller, and nothing is saved. (Task 2)
5. A tool returns `null`, or a result with another call's id. `null` is a lost call; another id is replaced with the right one. (Task 2)

---

### Task 1: The module and the rules

**Files:** create `nessy-harness/pom.xml`; modify root `pom.xml` (`<module>nessy-harness</module>` after `nessy-engine`); create `IdempotencyKey`, `ApprovalResult`, `AgentState`, `AgentEvent`, `AgentCommand`, `AgentTask`, `Action`, `Json`, `AgentRules` in `nessy-harness/src/main/java/org/jwcarman/nessy/harness/`; test `AgentRulesTest`, `JsonTest`, `Samples` in `src/test`.

**Interfaces, produced:**

```java
sealed interface AgentState { List<Turn> history(); int step(); int refusals();
  record Idle(List<Turn> history, int step, int refusals)
  record Thinking(List<Turn> history, int step, int refusals, Turn active, int tries)        // tries already failed in this round
  record Acting(List<Turn> history, int step, int refusals, Turn active, List<Block.ToolCallContent> request, List<Action> actions) }
record Action(IdempotencyKey key, Block.ToolCall call, Progress progress)                    // Progress: Asked, Running, Lost, Over(ToolResult result)
sealed interface AgentCommand {
  record Begin(List<Block.InputContent> input)
  record HearModel(int step, InferenceResult result, List<IdempotencyKey> keys)              // one key per call, minted by the handler
  record GiveUpOnModel(int step, String reason)
  record Decide(IdempotencyKey key, ApprovalResult result)
  record Finish(IdempotencyKey key, ToolResult result)
  record Lose(IdempotencyKey key)
  record Abort(String reason) }
sealed interface AgentEvent { Began(List<InputContent> input); ModelHeard(int step, InferenceResult result, List<IdempotencyKey> keys);
  Decided(IdempotencyKey key, ApprovalResult result); Finished(IdempotencyKey key, ToolResult result); CallLost(IdempotencyKey key); TurnFailed(String reason) }
sealed interface AgentTask { AskModel(int step); SeekApproval(IdempotencyKey key, Block.ToolCall call); CallTool(IdempotencyKey key, Block.ToolCall call);
  ReportTurn(Turn turn); TakeNext() }
final class AgentRules implements Decider<AgentState, AgentCommand, AgentEvent, AgentTask> {
  AgentRules(List<Duration> retryPauses); static final int MOST_ROUNDS = 20; static boolean mustAnswer(AgentState.Thinking state); }
final class Json { static final CodecFactory CODECS; }                                       // sealed types saved with SIMPLE_NAME, Varve's through mix-ins
```

`step` numbers every model call an agent ever makes, retries included, so one heard twice counts once.

- [ ] **Step 1: `pom.xml`.** Parent `nessy-parent`; properties `codec.version` 0.12.0, `varve.version` 0.1.0-SNAPSHOT, `pawl.version` 0.2.0; repository `https://central.sonatype.com/repository/maven-snapshots/` with snapshots on and releases off. Compile: `varve-core`, `varve-tool`, `pawl-core`, `pawl-postgres`, `codec-jackson`, `jackson-databind`, `spring-jdbc`, `migratory-spring-boot-starter`, `slf4j-api`. Test: `pawl-test`, `mimeo`, `postgresql`, `HikariCP`, `awaitility`, `varve-openai`, and whatever test dependencies the parent does not already give. Check with `dependency:tree` that codec resolves to 0.12.0 throughout.
- [ ] **Step 2: Write `AgentRulesTest` with `PawlFixture.with(Json.CODECS).of(new AgentRules(...))`, and see it fail.** One test for each line. Each asserts events, tasks and state where they say something:
  - `an_idle_agent_begins_a_turn`: `Begin` → `Began`, task `AskModel(1)`.
  - `a_busy_agent_ignores_another_beginning`.
  - `an_answer_ends_the_turn`: tasks are exactly `ReportTurn(turn)` and `TakeNext()`; the state is `Idle` with the turn in its history as `Answered`.
  - `each_tool_call_needs_an_approval_first`: two calls → two `SeekApproval`, no `CallTool`.
  - `an_approved_call_is_made` / `a_denied_call_is_never_made_and_the_model_is_told_why`: the result is failed and reads `Not done: <reason>`.
  - `the_model_is_asked_again_only_once_every_call_has_a_result`: results go back in the order of the calls, whatever order they came in.
  - `nothing_but_an_approval_leads_to_a_tool_call`: `Finish` and `Lose` for a call still `Asked` are ignored.
  - `a_second_decision_is_ignored`; `a_result_heard_twice_counts_once`; `an_answer_to_an_earlier_step_is_ignored`.
  - `a_lost_call_ends_the_turn_once_the_others_are_settled`: a call already `Running` is still awaited first, and one still `Asked` is not: it is never made, and a later decision on it is ignored; then `CallLost` and `TurnFailed`, the turn is `Failed`, its exchange has the other call's real result and `Nobody knows whether this was done.` for the lost one, and no `AskModel` follows.
  - `a_failed_model_call_is_tried_three_times_in_all`: TRANSIENT and UNKNOWN, with `AskModel(step + 1)` due after the first and then the second pause; every `ModelHeard` keeps its usage; the third failure ends the turn as `Failed`.
  - `a_permanent_failure_ends_the_turn_at_once`.
  - `tries_start_again_after_a_success`: two failures, tool calls, then a failure is retried.
  - `a_response_that_repeats_a_call_id_is_a_failed_call_and_is_tried_again`.
  - `the_twentieth_round_must_answer`: `mustAnswer` is true with 19 exchanges and false with 18; tool calls anyway end the turn as `Failed`.
  - `an_answer_that_was_cut_off_ends_the_turn_as_failed`.
  - `a_refusal_ends_the_turn_as_refused_and_adds_one_to_the_count`; `an_answer_sets_the_count_to_zero`, also tool calls and a cut-off answer; `a_failed_call_leaves_the_count_alone`.
  - `giving_up_on_the_model_ends_the_turn`, only for the step it is about; `an_abort_ends_the_turn_and_is_ignored_when_idle`.
- [ ] **Step 3: Write `JsonTest` and see it fail.** Every state, event and task kind, holding every `Block` kind, every `InferenceResult` kind and every `Turn.Result` kind, reads back equal. Assert that none of the sealed types' permitted kinds is missing from the samples, by reflection over `getPermittedSubclasses()`.
- [ ] **Step 4: Implement until both pass.** `apply` never throws for an event `decide` can produce. An event list always ends in a state that waits for something or is `Idle`. An aborted `Acting` turn's exchange says `Not done: the turn ended first.` for calls still `Asked`, and `Nobody knows whether this was done.` for those `Running`.
- [ ] **Step 5:** Run the module's tests; format; commit `feat(harness): the rules of an agent, on Pawl and Varve`.

### Task 2: The harness

**Files:** the rest of the public API; `Backlog`, `Binding`, `Bindings`, `AgentTasks`, `Timing`, `RunningTellHarness`, `HarnessReplies`; `src/main/resources/META-INF/migratory.properties` (`name=nessy-harness`), `org/jwcarman/nessy/harness/db/changelog.xml` and `db/changes/0001-create-tables.xml`, in the style of `nessy-planning`; tests `TellHarnessTest`, `ApprovalTest`, `TellHarnessConfigTest`, `ScriptedModel`, `Harnesses` (test support).

**Interfaces, consumed:** Task 1's. **Produced:** the public API, and package-private `TellHarnessFactory.of(DataSource, PlatformTransactionManager, Timing)`, `RunningTellHarness.state(AgentId)`, `.events(AgentId)`, `.waiting(AgentId)`.

```java
record Timing(Duration attempt, Duration approvalPatience, List<Duration> retryPauses, Duration pollEvery)
  // USUAL = 10 minutes, 10 days, [2 seconds, 10 seconds], 1 second
```

Decisions:

- **Table** `nessy_backlog(seq BIGINT identity primary key, agent_type VARCHAR(64), agent_id UUID, input BYTEA)`, with an index on `(agent_type, agent_id, seq)`. `input` is the caller's own object, written with a codec for `inputType`, because combining inputs in a backlog is about objects and not messages. It becomes content only when its turn begins.
- **One feeder at a time:** `SELECT pg_advisory_xact_lock(hashtextextended(?, 0))` on `nessy-backlog/<type>/<id>`, taken before the insert.
- **`tell`:** write the input, read it back and render that, as a trial whose content is not kept, so an input that can't be used fails for whoever sent it; refuse empty content with `IllegalArgumentException`; then in one transaction that joins the caller's: lock, insert, `Begin` with the front row, read and rendered now, and delete that row if the machine accepted it. `TakeNext` does the same without the insert.
- **An input that can't be read or rendered when its turn comes** (the application changed meanwhile) stays at the front. `TakeNext` throws, so it is tried again, and logs an ERROR naming the agent. A `tell` that meets one logs it, still saves its own input and returns `Accepted`: the one at the front is not its sender's fault.
- **`AskModel`:** reads the state; does nothing unless it is `Thinking` at that step. Context: instructions, tools, history, active turn. Options get `ToolChoice.ANSWER` when `mustAnswer`. Policy `retrying(3)`, attempt `timing.attempt`: this covers only crashes and exceptions, since the rules retry failures. Abandoned → `GiveUpOnModel`.
- **`SeekApproval`:** does nothing unless that call is still `Asked`. An unknown tool is denied with `There is no tool called <name>.` `Ready` → `Decide`; `Deferred` → `awaitReply()`. Policy `retrying(3)`, attempt `timing.attempt`, total `timing.approvalPatience`; the request's deadline is the task's. Abandoned → denied with `Nobody approved it.`
- **`CallTool`:** `Toolbox.call`, once for each attempt. The binding's policy, or `TaskPolicy.once(timing.attempt)`. Whatever is thrown, or `null`, is thrown on to Pawl. Abandoned → `Lose`.
- **`ReportTurn` and `TakeNext` are separate tasks**, so a callback that fails doesn't hold up the agent. Both `retrying(100_000)`. Log a turn callback that is given up on at ERROR.
- **Unreadable task** → `Abort`.
- **Logging:** failed, refused and lost at WARN with agent type, id and reason; a repeated call id at ERROR. Never arguments, content or results.
- **`create`:** `provider.validate(options)`; asks each source for its tools once; two tools with one name, a blank or missing instruction, a missing provider, or a type this factory already has throw `IllegalArgumentException` before anything starts.
- **`Replies.approve`:** a type this factory doesn't have throws `IllegalArgumentException`. Otherwise `machine.tell(Decide)`: accepted → `Applied`, ignored → `Ignored`. It joins the caller's transaction.
- A machine may find work before its harness is assigned: use a future, as the proof of concept does.
- `close` closes every machine.

- [ ] **Step 1: Write the tests, and see them fail.** `ScriptedModel` is an `InferenceProvider` that answers from a function of the context and records every context and option it was given.
  - Inputs in these tests are a record with more than one field, not only `String`.
  - `TellHarnessTest`: spec tests 1, 5, 7, 8 and 9. Also `what_is_told_during_a_turn_waits_for_the_next`; `the_callback_hears_the_turn_and_its_answer`; `a_callback_that_fails_is_called_again_and_does_not_hold_up_the_agent`; `the_last_round_may_not_call_tools` (option seen by the provider); `a_renderer_that_fails_or_renders_nothing_saves_nothing`; `an_input_that_cannot_be_read_back_is_refused`; `what_waits_is_the_object_that_was_told` (`.waiting(id)` gives back equal `I`s, and the renderer in force when the turn begins is the one used); `an_input_that_stops_rendering_waits_until_it_can_be_and_does_not_fail_the_next_teller`; `a_tool_that_returns_nothing_is_a_lost_call`; `a_result_is_filed_under_the_call_it_answers`; `a_tool_that_is_safe_to_repeat_is_tried_again`; `two_calls_run_side_by_side` (a barrier both must reach); `a_model_that_throws_is_asked_again`; `two_agents_do_not_share_anything`.
  - `ApprovalTest`: spec test 2; `a_deferred_approval_waits_for_the_answer`; `a_second_answer_is_ignored`; `nobody_answering_is_a_denial` (short patience), after which an answer is `Ignored`; `an_approver_that_fails_is_asked_again`; `an_unknown_tool_is_denied`; `an_answer_in_a_transaction_that_rolls_back_was_never_given`; `an_unknown_agent_type_is_refused`.
  - `TellHarnessConfigTest`: each refusal in `create`, without a database where possible.
- [ ] **Step 2: Implement until they pass.** Every wait is Awaitility with a limit; no fixed sleeps.
- [ ] **Step 3:** Run the module's tests three times in a row; format; commit `feat(harness): TellHarness, with approvals and a backlog`.

### Task 3: Crashes, restarts and crowds

**Files:** tests `CrashTest`, `RestartTest`, `CrowdTest`, `LocalModelTest`; main code only where a test finds a bug.

- [ ] **Step 1:** `RestartTest`: spec test 3 (defer, close the factory, open a new one, approve twice, tool ran once) and spec test 10 (refusal, new factory, refusal → `refusals()` is 2; a failed call leaves it; an answer makes it 0).
- [ ] **Step 2:** `CrashTest`: spec test 4. A child JVM on the same class path calls `Runtime.halt(42)` while in a model call, and in a second test while in a run-once tool that first adds a row to a table. The parent then opens the same agent type with a short `Timing.attempt`. The model call is made again and the turn is answered. The tool's row count stays 1, the turn ends `Failed`, and the agent takes its next input.
- [ ] **Step 3:** `CrowdTest`: spec test 6. Six threads, 20 inputs each, one agent: 120 turns, each input once, each thread's in order. Again with two factories on the same database, as two servers.
- [ ] **Step 4:** `LocalModelTest`, `@Tag("live")`: an OpenAI-compatible server at `nessy.live.base-url` (default `http://localhost:1234/v1`) and model `nessy.live.model`, skipped by assumption without that property. Told to pay an invoice, the agent reads it with one tool, pays with another that needs a deferred approval, and answers; a second input asks what it paid, which it can know only from its history.
- [ ] **Step 5:** Run the module's tests; format; commit `test(harness): crashes, restarts and crowds`.
