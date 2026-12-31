# Slot and Stream Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Agents that are asked and answer once, agents that use other agents as tools, and listeners that hear what any agent does.

**Architecture:** An asked input carries the id of a Substrate mailbox. When its turn ends, a saved task of its own puts the outcome in that mailbox. A call to a subagent is a deferred tool call that is finished when the subagent's mailbox fills. Saved events are told to listeners by a small task planned in the step that saves them.

**Tech Stack:** Java 25, Varve 0.1.0, Pawl 0.2.0, Methodical 0.16.1, codec 0.12.0, Substrate 0.13.0-SNAPSHOT, Odyssey 0.12.0-SNAPSHOT, Spring Boot 4.2.1, Postgres, Migratory, JUnit, AssertJ, Awaitility, Mimeo.

**Spec:** `docs/superpowers/specs/2026-12-31-slot-and-stream-design.md`

## Ruled by James, 2026-12-31

1. **How the factory is given Substrate:** `HarnessFactory.of(dataSource, transactions, mailboxes)`, next to today's two-argument `of`.
2. **How long answers are kept:** `config.keepAnswersFor(Duration)`, 14 days unless set. A told agent that sets it is refused.
3. **`createAsk` with facts:** `createAsk(type, inputType, outputType, factType, config)`, as `create` already has.
4. **What a page receives:** `Narrated` itself, as JSON: `{"agentType":…, "agentId":…, "event":{"type":"answered",…}, "position":{"seq":7,"at":…}}`. Every page that reads the stream has to look inside `event`. The chat example is changed here.
5. **The whole repository moves to the snapshots (Task 5):** `nessy-api` and Odyssey share codec, so the Odyssey module cannot move alone.
6. **A rename, in a commit of its own before Task 1:** `TellHarnessFactory` is now `HarnessFactory` and `TellHarnessConfig` is now `HarnessConfig`, since both also make asked agents. (`nessy-api` has a `HarnessConfig` too, until cutover.)

## Decided here, where the spec left it open

- **The slot is filled by its own task,** not by the one that calls `whenTurnEnds`. A callback that keeps failing cannot hold up an answer.
- **The mailbox holds a string that Nessy wrote.** The application's `MailboxFactory` has its own codecs, and they would not read `TurnStats` correctly.
- **`createAsk` opens and removes a mailbox at once.** Substrate allows mailboxes 30 minutes unless `substrate.mailbox.max-ttl` says more. Without this check the first `ask` would fail, not the start of the application.
- **`whenAnswered` inside a transaction starts listening after the commit.** Before it, Substrate would report the mailbox missing. After a rollback the listener is never called.
- **`await` looks for at least a quarter of a second,** so `await(Duration.ZERO)` finds an answer that is there.
- **`await` throws `IllegalStateException` if looking fails or the application is closing.** Empty means only that there is no answer yet.
- **An id nobody knows is `Expired`.** It cannot be told apart from one that ran out.
- **A cut-off answer is `Failed` for `String` too.**
- **An answer is checked against its schema, with `null` taken as absent.** OpenAI makes every optional property a required one that may be null.
- **A type that is not a JSON object is wrapped** as `{"value": …}`, as today's engine does, because vendors want an object. It also applies to a subagent's input, so an agent asked with a `String` can be a subagent.
- **A subagent must come from the same factory.** Otherwise the call and the question are not saved together, and a retry could ask twice.
- **Listeners run on a thread of the harness's own,** as today. A Pawl task holds one of a limited number of places, so a slow listener inside one could hold up agents.

## Global Constraints

- In `nessy-core` only `StoryEvents` and its test are added. No other file there changes.
- New public types in `org.jwcarman.nessy.harness` are only `AskHarness`, `PendingAnswer` and `AskOutcome`. If the work seems to need another, stop and report NEEDS_CONTEXT.
- Substrate types appear in the public API only in `HarnessFactory.of`.
- The model is never sent an agent id or an answer id.
- No `@SuppressWarnings`, star imports, inline fully-qualified names, or mocking library. No `Thread.sleep` in tests.
- Tests are named in `snake_case` sentences, with `@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)`. Exception-assertion lambdas hold exactly one call that can throw. Assert that a collection isn't empty before an all-match or none-match on it.
- Tests that need Postgres are `@Tag("container")` and use `Harnesses`.
- Logs at INFO and above hold no inputs, answers, arguments, results or vendor's words. They may name types, tools and exception classes.
- Javadoc says what is, in plain words. No history, no roads not taken.
- **The scoped build:** `./mvnw -q -U -Dmaven.repo.local=/private/tmp/claude-501/s/661752700799/scratchpad/m2-rc -pl :nessy-harness -am test -Dnessy.excludedGroups=live`. Never two Maven processes at once in this worktree. Check exit codes, never grep for success. The controller runs the whole reactor after Task 5 and at the end.
- Before each commit: `./mvnw -q spotless:apply license:format`. Commit messages end with `Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>`. Nothing is pushed.
- The worktree `ask-spike` shows a working throwaway version of Tasks 1 and 3. Read it, do not copy it: it has no stats, no checks and no tests of its limits.

## Review Focus

1. A caller asks and calls `whenAnswered` in one transaction. The listener hears the answer, not `Expired`. (Task 1)
2. Substrate still has its 30-minute limit. `createAsk` fails and names the setting. (Task 1)
3. `await(Duration.ZERO)` when the answer is already there returns it. (Task 1)
4. A model sends `null` for an optional property. The answer fits. (Task 2)
5. A listener takes minutes over each event. The agent's turns go on as fast as before. (Task 4)

## Files

In `nessy-harness/src/main/java/org/jwcarman/nessy/harness/` unless a path is given; tests beside them in `src/test`.

| File | What it does |
|---|---|
| `AskHarness`, `PendingAnswer`, `AskOutcome` | public (Task 1) |
| `StoredAnswer` | what is put in a mailbox, and how it is made from an agent's events (Task 1) |
| `Answers` | opens, owes, fills and finds slots (Task 1) |
| `RunningAskHarness` | an asked agent: a `RunningTellHarness` and its `Answers` (Task 1) |
| `Reports` | what `PawlCore` plans besides the core's own work (Tasks 1, 4) |
| `JsonShape` | the schema of a type, and reading what a model wrote for it (Task 2) |
| `SubagentCalls` | the calls that wait for another agent (Task 3) |
| `Audience` | the listeners of one harness (Task 4) |
| `db/changes/0004-create-asked.xml`, `0005-create-subagent-call.xml` | tables (Tasks 1, 3) |
| `nessy-core/…/engine/core/StoryEvents` | moved from `nessy-engine` (Task 4) |
| `nessy-narration-odyssey` | sends `Narrated` (Task 6) |

---

### Task 1: Asking, and the slot

Implementer: Sonnet. Review: Opus, because a lost answer is not acceptable.

**Files:**
- Create: the first five in the table, `0004-create-asked.xml`
- Modify: `HarnessFactory`, `HarnessConfig`, `RunningTellHarness`, `AgentTasks`, `AgentTask`, `PawlCore`, `Backlog`, `Tables`, `changelog.xml`, `nessy-harness/pom.xml`
- Test: `AskHarnessTest`, `StoredAnswerTest`, `PawlCoreTest`, `CrashTest`, `DoomedAgent`, `Harnesses`

**Interfaces:**
- Produces:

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

public sealed interface AskOutcome<O> {
  record Answered<O>(O value, TurnStats stats) implements AskOutcome<O> {}
  record Refused<O>(String category, TurnStats stats) implements AskOutcome<O> {}
  record Failed<O>(String reason, TurnStats stats) implements AskOutcome<O> {}
  record Terminated<O>() implements AskOutcome<O> {}
  record Expired<O>() implements AskOutcome<O> {}
}

// HarnessFactory
public static HarnessFactory of(
    DataSource dataSource, PlatformTransactionManager transactions, MailboxFactory mailboxes)
public <I, O> AskHarness<I, O> createAsk(
    AgentType type, Class<I> inputType, Class<O> outputType,
    Customizer<HarnessConfig<I, Void>> customizer)
public <I, O, F> AskHarness<I, O> createAsk(
    AgentType type, Class<I> inputType, Class<O> outputType, Class<F> factType,
    Customizer<HarnessConfig<I, F>> customizer)

// HarnessConfig
public HarnessConfig<I, F> keepAnswersFor(Duration kept)

// package-private
record StoredAnswer(Kind kind, String body, TurnStats stats) { enum Kind { ANSWERED, REFUSED, FAILED } }
static StoredAnswer StoredAnswer.of(AgentId agentId, TurnId turn, List<AgentEvent> events, Contents contents)
String Answers.open()                                         // the id; in the caller's transaction
void Answers.owe(AgentId agentId, TurnId turn, String id)     // in the transaction that starts the turn
void Answers.deliver(AgentId agentId, TurnId turn, Supplier<StoredAnswer> answer)
Mailbox<String> Answers.find(String id)
record Reports(boolean answer, boolean story) { static final Reports NONE }
PawlCore(TurnPolicy policy, List<Duration> retryPauses, Reports reports)
record AgentTask.DeliverAnswer(TurnId turn)                   // saved as "deliver-answer"
AskOutcome<O> RunningAskHarness.outcome(StoredAnswer stored)
```

In this task `outputType` must be `String.class`, and any other is an `IllegalArgumentException`. Task 2 lifts that.

- [ ] **Step 1: Add Substrate.** In `nessy-harness/pom.xml` set `<substrate.version>0.13.0-SNAPSHOT</substrate.version>`. Add `substrate-api` (compile), `substrate-core` and `substrate-postgresql` (test), each with `${substrate.version}`. Run the scoped build. Expected: exit 0.

- [ ] **Step 2: Write the failing tests of the rules.** `PawlCoreTest`: with `new Reports(true, false)` an answered, refused, failed or stopped turn plans exactly `DeliverAnswer(TURN)`, `ReportTurn(TURN)`, `TakeNext()`, in that order. With `Reports.NONE` it plans what it plans today. Give the existing tests `Reports.NONE`.

`StoredAnswerTest`, on events from `Stories`:

| Turn ends with | Expected |
|---|---|
| an answer of two text blocks, commentary between them | `ANSWERED`, the two texts joined |
| a truncated answer | `FAILED`, `"the answer was cut off"` |
| a refusal | `REFUSED`, its category |
| a failed inference | `FAILED`, the failure's reason |
| `TurnStopped` | `FAILED`, its reason |

In each, `stats` equals `TurnTally.of(events, TURN)`. One more test: events of a later turn do not change the first turn's answer.

- [ ] **Step 3: Run them.** Expected: they do not compile, since the types are missing. Implement `Reports`, `DeliverAnswer`, `StoredAnswer` and the `PawlCore` change. Run the scoped build. Expected: exit 0.

- [ ] **Step 4: Write `AskHarnessTest`,** failing. Extend `Harnesses` with a `Server`: a factory with a `DefaultMailboxFactory` on Postgres and a notifier of its own, closed by the test. Build it as `AskSpikeTest.Server` in the spike does, but with a plain `JacksonCodecFactory` for Substrate, not `StoredJson.CODECS`, as an application would.

| Test | Asserts |
|---|---|
| `an_answer_comes_back_and_can_be_read_again` | `Answered("fine", stats)` twice; `stats.modelCalls()` is 1 |
| `a_wait_that_runs_out_can_be_repeated` | empty while the model is held, then the answer; the model was asked once |
| `an_answer_that_is_there_is_found_without_waiting` | after a full wait, `await(Duration.ZERO)` has it |
| `asks_made_at_once_each_get_their_own_answer` | 10 asks of one agent, each answered with its own input |
| `a_refusal_and_a_failure_are_told_apart` | `Refused` with the category, `Failed` with the reason |
| `an_ask_that_rolls_back_leaves_nothing` | no row in `nessy_backlog`, `nessy_asked` or `substrate_mailbox`, no Pawl task |
| `waiting_inside_a_transaction_throws` | `IllegalStateException`; the question is still answered after the commit |
| `a_listener_added_in_the_transaction_that_asks_hears_the_answer` | exactly one `Answered` |
| `a_listener_added_in_a_transaction_that_rolls_back_hears_nothing` | nothing heard once a later ask of the agent is answered |
| `an_interrupted_wait_throws` | `InterruptedException`; a new wait gets the answer |
| `the_answer_is_found_by_its_id_after_a_restart` | from a second `Server`, the first one closed |
| `another_server_can_wait_for_the_answer` | asked on one, `whenAnswered` on the other |
| `an_id_nobody_knows_is_expired` | from `await` and from `whenAnswered` |
| `an_answer_that_ran_out_is_expired` | after moving `expires_at` into the past in SQL |
| `a_second_delivery_is_dropped` | the first value stays; the agent answers its next question |
| `a_callback_that_keeps_failing_does_not_hold_up_the_answer` | `whenTurnEnds` always throws; the answer comes |
| `a_told_agent_leaves_no_slot` | nothing in `nessy_asked`, no `deliver-answer` task |
| `an_agent_that_is_asked_needs_a_mailbox_factory` | `createAsk` on a two-argument factory: `IllegalStateException` |
| `a_mailbox_limit_that_is_too_short_is_found_at_once` | factory with a 30-minute limit: `IllegalArgumentException` whose message holds `substrate.mailbox.max-ttl` |
| `a_told_agent_cannot_keep_answers` | `create` with `keepAnswersFor`: `IllegalArgumentException` |

- [ ] **Step 5: Add the tables.** Changeset `nessy-harness-create-nessy_asked`: `nessy_backlog.answer_to VARCHAR(64)`, null for a told input. Table `nessy_asked`: `agent_type VARCHAR(64)`, `agent_id UUID`, `turn BIGINT` (the primary key, `pk_nessy_asked`) and `answer_to VARCHAR(64) NOT NULL`.

- [ ] **Step 6: Implement.** Points that the signatures and tests do not settle:
  - The id is a random UUID. The mailbox is named `nessy-answer/<type>/<id>`, and holds the `StoredAnswer` as a JSON string written with `StoredJson.CODECS`.
  - `RunningTellHarness.tell` and `ask` share one method, which takes a `Supplier<String>` for `answer_to` and calls it inside the transaction, after `backlog.lock`.
  - `deliver` works in one transaction: `DELETE FROM nessy_asked … RETURNING answer_to`, then the mailbox's `deliver`. `MailboxFullException` is logged at DEBUG. `MailboxExpiredException` and `MailboxNotFoundException` are logged at WARN. Anything else is thrown, so that the row stays and the task is tried again.
  - `DeliverAnswer` has the policy that `ReportTurn` has. Given up on, it is logged at ERROR.
  - `await` and `whenAnswered` map `Value` to `outcome(..)`, and `Expired`, `Deleted` and `MailboxNotFoundException` to `Expired`. If looking fails, `whenAnswered` logs it at WARN and subscribes again after `timing.pollEvery()`, until the harness closes: a database that is away for a moment must not lose the listener. It never calls the listener on the caller's thread. A listener that throws is logged by its exception's class.
  - "Inside a transaction" is `TransactionSynchronizationManager.isActualTransactionActive()`.

- [ ] **Step 7: Run the scoped build.** Expected: exit 0.

- [ ] **Step 8: Write the crash test.** Add `During.BEFORE_THE_ANSWER` to `DoomedAgent`: an asked agent that dies in the commit after the one that ended its turn, before anything is in the mailbox. It prints its answer id, which the test reads. `CrashTest`: `after_a_turn_ended_but_before_its_slot_was_filled_the_slot_is_still_filled` takes the agent up in this process and asserts that `answer(id)` is `Answered`, and that the model is not asked again. To see it fail, first run it with `DeliverAnswer` performed as a no-op, then restore it.

- [ ] **Step 9: Run the scoped build, then commit** `feat: agents that are asked, and answer in a slot`.

---

### Task 2: Typed answers

Implementer: Sonnet. Review: Sonnet.

**Files:**
- Create: `JsonShape`; Test: `JsonShapeTest`
- Modify: `RunningAskHarness`, `HarnessFactory`, `nessy-harness/pom.xml`; Test: `AskHarnessTest`

**Interfaces:**
- Consumes: `RunningAskHarness.outcome(StoredAnswer)`, `createAsk`.
- Produces:

```java
final class JsonShape<T> {
  static <T> JsonShape<T> of(Class<T> type)
  org.jwcarman.varve.Schema schema()
  T read(String json)   // IllegalArgumentException, saying what is wrong, if it does not fit
}
```

- [ ] **Step 1: Add** `methodical-schema` and `methodical-schema-validation`, `${methodical.version}`, compile.

- [ ] **Step 2: Write `JsonShapeTest`,** failing. With `record Verdict(boolean fraud, String why, Optional<String> note)`, a sealed interface with `@JsonTypeInfo`, an enum and `String[]`:

| Test | Asserts |
|---|---|
| `an_object_is_described_as_it_is` | root `type` is `object`; `required` is `fraud`, `why` |
| `what_is_not_an_object_is_wrapped` | for the sealed type, the enum, `String[]` and `String`: root `object`, `required` is `value`, `$defs` at the root |
| `what_is_wrapped_is_read_back` | `{"value":["a","b"]}` gives the array |
| `an_optional_property_may_be_absent_or_null` | both read, with an empty `note` |
| `a_missing_property_does_not_fit` | `{"fraud":true}` throws, and the message names `why` |
| `a_null_where_a_value_is_needed_does_not_fit` | `{"fraud":true,"why":null}` throws |
| `text_that_is_not_json_does_not_fit` | `"I think so"` throws |
| `a_description_is_passed_on` | `@Schema(description = "…")` on a component is in the schema |

- [ ] **Step 3: Implement.** Generate with `JsonSchemas.builder(mapper)`, `JakartaValidationAnnotations`, `OpenApiAnnotations` and `requireProperties()`, then `forReading(type)`: the settings that Varve gives its annotated tools. Wrap as `AnswerShape` in `nessy-engine` does. `read` parses, removes every object property that is null at any depth, checks with `SchemaValidator`, unwraps, then binds.

- [ ] **Step 4: Write the failing tests in `AskHarnessTest`.**
  - `a_typed_answer_comes_back`: `Answered(new Verdict(…))`, and every `InferenceOptions` the model saw has the schema.
  - `plain_text_is_asked_for_without_a_schema`: none of them has one.
  - `an_answer_that_does_not_fit_is_failed_and_not_asked_for_again`: `Failed`, a reason that starts with `"the answer did not fit: "`, and one model call.
  - `the_schema_is_given_with_tools_too`: a turn with a tool call has it on both model calls.

- [ ] **Step 5: Implement.** The schema goes into the options with `withAnswerSchema`, before `provider.validate`. An answer is read when it is looked at, not when it is delivered. Remove Task 1's limit to `String`.

- [ ] **Step 6: Run the scoped build, then commit** `feat: typed answers`.

---

### Task 3: Subagents

Implementer: Sonnet. Review: Opus.

**Files:**
- Create: `SubagentCalls`, `0005-create-subagent-call.xml`; Test: `SubagentTest`
- Modify: `HarnessConfig`, `HarnessFactory`, `AgentTasks`, `RunningTellHarness`, `Tables`, `changelog.xml`

**Interfaces:**
- Consumes: `JsonShape`, `RunningAskHarness.outcome`, `Answers.find`.
- Produces:

```java
// HarnessConfig
public HarnessConfig<I, F> subagent(
    String name, String description, AskHarness<?, ?> agent, Approver approver)

// SubagentCalls, package-private
record Open(IdempotencyKey key, AgentId agentId, String taskId, TurnId turn, Seq requestSeq,
    CallId callId, String tool, String answerId) {}
void begin(AgentId agentId, AgentEffect.CallTool effect, String taskId, Supplier<String> ask)
void listen(Duration every, BiConsumer<Open, StoredAnswer> finish)   // null if it expired
void remove(IdempotencyKey key)
void close()
```

- [ ] **Step 1: Write `SubagentTest`,** failing. The parent is told in one test and asked in the rest. The subagent has a tool that a person must approve. `AskSpikeTest` has the shape of the scripts.

| Test | Asserts |
|---|---|
| `the_answer_of_another_agent_is_the_result_of_the_call` | the parent's second model call holds it; `nessy_subagent_call` is empty; no task is open |
| `a_told_agent_can_have_one_too` | the same, by `whenTurnEnds` |
| `the_model_is_shown_the_input_of_the_subagent` | the descriptor's schema has the input's properties |
| `an_agent_asked_with_text_can_be_one` | input `String`: called with `{"value":"…"}` |
| `everything_restarts_while_the_subagent_waits_for_a_person` | first server closed, approved on the second: one lookup, two model calls of the subagent, two of the parent |
| `a_call_that_is_tried_again_asks_once` | the first attempt throws after `begin` committed: one turn of the subagent |
| `an_attempt_that_comes_after_the_call_was_finished_asks_nothing` | `begin` once more after the result is saved: one turn of the subagent, no row |
| `two_servers_that_both_listen_finish_a_call_once` | one `ToolSucceeded` in the parent's history |
| `each_call_gets_an_agent_of_its_own` | two calls in one request: two agent ids, both results |
| `a_refusal_is_a_failed_call` | text `"The other agent's model declined."` |
| `an_answer_that_does_not_fit_is_a_failed_call` | text starts with `"The other agent failed: "` |
| `an_answer_that_ran_out_is_a_failed_call` | text `"The other agent gave no answer in time."` |
| `arguments_that_do_not_fit_are_a_failed_call` | the subagent is never asked |
| `its_approver_is_asked_first` | a denied call never asks the subagent |
| `an_agent_of_another_factory_is_refused` | `IllegalArgumentException` when the parent is made |

- [ ] **Step 2: Add the table** `nessy_subagent_call`: `idempotency_key UUID` (the primary key), `agent_type VARCHAR(64)`, `agent_id UUID`, `task_id UUID`, `turn BIGINT`, `request_seq BIGINT`, `call_id VARCHAR(256)`, `tool VARCHAR(256)`, all not null, and `answer_id VARCHAR(64)`. An index on `agent_type`.

- [ ] **Step 3: Implement.** Points not settled above:
  - A subagent becomes a Varve `Tool` whose descriptor is made with `JsonShape`, and is bound like any other tool. `AgentTasks` handles its calls before it would reach the toolbox.
  - `begin` does it all in one transaction: lock the parent's backlog, and do nothing if the call is no longer outstanding. Otherwise insert with `ON CONFLICT DO NOTHING`, and only if a row was added, ask, and save the answer id. Without the check, a late attempt could ask again after the call was finished and its row removed. The subagent's `AgentId` is the call's idempotency key.
  - The task then returns `tellAndAwaitReply(new AgentCommand.DeferToolCall(turn, requestSeq, callId, context.deadline()))`. Its policy is `TaskPolicy.retrying(3)` with `timing.attempt()` and a total of `timing.approvalPatience()`.
  - Every server with the harness looks for open calls each `timing.pollEvery()`, on one virtual thread, and subscribes once to each. So it does not matter which server began a call.
  - Finishing works in one transaction: lock the parent's backlog. If the call is no longer outstanding, remove the row. Otherwise save the result and `machine.reply(..)`, and remove the row only if the reply is `Accepted`. If not, the next look tries again.
  - A task that is given up on removes its row, and the call fails as `PAST_DEADLINE` with `"The other agent gave no answer in time."`.
  - The harness stops looking before it closes its machine.

- [ ] **Step 4: Run the scoped build, then commit** `feat: agents as tools of other agents`.

---

### Task 4: Listeners

Implementer: Sonnet. Review: Sonnet. It does not depend on Tasks 2 and 3.

**Files:**
- Move: `StoryEvents` and `StoryEventsTest` from `nessy-engine` (`engine.narration`) to `nessy-core` (`engine.core`), changing the package line and the imports of those that use it
- Create: `Audience`; Test: `ListenerTest`, `PawlCoreTest`
- Modify: `AgentTask`, `PawlCore`, `AgentTasks`, `Agents`, `RunningTellHarness`, `HarnessConfig`

**Interfaces:**
- Consumes: `Reports` from Task 1.
- Produces:

```java
public HarnessConfig<I, F> listener(NarrationListener listener)   // each one given hears
record AgentTask.Narrate(Seq first, Seq last)                         // saved as "narrate"
final class Audience implements AutoCloseable {
  Audience(AgentType type, List<NarrationListener> listeners)
  boolean listening()
  void live(AgentId agentId, Narration.Live event)
  void story(AgentId agentId, AgentEvent event, Instant at)
}
```

- [ ] **Step 1: Move `StoryEvents`.** Run `./mvnw -q -U -Dmaven.repo.local=/private/tmp/claude-501/s/661752700799/scratchpad/m2-rc -pl :nessy-core,:nessy-engine -am test`. Expected: exit 0. Commit `refactor: StoryEvents in the core`.

- [ ] **Step 2: Write the failing tests.** `PawlCoreTest`: with `new Reports(false, true)` every decision that has events plans exactly one `Narrate` of their first and last number, before its other tasks. A decision without events plans none.

`ListenerTest`:

| Test | Asserts |
|---|---|
| `a_turn_is_told_from_start_to_end` | after sorting by position: the kinds of a turn with one approved call, numbered 1 to n without a gap |
| `a_saved_event_carries_the_number_and_the_time_it_was_saved_with` | equal to the machine's history |
| `the_model_is_heard_while_it_writes` | `Thinking`, then a `ThinkingDelta` and a `ContentDelta` for each piece, before `Answered` |
| `commentary_and_a_question_to_an_approver_are_told` | `Commentary`, `ApprovalSought` with the call's action line |
| `a_step_that_rolled_back_is_not_told` | tell and roll back, then tell and commit: one `TurnStarted` |
| `a_listener_that_throws_disturbs_nothing` | the turn is answered, and a second listener hears all of it |
| `a_slow_listener_does_not_hold_up_the_agent` | the listener is held at its first event: 20 agents all finish their turns |
| `nobody_listening_costs_nothing` | no `narrate` task is saved, and the model is called without a narrator |
| `an_asked_agent_is_heard_too` | the same kinds, and the slot is filled |

Let `ScriptedModel` tell a narrator pieces that a test gives it.

- [ ] **Step 3: Implement.** Points not settled above:
  - `Narrate` has `TaskPolicy.once(timing.attempt())`. It reads the machine's history for the range and gives each event to the `Audience`. Given up on, it is logged at DEBUG.
  - `Audience` has one virtual thread, which tells the listeners in turn. A listener that is `NarrationListener.Async` gets a thread for each event. A throw is logged by the exception's class. Once closed, it drops what it is given and never throws, since a narrator that throws would fail a model call.

- [ ] **Step 4: Run the scoped build, then commit** `feat: listeners hear what an agent does`.

---

### Task 5: The whole repository on the snapshots

Implementer: Sonnet. Review: Haiku, as the change is mechanical. Needs answer 5 above.

**Files:** the parent `pom.xml`, `nessy-harness/pom.xml`, and the files that import `org.jwcarman.codec.TypeRef`.

- [ ] **Step 1: Set the versions** in the parent: codec 0.12.0, substrate 0.13.0-SNAPSHOT, odyssey 0.12.0-SNAPSHOT, spring-boot 4.2.1. Rewrite the comments beside them to say what is true now. Move the `central-snapshots` repository there from `nessy-harness/pom.xml`, and drop that file's own codec and substrate versions.

- [ ] **Step 2: Follow the breaking changes:** `org.jwcarman.codec.TypeRef` is now `org.jwcarman.specular.TypeRef`, and its `getType()` is `type()`. Spring's codec bean is declared as `CodecFactory`, no longer `JacksonCodecFactory`. Change nothing else. If a test fails for another reason, report it; do not change what it asserts.

- [ ] **Step 3: The controller runs the whole reactor:** `./mvnw -B -U -Dmaven.repo.local=/private/tmp/claude-501/s/661752700799/scratchpad/m2-rc -T 4 clean verify -Dnessy.excludedGroups=live`. Expected: exit 0, and no fewer tests than the 3,726 before this plan. This is the first check of Odyssey 0.12 on Postgres, through the chat example.

- [ ] **Step 4: Commit** `build: codec 0.12, and Substrate and Odyssey snapshots`. A release needs their final versions first.

---

### Task 6: The number in the Odyssey stream

Implementer: Sonnet. Review: Sonnet.

**Files:**
- Modify: `AgentStreams`, `OdysseyNarrator`, their tests, `nessy-narration-odyssey/pom.xml`, `nessy-examples/chat-web/src/main/resources/static/app.js`, `nessy-examples/chat-web/README.md`, `docs/guides/narration.md`
- Test: `ResumedPageTest` in `nessy-narration-odyssey`

**Interfaces:**
- Produces: `OdysseyStream<Narrated> AgentStreams.stream(AgentType, AgentId)`. The SSE event name is still `OdysseyNarrator.nameOf(event)`.

- [ ] **Step 1: Write the failing tests.** `OdysseyNarratorTest`: a story event is published as the `Narrated` it came as, with its position. A live one has none. Every kind survives a round trip through JSON as a `Narrated`.

`ResumedPageTest`, tagged `container`: a `TellHarness` on Mimeo's Postgres with an `OdysseyNarrator`, Odyssey on Substrate's in-memory journal, and `AgentStreams` served through `MockMvc`. (Odyssey's `SubscriptionOverSpringMvcTest` shows how.) A page subscribes, and the model is held after `turn-started`. Take the last SSE id the page has, let the turn finish, and resume from that id. Assert:
  - the resumed ids are exactly those that came after it
  - both parts together, sorted by `position.seq`, are the agent's saved events, numbered 1 to n

- [ ] **Step 2: Implement.** In `app.js` only the listener in `listen()` changes: `handler(JSON.parse(e.data).event)`. In the guide and the README, say what the JSON holds, that saved events may arrive out of order, and that `position.seq` sorts them.

- [ ] **Step 3: Run** `./mvnw -q -U -Dmaven.repo.local=/private/tmp/claude-501/s/661752700799/scratchpad/m2-rc -pl :nessy-narration-odyssey,:nessy-spring-boot-autoconfigure -am test -Dnessy.excludedGroups=live`. Expected: exit 0.

- [ ] **Step 4: The controller opens the chat example** in a browser with a local model, sends one message, reloads the page during the answer, and sees one whole answer. No Java test runs this page's stream code.

- [ ] **Step 5: Commit** `feat: the number of each saved event in the Odyssey stream`.

---

### Task 7: Live, and the end

The controller does this, not a subagent.

- [ ] **Step 1: Add one live test each** to `LocalModelTest` and `AnthropicModelTest`: `uses_a_tool_and_gives_a_typed_answer`. An asked agent has to read an invoice with a tool to answer with `record Payable(String number, BigDecimal amount)`. Assert that the tool ran, that the outcome is `Answered` with the invoice's amount, and that a listener heard at least one `ContentDelta`.

- [ ] **Step 2: Run the local one.** If the model answers without calling the tool, that is the known risk in the spec. Report it with the model's name and the tokens used (input, output, cached, reasoning). Do not weaken the test, and do not change the design without James.

- [ ] **Step 3: Give James the command for the Anthropic one.** It costs money and needs his key.

- [ ] **Step 4: Run the whole reactor** as in Task 5, then `spotless:check license:check`. Expected: exit 0 for both.

- [ ] **Step 5: Final review** of the whole range by `final-reviewer` (Opus), with this plan, the spec, and the findings put aside along the way.

## Where the spec's proof is

| Spec | Task |
|---|---|
| 1 typed answer, by id, restart, second server | 1, 2 |
| 2 repeated wait, 3 asks at once, 4 rollback, 6 killed process | 1 |
| 5 subagent through a restart | 3 |
| 7 rolled-back step, throwing listener | 4 |
| 8 closed page | 6 |
| live, tools and a typed answer | 7 |
