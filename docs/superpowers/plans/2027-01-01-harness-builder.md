# Harness Builder Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A stepped builder makes told, asked and subagent harnesses, and every ask that commits is delivered an outcome to the recipient that came with it.

**Architecture:** `HarnessFactory.harness(name)` opens a path of step types over the harness that exists. A recipient, which is an application's record or a parent's waiting call, is saved beside the input, moves to the turn when it starts, and is consumed by a Pawl task when the turn ends. The mailboxes go. The core and Pawl do not change.

**Tech Stack:** Java 25, Pawl 0.4.0, Varve 0.1.0, Codec, migratory, Postgres, Spring JDBC, JUnit, AssertJ, Awaitility, Mimeo.

**Spec:** `docs/superpowers/specs/2027-01-01-harness-builder-design.md`

## Global Constraints

- Work on `next-generation` in `.claude/worktrees/next-generation`. Never push or merge.
- Public API added is exactly what the spec lists under "New on the API surface". Any other new public type or method needs James's yes: stop and report it.
- No change to `nessy-core` or to Pawl.
- No backward compatibility. Nothing is deprecated: what goes is deleted. Changesets may be edited in place, as no released database has them.
- A recipient and an input are never quoted in a log or an exception message, and neither is the message of an exception that may quote one. Log the class of the exception, as the harness does today.
- No suppressed warnings, no star imports, no mocking library. Every source file carries the Apache header.
- Tests have prose names, as the harness's tests do. An exception-assertion lambda holds one call that can throw. Assert that a collection is not empty before an all-match or none-match on it. Tests on a database are tagged `container`, and no test needs a key or a model over the network.
- Javadoc and docs are in plain American English and describe what is, not what was.
- One Maven run at a time. Build in a copy of the worktree, because the editor's Java server writes into `target/`:
  `/private/tmp/claude-501/s/661752700799/scratchpad/build.sh <maven args>` copies and then runs there, and prints `maven exit N`. Judge a run by that exit code. Below, `BUILD` stands for that script. While iterating: `BUILD -q -pl :nessy-harness -am test -Dnessy.excludedGroups=live -Dtest=<Name> -Dsurefire.failIfNoSpecifiedTests=false`.
- Formatting runs in the worktree: `./mvnw -q spotless:apply license:format`, then `./mvnw -q spotless:check license:check`.
- The whole build, `BUILD -q clean verify -Dnessy.excludedGroups=live`, runs once for each task, before its last commit.
- Commit messages end with `Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>`.
- A test that is moved to the new API keeps what it asserts. One is deleted only when what it tests is gone, and the report names each.

## Review Focus

1. The database is briefly unavailable while an asked input is read or made into facts. Expected: that is not an input that cannot be used. It is tried again, and the ask does not fail for good. (Task 4)
2. A subagent ends before its parent's call has been put aside by Pawl, so the call does not take the outcome yet. Expected: the delivery fails that try and succeeds on a later one. (Task 2)
3. A handler does its own database work in its own transaction, or none. Expected: no transaction or lock of the harness is open while it runs, and a slow handler does not hold a connection. (Task 3)
4. Two servers run the same delivery because the first try outlived its time. Expected: the second finds the row or finds nothing, and neither fails. (Task 3)
5. An application's recipient record has the name the harness uses for a parent's call. Expected: it cannot, because that name is not a legal Java name. (Tasks 2 and 3)

## Files

Main sources are in `nessy-harness/src/main/java/org/jwcarman/nessy/harness/`, tests in the same package under `src/test/java`.

| File | Change | Task |
|---|---|---|
| `HarnessBuilder.java`, `FactsConfig.java` (new), `BuilderSteps.java` (new, package-private) | the path | 1, then 2, 3, 5, 6 |
| `HarnessFactory.java` | `harness(String)`; `create` and then `createAsk` go | 1, 3 |
| `InputRenderer.java` | `text(..)` | 1 |
| `SubagentHarness.java` (new), `RunningSubagentHarness.java` (new), `SubagentCalls.java` | subagents | 2 |
| `Owed.java` (new, package-private) | the recipients that running turns owe an outcome to | 2, 3 |
| `Backlog.java`, `RunningTellHarness.java`, `AgentTasks.java`, `AgentTask.java`, `PawlCore.java`, `db/changes/*.xml` | storage and the delivery task | 2, 3, 4, 5, 6 |
| `AskHarness.java`, `RunningAskHarness.java`, `AskOutcome.java`, `OutcomeHandler.java` (new), `Delivery.java` (new), `RecordFamily.java` (from `FactFamily.java`) | asking | 3 |
| `Answers.java`, `PendingAnswer.java` | deleted | 3 |
| `HarnessConfig.java` | loses its type parameters | 3 |
| `nessy-summaries`, `nessy-narration-odyssey` tests | the new API | 1, 3, 6 |
| `README.md`, `CHANGELOG.md` | docs | 6 |

---

### Task 1: The path, for agents that are told

**Files:** create `HarnessBuilder.java`, `BuilderSteps.java`, `FactsConfig.java`, `HarnessBuilderTest.java`, `HarnessPathsTest.java`. Modify `HarnessFactory.java`, `InputRenderer.java` and every test that calls `create(..)`.

**Interfaces:**

Produces, all public:

```java
// HarnessFactory
public HarnessBuilder.Input harness(String name);

public interface HarnessBuilder {
  interface Input {
    <I> Facts<I> input(Class<I> type);
    <I> Facts<I> input(Class<I> type, InputRenderer<I> shownAs);
  }
  interface Facts<I> extends Instructions<I, Void> {
    <F> Instructions<I, F> facts(Class<F> type, Customizer<FactsConfig<I, F>> facts);
  }
  interface Instructions<I, F> {
    Settings<I, F> instructions(String text);
  }
  interface Settings<I, F> extends Finish<TellHarness<I>> {
    // inference, tools (3 forms), enricher (2 forms), history (2 forms), turnPolicy, listener:
    // the signatures HarnessConfig has today, each returning Settings<I, F>.
    // For now also subagent(..) and whenTurnEnds(..), until Tasks 2 and 6.
  }
  interface Finish<H> { H build(); }
}

public final class FactsConfig<I, F> {
  public FactsConfig<I, F> fromInput(BiConsumer<I, InputContext<F>> facts);
  public FactsConfig<I, F> shownAs(KnowledgeRenderer<F> renderer);
}

// InputRenderer
static <I> InputRenderer<I> text(Function<? super I, String> text);
```

`createAsk` and `HarnessConfig<I, F>` stay as they are until Task 3. The steps write into a `HarnessConfig<I, F>`.

- [ ] **Step 1: Write `HarnessPathsTest`**, which compiles snippets with `javax.tools.ToolProvider.getSystemJavaCompiler()` in memory against the test class path, and asserts on the diagnostics. It needs no database. A helper `compile(String afterHarness)` wraps an expression on a parameter `HarnessFactory agents`, with fixture records nested in the test.

```java
@Test void an_agent_is_told_after_input_and_instructions()          // compiles
@Test void facts_come_before_the_instructions_and_not_after()       // ".instructions(\"x\").facts(" is refused: cannot find symbol, method facts
@Test void nothing_is_built_without_instructions()                  // ".input(String.class).build()" is refused, method build
@Test void nothing_is_built_without_an_input()                      // ".harness(\"a\").build()" and ".instructions(" are refused
```

Each refused snippet has a twin that compiles and differs only in the forbidden step, so that it is refused for the right reason.

- [ ] **Step 2: Write `HarnessBuilderTest`** (`container`), the builder's own behavior:

```java
@Test void an_agent_with_only_a_name_an_input_instructions_and_a_model_takes_its_turn()
@Test void an_input_is_shown_as_text_by_a_function()                // InputRenderer.text(Note::body)
@Test void an_input_is_shown_with_a_picture()                       // a list of Text and Media reaches the model
@Test void facts_from_the_input_are_shown_and_reach_an_enricher()
@Test void nothing_exists_until_it_is_built()                       // the same name can be used after an unfinished path
@Test void building_twice_is_refused_because_the_name_is_taken()
@Test void blank_instructions_are_refused_by_build()
@Test void a_missing_model_is_refused_by_build()
```

- [ ] **Step 3: Run both and see them fail to compile.**
- [ ] **Step 4: Implement.** `BuilderSteps` holds one mutable state per `harness(..)` call. `create(..)`, both public forms, go. What they checked stays in `HarnessFactory` and is called by `build()`. Message texts stay.
- [ ] **Step 5: Move every test that calls `create(..)`** in `nessy-harness`, `nessy-summaries` and `nessy-narration-odyssey`. Where many tests share a shape, give `Harnesses` a helper rather than repeat the path. Tests of a check the compiler now makes (facts settings without a facts type) are deleted and named.
- [ ] **Step 6: Run the whole build. Expected: `maven exit 0`. Commit:** `feat!: harnesses are made with a stepped builder`

---

### Task 2: Subagent harnesses, whose recipient is the call that asked

**Files:** create `SubagentHarness.java`, `RunningSubagentHarness.java`, `Owed.java`, `SubagentHarnessTest.java`. Modify `HarnessBuilder.java`, `BuilderSteps.java`, `SubagentCalls.java`, `RunningTellHarness.java`, `Backlog.java`, `AgentTask.java`, `AgentTasks.java`, `PawlCore.java`, `Reports.java`, the changesets, `SubagentTest`, `NestedSubagentTest`. Delete `LookingForCallsTest`.

**Interfaces:**

```java
/** Agents that only other agents ask. */
public interface SubagentHarness<I, O> {}

// HarnessBuilder.Settings
<O> Answer<I, O> answer(Class<O> type);
Settings<I, F> tools(SubagentHarness<?, ?> subagent, Approver approver);   // subagent(..) goes

interface Answer<I, O> {
  Finish<SubagentHarness<I, O>> subagent(String name, String description);
}
```

Package-private, for Task 3:

```java
/** A recipient as it is stored. */
record StoredRecipient(String type, byte[] body) {}

/** The turns that owe an outcome, and to whom. */
final class Owed {
  void add(AgentId agentId, TurnId turn, StoredRecipient recipient);   // in the transaction that starts the turn
  Optional<StoredRecipient> find(AgentId agentId, TurnId turn);
  boolean remove(AgentId agentId, TurnId turn);
}

record DeliverOutcome(TurnId turn) implements AgentTask   // "deliver-outcome"
```

Storage: `nessy_backlog` gains nullable `recipient_type VARCHAR(256)` and `recipient BYTEA`; a new table `nessy_owed` has `agent_type`, `agent_id`, `turn` (the key), `recipient_type` and `recipient`. The type `(call)` marks a parent's call, whose body holds the parent's agent type and the call's idempotency key. `nessy_asked` and `answer_to` stay until Task 3. `nessy_subagent_call` loses `answer_id`.

Delivering to a call, in one transaction, in this order:

1. Find the parent's harness in the factory by its type. If this server has none, throw.
2. Lock the parent's backlog. Find the call's row by its key. If it is gone, or `AgentTasks.isDue(..)` says nobody waits for it, forget the call, remove the owed row and finish.
3. Otherwise give the outcome to the parent's Pawl instance as `finish(..)` does today. If Pawl does not accept it, roll back and throw, so that it is tried again.
4. Forget the call and remove the owed row.

- [ ] **Step 1: Write the failing tests** in `SubagentHarnessTest` (`container`):

```java
@Test void a_parent_goes_on_with_what_its_subagent_answered()
@Test void a_refusal_and_a_failure_reach_the_parent_as_failed_calls()
@Test void an_answer_reaches_the_parent_after_everything_restarted()      // factory closed while the subagent's model call is held, then a new factory
@Test void an_outcome_nobody_waits_for_changes_nothing_and_leaves_no_row()
@Test void an_outcome_that_comes_before_the_call_is_put_aside_is_given_on_a_later_try()   // use the afterBegin hook to let the subagent end first
@Test void a_server_without_the_parent_leaves_the_outcome_for_one_that_has_it()
@Test void each_call_is_a_new_agent_with_no_history_and_no_facts()
@Test void the_parents_approver_is_asked_about_the_call_and_sees_the_harness_enrichers_evidence()
```

and in `HarnessPathsTest`: `a_subagent_has_neither_ask_nor_tell`, `an_answer_alone_builds_nothing`.

- [ ] **Step 2: Run them and see them fail. Step 3: Implement.** The looker, its thread, its subscriptions and `SubagentCalls.close()` go. The tool's description comes from the subagent. `createAsk` harnesses still use mailboxes, and can no longer be subagents.
- [ ] **Step 4: Move `SubagentTest` and `NestedSubagentTest`.** Tests of listening, polling and expired slots are deleted and named.
- [ ] **Step 5: Whole build, `maven exit 0`. Commit:** `feat!: a subagent is a harness of its own, and its answer is delivered to the call`

---

### Task 3: Asking with a recipient, and no more mailboxes

**Files:** create `OutcomeHandler.java`, `Delivery.java`, `RecipientTest.java`, `DeliveryTest.java`. Rename `FactFamily.java` to `RecordFamily.java` and serve both. Modify `AskHarness.java`, `RunningAskHarness.java`, `AskOutcome.java`, `HarnessFactory.java`, `HarnessConfig.java`, `HarnessBuilder.java`, `BuilderSteps.java`, `AgentTasks.java`, `Backlog.java`, the changesets, `nessy-harness/pom.xml`. Delete `Answers.java`, `PendingAnswer.java`, `FailingMailboxTest`, `WaitingWhileClosingTest`, `ListeningAroundACommitTest`.

**Interfaces:**

```java
public interface AskHarness<I, O, R> { void ask(AgentId agentId, I input, R recipient); }

@FunctionalInterface
public interface OutcomeHandler<R, O> {
  void deliver(R recipient, AskOutcome<O> outcome, Delivery delivery);
}

public record Delivery(AgentId agentId, TurnId turn, String key) {}

// on both Settings<I, F> (with O = String) and Answer<I, O>
<R> Finish<AskHarness<I, O, R>> deliver(Class<R> type, BiConsumer<? super R, ? super AskOutcome<O>> handler);
<R> Finish<AskHarness<I, O, R>> deliver(Class<R> type, OutcomeHandler<R, O> handler);
```

- `key` is `<agent type>/<agent id>/<turn>`.
- `AskOutcome` has `Answered`, `Refused` and `Failed` only.
- `R` is a record, or a sealed interface whose permitted types are all records. Otherwise `deliver` throws `IllegalArgumentException`. `nessy_backlog.recipient_type` holds the record's simple name.
- `HarnessConfig` is public, final and has no type parameters. It has `inference`, `tools(source, approver)`, `tools(source, approver, TaskPolicy)`, `enricher(ApprovalEnricher)`, `history` (both), `turnPolicy` and `listener`. What is typed to `I` or `F` lives in `BuilderSteps`. Nothing takes a `HarnessConfig` from outside yet.
- `HarnessFactory.of(.., MailboxFactory)`, `createAsk(..)`, `keepAnswersFor`, `nessy_asked` and `answer_to` go. `nessy-harness` depends on no Substrate artifact, tests included.

Delivering to an application: read the owed row and the outcome, with no transaction open. Call the handler. Then remove the row in a transaction of its own. No row means it is already delivered: done.

- [ ] **Step 1: Write the failing tests.** `RecipientTest` (no database where none is needed):

```java
@Test void a_record_or_a_sealed_interface_of_records_can_be_a_recipient()
@Test void anything_else_is_refused_by_deliver()
@Test void a_recipient_that_does_not_read_back_equal_is_refused_by_ask_and_nothing_is_saved()
@Test void no_recipient_is_refused_by_ask_and_nothing_is_saved()
```

`DeliveryTest` (`container`):

```java
@Test void each_way_a_turn_can_end_is_delivered_once()            // answered, refused, failed, stopped by policy, cut off, does not fit
@Test void three_asks_are_answered_in_order_each_to_its_own_recipient()
@Test void a_handler_that_fails_twice_is_called_again_with_the_same_key()
@Test void the_next_input_starts_while_a_delivery_keeps_failing()
@Test void no_transaction_is_open_while_the_handler_runs()        // TransactionSynchronizationManager, and the pool has no connection in use by that thread
@Test void a_handler_called_before_its_row_was_removed_is_called_again_after_a_restart()
@Test void a_second_try_that_finds_no_row_does_nothing()
@Test void an_ask_that_is_rolled_back_runs_and_delivers_nothing()
@Test void an_ask_with_an_idle_agent_and_its_recipient_join_the_callers_transaction()
@Test void a_recipient_that_cannot_be_read_waits_for_a_harness_that_can()
@Test void a_delivered_recipient_is_in_no_table()                 // nessy_backlog, nessy_owed, nessy_content, pawl_*
@Test void no_recipient_is_in_a_log()                             // also when the handler throws quoting it, and when it cannot be read
@Test void a_told_harness_is_refused_while_an_outcome_is_owed()   // and a subagent harness; the message names the type
@Test void nothing_is_delivered_before_the_factory_is_started()
```

`HarnessPathsTest`: `an_asked_agent_has_no_tell`, `an_answer_leads_to_a_recipient_or_a_subagent`.

- [ ] **Step 2: Run them and see them fail. Step 3: Implement.**
- [ ] **Step 4: Move `AskHarnessTest`, `AskedThenToldTest`, `AskingInAnotherTransactionTest`, `StartingTest`, `CrashTest` and the rest.** A helper in `Harnesses` collects outcomes by recipient. Live tests (`LocalModelTest`, `AnthropicModelTest`, `OpenAiModelTest`) must compile and are not run.
- [ ] **Step 5: `grep -rn substrate nessy-harness --include=pom.xml --include='*.java'` finds nothing. Whole build, `maven exit 0`. Commit:** `feat!: an ask names its recipient, and its outcome is delivered`

---

### Task 4: An asked input that can no longer be used

**Files:** `RunningTellHarness.java`, `DeliveryTest.java`.

**Interfaces:** none new. In `feed`, when the front input cannot be read, rendered or made into facts:

- It was told: as today.
- It was the one being asked just now: `ask` throws and nothing is saved, as today.
- It was asked earlier: in the same transaction, a turn is started whose content is the text `(This input could not be used.)`, the owed row is written, and the turn is completed with `InferenceOutcome.Failed` and the reason `the input could not be used: <class of the exception>`. The planned model call then finds its turn over and does nothing. `TakeNext` takes the one behind it.
- A `DataAccessException`, or anything else thrown by the database, is none of these. It is thrown, and the task or the caller sees it.

- [ ] **Step 1: Write the failing tests:**

```java
@Test void an_asked_input_that_can_no_longer_be_read_is_delivered_as_failed()       // ask behind a held turn, restart with another input type
@Test void no_model_is_called_for_it_and_the_one_behind_it_runs()
@Test void the_same_goes_for_one_that_cannot_be_rendered_or_made_into_facts()
@Test void a_subagents_parent_hears_of_it_too()
@Test void a_told_input_that_cannot_be_read_stays_at_the_front()
@Test void a_database_that_fails_meanwhile_does_not_fail_the_ask()
@Test void its_reason_does_not_quote_the_input()
@Test void the_history_after_it_can_still_be_shown_to_a_model()                     // a later turn runs, and the context holds the note and no orphan
```

- [ ] **Step 2: See them fail. Step 3: Implement. Step 4: Whole build, `maven exit 0`. Commit:** `feat: an asked input that cannot be used is delivered as failed`

---

### Task 5: Backlog policies

**Files:** `HarnessBuilder.java`, `BuilderSteps.java`, `Backlog.java`, `RunningTellHarness.java`, the changesets. Create `WaitingInputs.java` (package-private, implements `Coalescing<I>`) and `BacklogPolicyTest.java`.

**Interfaces:**

```java
// HarnessBuilder.Settings
Finish<TellHarness<I>> backlogPolicy(BacklogPolicy<I> policy);
```

`BacklogPolicy`, `Coalescing` and `BacklogItem` are used from `nessy-api` unchanged. `nessy_backlog` gains `place BIGINT NOT NULL`, and is ordered by it instead of by `seq`: one more than the highest for `append`, one less than the lowest for `prepend`. `main:nessy-backend/jdbc/src/main/java/org/jwcarman/nessy/backend/jdbc/JdbcBacklog.java` is the working version to follow, and `main:nessy-engine/src/test/java/org/jwcarman/nessy/engine/inmemory/BacklogPolicyTest.java` and `main:nessy-backend/jdbc/src/test/java/org/jwcarman/nessy/backend/jdbc/JdbcBacklogTest.java` its tests (`git show main:<path>`).

- Every `tell` of a harness with a policy runs it under the backlog's lock, in `tell`'s transaction, and the agent is fed afterwards.
- Every item the policy writes whose input it did not read from the backlog is written, read back and rendered before it is stored. If that fails, or the policy throws, `tell` throws and nothing is saved.
- `tell` returns `Accepted` also when the policy drops the input.

- [ ] **Step 1: Write the failing tests** (`container`), with the agent's turn held so that inputs wait: one for each of `keepAll`, `keepLatest`, `bounded`, `replaceBy`, `dropRepeats`, `mergeBy`, `expiring` and `capped`, and one policy written by hand that uses `prepend`. Each asserts what the model is then shown, in order. Then:

```java
@Test void a_running_turn_is_never_touched()
@Test void a_policy_that_throws_saves_nothing_and_leaves_what_waited()
@Test void a_merged_input_that_cannot_be_rendered_is_refused_by_tell()
@Test void a_dropped_input_is_still_accepted()
@Test void many_tells_at_once_with_a_policy_that_merges_lose_nothing()   // 50 threads, mergeBy one key, every text arrives exactly once
@Test void a_tell_that_is_rolled_back_leaves_the_backlog_as_it_was()
```

`HarnessPathsTest`: `an_agent_with_a_backlog_policy_cannot_be_asked` (`deliver` and `answer` are refused after it), `an_answer_leaves_no_backlog_policy`.

- [ ] **Step 2: See them fail. Step 3: Implement. Step 4: Whole build, `maven exit 0`. Commit:** `feat: a told harness can have a backlog policy`

---

### Task 6: `whenTurnEnds` goes, and the docs

**Files:** `HarnessBuilder.java`, `BuilderSteps.java`, `AgentTask.java`, `AgentTasks.java`, `PawlCore.java`, `Harnesses.java`, every test that uses it, `README.md`, `CHANGELOG.md`.

- [ ] **Step 1:** Change `PawlCoreTest` to expect no `ReportTurn`, and see it fail.
- [ ] **Step 2:** Delete the setting, the task and what serves only them. In tests, `Harnesses.Turns` reads finished turns from the harness's own history (`RunningTellHarness.events` and `Transcript`) and keeps `atLeast(int)`, so that tests assert what they do now. No production code is kept for tests alone.
- [ ] **Step 3:** In the README: the path, one agent of each kind, a recipient and its handler. Say that a handler may be called more than once for an outcome and what the key is for, that outcomes can come out of order, that a recipient is stored as plain JSON and must hold no secret, and that a handler is given up on after 100,000 tries or a year. Every code sample is taken from, or compiled by, a test. In the CHANGELOG: what is new and what is gone. The Javadoc of `AskHarness` and `OutcomeHandler` says the same about repeats, order and secrets.
- [ ] **Step 4:** `grep -rn "createAsk\|PendingAnswer\|whenAnswered\|keepAnswersFor\|whenTurnEnds\|MailboxFactory" nessy-harness nessy-summaries README.md` finds nothing. Whole build, `maven exit 0`. **Commit:** `feat!: whenTurnEnds goes`

---

### Task 7: Adding tools, and `Subagent`

Done after Task 3 and before Task 4.

**Files:** create `Subagent.java`, `ToolMethods.java` (package-private: an object's tools, and what facts each method wants), `AddingToolsTest.java`. Modify `HarnessBuilder.java`, `BuilderSteps.java`, `HarnessConfig.java`, `HarnessFactory.java`, `Bindings.java`, `SubagentCalls.java`, `RunningSubagentHarness.java`, `ToolContext.java` (Javadoc), `nessy-harness/pom.xml` (`varve-tool-annotation` becomes a compile dependency) and every test that adds tools. Delete `SubagentHarness.java`. `ToolContexts` becomes package-private or is folded into `ToolMethods`.

**Interfaces:**

```java
// HarnessBuilder.Settings<I, F>. Each short form is a default method that calls the long one with no settings.
Settings<I, F> tool(Tool tool, Approver approver);
Settings<I, F> tool(Tool tool, Approver approver, Customizer<ToolsConfig<F>> settings);
Settings<I, F> tool(Subagent subagent, Approver approver);
Settings<I, F> tool(Subagent subagent, Approver approver, Customizer<ToolsConfig<F>> settings);
Settings<I, F> toolSource(ToolSource source, Approver approver);
Settings<I, F> toolSource(ToolSource source, Approver approver, Customizer<ToolsConfig<F>> settings);
Settings<I, F> toolMethods(Object annotated, Approver approver);
Settings<I, F> toolMethods(Object annotated, Approver approver, Customizer<ToolsConfig<F>> settings);

// HarnessBuilder.Answer
Finish<Subagent> subagent(String name, String description);

/** An agent that other agents use as a tool. */
public final class Subagent {}   // package-private constructor and methods
```

All forms of `tools(..)` go. `HarnessConfig` has `tool(Tool, Approver)`, `toolSource(ToolSource, Approver)` and `toolMethods(Object, Approver)`, and the same with a `TaskPolicy` last.

- `Subagent` holds what runs it, so a parent needs no cast and no `instanceof`. One from another factory is refused by the parent's `build()`.
- The parameter resolver `toolMethods` adds says yes to every `ToolContext<X>` and `ToolContext<?>`, and records the method and `X`. `build()` compares. The message is `<Class>.<method> takes a ToolContext<X>, but the facts of "<agent>" are Y`, or `but "<agent>" has no facts`. The check while a call runs stays.

- [ ] **Step 1: Write the failing tests** in `AddingToolsTest` (`container` where a database is needed):

```java
@Test void each_kind_of_tool_reaches_the_model_and_runs()
@Test void a_subagent_can_be_offered_only_at_times_and_have_an_enricher_of_its_own()
@Test void a_method_that_wants_other_facts_is_refused_by_build()
@Test void a_method_that_wants_facts_is_refused_for_an_agent_without_any()
@Test void a_method_that_takes_any_context_works_with_and_without_facts()     // and its idempotency key is the same when the call is tried again
@Test void one_object_serves_two_agents_and_each_call_gets_its_own_context()
@Test void an_object_without_tool_methods_is_refused()
@Test void a_plain_source_whose_method_takes_a_context_is_refused_when_it_is_made()
@Test void two_tools_with_one_name_are_refused()                              // two methods; a subagent and a method
@Test void a_subagent_of_another_factory_is_refused()
```

`HarnessPathsTest`: `a_harness_is_not_a_subagent` (`tool(tellHarness, approver)` is refused by the compiler), `a_subagent_has_nothing_to_call`.

- [ ] **Step 2: See them fail. Step 3: Implement. Step 4: Move the tests.** Fact-using tool objects go through `toolMethods`, without a resolver.
- [ ] **Step 5: Whole build, `maven exit 0`. Commit:** `feat!: tool, toolSource and toolMethods, and a subagent is a Subagent`

---

### Task 8: The root codec, and what an application adds to it

Uses Codec 0.13.0 and Pawl 0.5.0, both on Maven Central: the root pom moves to them first, in a commit of its own. Anything else in the build that still needs the Codec before is named in the report.

Done after Task 5 and before Task 6.

**Files:** create `Codecs.java` (package-private: the root and the encryption of one agent type) and `EncryptionTest.java`. Modify `StoredJson.java`, `HarnessFactory.java`, `Contents.java`, `Changes.java`, `Facts.java`, `Backlog.java`, `Owed.java`, `ApprovalTasks.java`, `CallRecords.java`, `CallRecipient.java`, `RecordFamily.java`, and `nessy-summaries` if it saves bytes.

**Interfaces:**

```java
// HarnessBuilder.Settings and HarnessConfig. Given twice on one agent, it is refused, as history is.
Settings<I, F> encryption(BoundCodecFactory<? super Saved, byte[]> encryption);
HarnessConfig encryption(BoundCodecFactory<? super Saved, byte[]> encryption);

public sealed interface Saved { String agentType(); UUID agentId(); default byte[] toBytes(); }   // records as in the spec
```

- Codecs are no longer static fields. Each agent type has the root and its own encryption.
- One `Pawl` for the factory, with an `encryption(..)` that finds the agent type by the state machine's name, those for deliveries and for work after turns included, and turns Pawl's `Saved` into ours. An agent type without encryption is written as it is.
- `toBytes()` joins its parts each after its length, beginning with a fixed name for the record, as Pawl's does.
- What a parent saves in its subagent's rows, the input and the call to answer, is written with the subagent's.
- `Contents` hashes the root's bytes and stores the encrypted ones, as `main`'s `JdbcDirectBackend` and `StorageCodecs` do with a transform. Whatever compares facts by their bytes compares the root's.
- A `TransientCodecException` is never "unusable" or "unreadable": the work is tried again, as for a database that is down.
- The `SIMPLE_NAME` mixin for `AgentState` in `StoredJson` is replaced by a fixed name for each state, lower case with hyphens, given there. `nessy-core` does not change.

- [ ] **Step 1: Write the failing tests** (`container`), with codec-crypto's `EnvelopeCodec` and a local key:

```java
@Test void everything_an_agent_does_works_when_encrypted()                 // told, asked, subagent, approval with evidence, facts, backlog, restart
@Test void no_saved_bytes_can_be_read_without_it()                            // every BYTEA column of every nessy_ and pawl_ table: a marker word used in each place is found nowhere
@Test void a_parent_and_its_subagent_can_have_different_ones()
@Test void bytes_moved_to_another_row_or_agent_are_refused()                  // for each record of Saved
@Test void no_two_things_saved_have_the_same_bytes_to_belong_to()
@Test void the_same_content_is_saved_once()
@Test void the_same_fact_is_established_once()
@Test void a_key_service_that_is_down_for_a_while_loses_no_work()
@Test void no_name_of_a_class_is_saved()                                      // without encryption: no saved bytes hold the simple name of a state, task, fact or recipient class of the harness
```

- [ ] **Step 2: See them fail. Step 3: Implement. Step 4: Whole build, `maven exit 0`. Commit:** `feat!: an application can encrypt what is saved, and no class name is`

---

### Task 9: Every id is a UUID that Nessy makes

Done right after Task 3 and before Task 7. No number ever comes from the database.

**Files:** modify `0001-create-tables.xml`, `0002-create-fact.xml` and `0006-create-owed.xml` of the harness and `0001-create-tables.xml` of `nessy-summaries` in place (databases are recreated), `Backlog.java`, `Owed.java`, `Facts.java`, `SummaryStore.java`, and whatever reads them.

- `nessy_backlog.seq` becomes `id UUID`, `nessy_fact.id` and `nessy_summary.id` become `UUID`, `folded_into` becomes `UUID`. No `autoIncrement` is left, and no `RETURNING` of an id.
- `nessy_owed` gets `input_id UUID NOT NULL`, the id of the input its recipient came with.
- Ids are UUIDs of version 7 from `java-uuid-generator`, already managed in the root pom, made by one shared generator that is in order within a millisecond: `Generators.timeBasedEpochGenerator()`, not the one that is random within it. One package-private place makes them.
- The backlog is ordered by `id`. Facts are ordered by `established_at, id`.
- `IdempotencyKey.of(UUID.randomUUID())` in `AgentTasks` stays.

- [ ] **Step 1: Write the failing tests:**

```java
@Test void no_table_makes_its_own_ids()                        // no identity column and no sequence in the schema, for every nessy_ table
@Test void inputs_told_within_one_millisecond_are_taken_in_order()   // 1,000 told at once by one caller
@Test void facts_of_one_event_are_read_in_the_order_they_were_established()
@Test void an_owed_outcome_knows_the_input_it_came_with()
```

- [ ] **Step 2: See them fail. Step 3: Implement. Step 4: Whole build, `maven exit 0`. Commit:** `feat!: every id is a UUID made here`

---

### Task 10: A turn can be listened to

The first commit only has the words always streamed. The rest, done after Task 4:

**Files:** create `TurnEvent.java`, `TurnListener.java`, `TurnListenerConfig.java` in `nessy-harness`. Modify `HarnessBuilder.java`, `BuilderSteps.java`, `HarnessConfig.java`, `HarnessFactory.java`, `AgentTasks.java`, `AgentTask.java`, `PawlCore.java`, `RunningTellHarness.java`, `SubagentCalls.java`, `Audience.java`. In `nessy-narration-odyssey`, `OdysseyNarrator` becomes `OdysseyTurnListener(AgentStreams, AgentType)`. Delete, where nothing else uses them: `Narration`, `Narrated`, `NarrationListener`, `NarrationListenerConfig`, `Narrator`, `AgentNarrator`, `StoryEvents`.

- As in the spec's section Listening to a turn.
- An event's name in the stream is a fixed lower-case hyphenated name, and never the name of a class.

- [ ] **Step 1: Write the failing tests:**

```java
@Test void a_listener_hears_a_turn_with_a_tool_call_in_order()
@Test void a_call_made_again_is_a_new_model_called()
@Test void a_call_that_waits_for_a_person_is_approval_requested()
@Test void a_denied_call_and_a_failed_one_are_completed()
@Test void a_subagents_events_reach_the_parents_listener_within_the_call()     // and two levels deep
@Test void every_ending_is_told()                                             // answered, refused, failed, stopped
@Test void a_listener_that_throws_fails_no_turn_and_the_others_hear()
@Test void no_event_but_a_delta_carries_content()                              // arguments, results, inputs, reasons
@Test void no_task_is_saved_to_tell_a_listener()
@Test void a_turn_is_told_to_have_ended_once_that_is_saved()
@Test void listeners_of_every_harness_and_of_this_one_both_hear()
@Test void a_listener_with_a_thread_of_its_own_holds_nobody_up()
@Test void a_page_that_comes_back_hears_what_it_missed()                       // nessy-narration-odyssey
```

- [ ] **Step 2: See them fail. Step 3: Implement. Step 4: Whole build, `maven exit 0`. Commit:** `feat!: a turn can be listened to`

---

## At the end

An Opus review of the whole branch since `ca97f0191`, one round of fixes, and the whole build again. Then the starter's spec and plan are changed to match "What this does to the starter".

---

### Task 11: What a chat page reads

After Task 10. As on main: read `EventAgentWork`, `TurnHistories` and `ChatController` there first (`git show main:<path>`).

An approval is listed from the moment its row is marked as put off (see Task 10's fixes), so that it is there when `ApprovalRequested` is heard.

**Files:** modify `HarnessFactory.java`; create the implementation of `AgentWork` in `nessy-harness`, package-private.

**Interfaces:** `SequencedMap<TurnId, Turn> HarnessFactory.turns(AgentType, AgentId)`, oldest first, the one under way included with no result yet, and empty for an agent nobody told. `AgentWork HarnessFactory.work()`. An unknown type is refused, as `knowledge(..)` refuses it.

- [ ] **Step 1: Write the failing tests:**

```java
@Test void the_turns_of_an_agent_are_read_back_oldest_first()                  // text, a call with its outcome, every ending
@Test void the_turn_under_way_is_read_too()
@Test void an_agent_nobody_told_has_no_turns_and_is_idle()
@Test void an_approval_waiting_for_a_person_is_listed_with_its_action()        // also after a restart
@Test void an_approval_that_was_answered_or_ran_out_is_no_longer_listed()
@Test void the_status_of_an_agent_has_the_approvals_of_its_subagents_too()     // two levels deep; each answered with its own type, id and key
@Test void a_subagents_approval_is_listed_once_among_all()
@Test void what_waits_behind_a_turn_is_counted()
@Test void a_type_without_a_harness_is_refused()
```

- [ ] **Step 2: See them fail. Step 3: Implement. Step 4: Whole build, `maven exit 0`. Commit:** `feat: an agent's turns and what it waits for can be read`

---

### Task 12: What a person approves

**Files:** `ToolsConfig.java`, `Bindings.java`, `AgentTasks.java`, and the Javadoc of `ApprovalRequest` in `nessy-api`.

**Interfaces:** `ToolsConfig<F> describeAction(BiFunction<ToolDescriptor, JsonNode, String> description)`, with the meaning of the spec's section What a person approves. For how it behaves read `ToolConfig.action` on main and its tests first.

- [ ] **Step 1: Write the failing tests:**

```java
@Test void an_approver_is_given_the_described_action()
@Test void work_lists_it_and_after_a_restart_too()
@Test void it_is_saved_when_the_call_is_asked_for_and_not_made_again()          // a harness restarted with another description
@Test void without_one_it_is_the_tool_and_its_arguments()
@Test void one_that_throws_refuses_the_call_and_asks_nobody()                   // an Error too; no log quotes the arguments
@Test void one_that_gives_nothing_is_the_tools_name()
@Test void it_is_one_line_and_cut()
@Test void a_description_for_a_source_is_told_which_tool()
@Test void a_call_to_a_subagent_can_be_described()
```

- [ ] **Step 2: See them fail. Step 3: Implement. Step 4: Whole build, `maven exit 0`. Commit:** `feat: an application says what a call would do`

---

### Task 13: Features

**Files:** `HarnessFactory.java`, `HarnessBuilder.java`, `BuilderSteps.java`, `HarnessConfig.java`, `SummarizedHistory.java`; create `FeaturesTest.java`.

**Interfaces:** as in the spec's section Features. `BuilderSteps` has the settings shared by all and the agent's own apart already (`Chosen.shared`): features write on the shared ones. On main see `QueuedHarnessFactoryConfig.feature`, `DefaultQueuedHarnessFactory.create` and `QueuedHarnessFeaturesTest`.

- [ ] **Step 1: Write the failing tests:**

```java
@Test void a_feature_of_the_factory_is_on_every_agent_a_subagent_too()
@Test void a_feature_of_one_agent_is_on_no_other()
@Test void an_agents_own_history_model_and_encryption_win_over_a_features()
@Test void two_features_that_both_set_the_history_are_refused()
@Test void a_tool_that_a_feature_and_the_agent_both_add_is_refused()
@Test void a_feature_is_told_the_agents_type()
@Test void a_feature_after_the_first_harness_is_refused()
@Test void a_feature_that_throws_leaves_no_harness_behind()                       // the name can be used again
@Test void summaries_are_one_feature_for_several_agents()                          // nessy-summaries, encrypted for one of them and not for the other
```

- [ ] **Step 2: See them fail. Step 3: Implement. Step 4: Whole build, `maven exit 0`. Commit:** `feat: a module installs itself on a harness as a feature`

---
