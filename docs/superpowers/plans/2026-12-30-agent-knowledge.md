# Agent Knowledge Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A `TellHarness` whose tools establish typed facts, which the model is shown, which decide the tools it is offered, and which enrichers turn into evidence.

**Architecture:** Facts are rows in a new table, `nessy_fact`, numbered by the event they were saved with, so what was known at any event can be worked out. A tool call's result and its facts are saved in one transaction, by telling the machine directly. The core (`nessy-core`) is not touched.

**Tech Stack:** Java 25 (`ScopedValue`), Varve 0.1.0-SNAPSHOT, Methodical 0.15.0-SNAPSHOT, Pawl 0.2.0, codec 0.12.0, Jackson 3, Spring JDBC, Postgres, Migratory, JUnit 6, AssertJ, Awaitility, Mimeo.

**Spec:** `docs/superpowers/specs/2026-12-30-agent-knowledge-design.md`

## Ruled by James, 2026-12-30

**Establishing a known fact does nothing only if it is the latest of its type. Otherwise it becomes the newest.** After `ReasonGiven("too big")`, `ReasonGiven("damaged")` and `ReasonGiven("too big")` again, `latest` says "too big". The old row is ended and a new one written, and the model isn't told that anything was refuted.

## Decided here, where the spec left it open

- **`nessy_fact` has two end columns, `refuted_at` and `cleared_at`,** and not one with a kind. Clearing marks every row, the refuted ones too. Otherwise `clearKnowledge()` with nothing known would leave no trace, and the model would go on being told what was refuted before it.
- **A fact is also shown as refuted if it was known when the active turn began,** even when the turn that established it was refused and so isn't in the context. `state` still shows that fact until the turn ends.
- **A fact must be equal to what is read back.** `establish` writes and reads it, and throws `IllegalArgumentException` if they differ, as with an array. It could never be refuted.
- **The family is a sealed interface.** Records can't extend a class.
- **A stand-in is offered only for a name that a vendor would take:** `[a-zA-Z0-9_-]{1,64}`. Models make names up, and one bad name in the list would fail every later request. Stand-ins don't depend on `knowledge(...)`.
- **`nessy-harness` depends on `methodical-core`,** because `ToolContexts.resolver()` returns its type.
- **Left out:** naming the kinds of fact in the warning at three refusals. That warning isn't built yet.

## Global Constraints

- `nessy-core` and its tests are not changed at all.
- New public types are only these, in `org.jwcarman.nessy.harness`: `Knowledge`, `AgentContext`, `ToolContext`, `InputContext`, `KnowledgeRenderer`, `KnowledgeConfig`, `KnowledgeEnricher`, `ToolContexts`. Everything else is package-private. If the work seems to need another, stop and report NEEDS_CONTEXT.
- No `@SuppressWarnings`, star imports, inline fully-qualified names, or mocking library. No `Thread.sleep` in tests.
- Tests are named in `snake_case` sentences, with `@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)`. Exception-assertion lambdas hold exactly one call that can throw. Assert that a collection isn't empty before an all-match or none-match on it.
- Tests that need Postgres are `@Tag("container")` and use `Harnesses`.
- Nessy's logs hold no facts, arguments, content or results. They may name types and tools.
- Javadoc says what is, in plain words. No history, no roads not taken.
- Scoped builds only: `./mvnw -q -pl :nessy-harness -am test -Dnessy.excludedGroups=live`, called **the scoped build** below. Never two Maven processes at once in this worktree. Check exit codes, never grep for success. The controller runs the whole reactor once, at the end.
- Before each commit: `./mvnw -q spotless:apply license:format`. Commit messages end with `Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>`. Nothing is pushed.

## Review Focus

1. A customer changes their mind and changes it back. `latest` returns what they said last. (Task 1)
2. A fact from a refused turn is refuted in a later one. The model is told, since `state` still shows it. (Task 2)
3. `clearKnowledge()` when nothing is known, but something was refuted earlier. The model is no longer told of it. (Task 2)
4. A fact that isn't equal to what is read back, such as a record with an array. It is refused when it is established, not silently kept for good. (Task 3)
5. A model invents a tool name that no vendor would accept as a tool. It isn't offered as a stand-in. (Task 5)

## Files

All in `nessy-harness/src/main/java/org/jwcarman/nessy/harness/`, tests beside them in `src/test`.

| File | What it does |
|---|---|
| `Knowledge`, `AgentContext`, `ToolContext`, `InputContext`, `KnowledgeRenderer` | public types (Task 1) |
| `FactFamily` | checks a family, and writes and reads its facts (Task 1) |
| `Known` | the one `Knowledge`: an immutable list (Task 1) |
| `Changes` | what one tool or input establishes, refutes and clears (Task 1) |
| `Facts`, `FactLog` | the table; and what was known and refuted at an event (Task 2) |
| `KnowledgeConfig`, `KnowledgeEnricher`, `ToolContexts` | public (Tasks 3 and 4) |
| `AgentKnowledge` | what one harness does with its facts, or nothing if it has none (Tasks 3 to 5) |
| `ShownContext` | makes the `InferenceContext`, taken out of `AgentTasks` (Task 5) |

---

### Task 1: Facts in memory

**Files:** Create the five public types, `FactFamily`, `Known`, `Changes`. Test: `FactFamilyTest`, `ChangesTest`, `KnowledgeRendererTest`, and `ReturnFact` (the spec's three records, with `OrderConfirmed(String order)`), which every later test uses.

**Interfaces — produces:**

```java
public interface Knowledge<F> {                       // oldest first
  List<F> all();
  <T extends F> List<T> all(Class<T> type);
  <T extends F> Optional<T> latest(Class<T> type);
  boolean has(Class<? extends F> type);
}
public interface AgentContext<F> { AgentId agentId(); TurnId turn(); Knowledge<F> knowledge(); }
public interface ToolContext<F> extends AgentContext<F> { IdempotencyKey idempotencyKey(); void establish(F fact); void refute(F fact); }
public interface InputContext<F> extends AgentContext<F> { void establish(F fact); void refute(F fact); void clearKnowledge(); }
@FunctionalInterface public interface KnowledgeRenderer<F> {
  String render(Knowledge<F> known, List<F> refuted);
  static <F> KnowledgeRenderer<F> eachFact(Function<? super F, String> line);
}
record Known<F>(List<F> all) implements Knowledge<F> {}
final class FactFamily<F> {
  static <F> FactFamily<F> of(Class<F> type);         // IllegalArgumentException if it will not do
  Class<F> type();
  String nameOf(F fact);                              // the simple name of its record
  byte[] write(F fact);                               // IllegalArgumentException unless what is read back is equal
  F read(String name, byte[] body);                   // UnreadableFact, which names the type and never the body
}
final class Changes<F> {
  void establish(F fact); void refute(F fact); void clear();
  boolean cleared(); boolean isEmpty();
  List<Change<F>> inOrder();                          // record Change<F>(F fact, boolean established)
  List<F> appliedTo(List<F> known);
}
```

`UnreadableFact` is a package-private `RuntimeException` nested in `FactFamily`. Codecs come from `StoredJson.CODECS.create(recordClass)`, made in `of`.

- [ ] **Step 1: Write the failing tests**
  - `FactFamilyTest`: refuses, with `IllegalArgumentException`, an interface that isn't sealed; one with a permitted type that isn't a record (a nested sealed interface); one with two records of the same simple name (nested in different classes). Reads back what it writes. `write` refuses a record holding an `int[]`. `read("Gone", body)` throws `UnreadableFact` with "Gone" in its message.
  - `ChangesTest`, with `A = ReasonGiven("too big")`, `B = ReasonGiven("damaged")`, `C = CustomerVerified()`:

```java
establish(C)                     appliedTo([A])    -> [A, C]
establish(A)                     appliedTo([A, C]) -> [A, C]     // the latest of its type already
establish(A)                     appliedTo([A, B]) -> [B, A]     // changed back
refute(A)                        appliedTo([A, C]) -> [C]
refute(A)                        appliedTo([C])    -> [C]
establish(A), refute(A)          appliedTo([])     -> []
refute(A), establish(A)          appliedTo([A, B]) -> [B, A]
clear()                          appliedTo([A, C]) -> []
establish(C), clear(), establish(A) appliedTo([B]) -> [A]
```

  - `KnowledgeRendererTest`: `eachFact` gives exactly these, leaves out a line that is null or blank, and gives `""` when nothing is left:

```
The customer's identity is verified.
No longer true:
Order 7 is confirmed.
```

- [ ] **Step 2: Run the scoped build.** Expected: it doesn't compile, since the types aren't there.
- [ ] **Step 3: Implement.** `Changes` keeps the last change of each fact, in the order those were made: a `LinkedHashMap` from which a fact is removed before it is put again. `clear()` drops the changes before it.
- [ ] **Step 4: Run the scoped build.** Expected: exit 0.
- [ ] **Step 5: Commit** `feat: facts, and what is known of them`

---

### Task 2: The table

**Files:** Create `src/main/resources/org/jwcarman/nessy/harness/db/changes/0002-create-fact.xml`, `Facts`, `FactLog`. Modify the changelog that includes `0001-create-tables.xml`: add the include after it. Test: `FactLogTest`, `FactsTest` (container).

**Table `nessy_fact`:** `id BIGINT` autoincrement primary key; `agent_type VARCHAR(64)`; `agent_id UUID`; `fact_type VARCHAR(255)`; `body BYTEA`; `turn BIGINT`; `call_id VARCHAR(256)` nullable, empty for an input; `established_at BIGINT`; `refuted_at BIGINT` nullable; `cleared_at BIGINT` nullable. The rest not null. Index on `(agent_type, agent_id, id)`. The three `_at` columns hold event numbers, and a comment says so.

**Interfaces:**
- Consumes: Task 1.
- Produces:

```java
final class Facts<F> {
  Facts(JdbcTemplate operations, AgentType type, FactFamily<F> family);
  FactLog<F> read(AgentId agentId);                   // every row, oldest first
  /** Needs a transaction and the backlog's lock. */
  void save(AgentId agentId, Seq at, TurnId turn, Optional<CallId> callId, Changes<F> changes);
}
record FactLog<F>(List<Row<F>> rows) {                // Row reads its fact only when it is asked for
  List<F> known(Seq at);                              // established by then, and neither refuted nor cleared
  List<F> knownNow();
  List<F> refuted(Seq at, Seq turnBegan, Set<TurnId> inContext);
  boolean changed(Seq after, Seq upTo);               // any of the three numbers in (after, upTo]
}
```

**`refuted(at, turnBegan, inContext)`** is the rows with `refuted_at <= at`, not cleared by `at`, whose fact isn't equal to one known at `at`, and which either

- were established in a turn of `inContext`, or
- were known at `turnBegan` and refuted after it.

In the order they were refuted, each equal fact once.

- [ ] **Step 1: Write the failing tests**
  - `FactLogTest`, on rows made by hand: what was known before, at and after a refutation; a refuted fact is given while its turn is in the context and not after; one that was established again isn't given; **one whose turn is not in the context is given if it was known when the turn began** (Review Focus 2); after a clear, neither known nor refuted are given; an unreadable row that is cleared doesn't matter to `knownNow()`, and an open one throws `UnreadableFact`.
  - `FactsTest`: saves and reads back in order; two changes at different events, and `known` as of each; clearing marks the refuted rows as well, **also when nothing is known** (Review Focus 3); changing back (`A`, `B`, `A`) leaves three rows, the first refuted at the third's event, and `refuted` is empty; a rolled-back transaction leaves nothing; another agent's facts and another type's aren't seen.
- [ ] **Step 2: Run the scoped build.** Expected: it doesn't compile.
- [ ] **Step 3: Implement.** `save` reads the open rows and applies the changes with the same rules as `Changes.appliedTo`. To change back is to set `refuted_at` on the old row and insert a new one.
- [ ] **Step 4: Run the scoped build.** Expected: exit 0.
- [ ] **Step 5: Commit** `feat: an agent's facts are saved with the event they came with`

---

### Task 3: Tools establish facts

The risky one: it changes how every tool call's result is saved. Its review runs on Opus.

**Files:** Create `KnowledgeConfig`, `ToolContexts`, `AgentKnowledge`. Modify `TellHarnessConfig`, `TellHarnessFactory`, `RunningTellHarness`, `Agents`, `AgentTasks` (`call`, `givenUp`), `nessy-harness/pom.xml`. Test: `ToolContextsTest`, `KnowledgeTest` (container), `CrashTest`, `DoomedAgent`, `AgentTasksTest`, `TellHarnessConfigTest`, `LoggingTest`.

**Interfaces:**
- Consumes: Tasks 1 and 2.
- Produces:

```java
// TellHarnessConfig<I>. IllegalStateException the second time.
public <F> TellHarnessConfig<I> knowledge(Class<F> type, Customizer<KnowledgeConfig<I, F>> customizer);
public final class KnowledgeConfig<I, F> {}           // its methods come with Tasks 4 and 5
public final class ToolContexts { public static ParameterResolver<Object> resolver(); }
// TellHarnessFactory. IllegalArgumentException if there is no such type, or it does not have these facts.
public <F> Knowledge<F> knowledge(AgentType type, AgentId agentId, Class<F> factType);

final class AgentKnowledge<I, F> {                    // one per harness; without knowledge(...) it knows nothing and reads nothing
  ToolRun<F> forTool(AgentId agentId, TurnId turn, CallId callId, IdempotencyKey key);
}
final class ToolRun<F> implements ToolContext<F> {    // safe for threads; establish and refute throw IllegalStateException once it is closed
  ToolResult call(Supplier<ToolResult> tool);         // runs it where ToolContexts.resolver() finds this
  boolean wrongFamily();                              // a parameter asked for facts this harness does not have
  void saveAt(Seq at);
}
// Agents gains: how a call's result is saved
Completion complete;   // void complete(AgentId, AgentCommand.CompleteToolCall, Consumer<Seq> ifRecorded)
```

**`ToolContexts.resolver()`** binds a parameter whose raw type is `ToolContext`. Its argument must be a class, or `?`, which takes any harness. Anything else is an `IllegalArgumentException` when the tool is made. The running call is found through a `ScopedValue`, so the resolver is the same for every harness. Outside a call it throws `IllegalStateException`. If the class isn't exactly the harness's family, it marks the `ToolRun` and throws. `AgentTasks` looks at the mark and not at the exception, which Methodical may have wrapped.

**Saving a result**, in `RunningTellHarness`, in one transaction, for every tool call whether or not there is knowledge:

1. `backlog.lock(agentId)`;
2. `machine.tell(...)` with the `CompleteToolCall`;
3. if it returned events, `ifRecorded` gets the first one's number, and the facts are saved with it. If not, nothing is.

`AgentTasks.call` then returns `TaskOutcome.done()`. A failed result passes a consumer that does nothing.

**A tool that isn't run.** If a fact can't be read, or the family is the wrong one, the call fails with `CallFailure.FAILED` and exactly this message, and an ERROR log names the agent, the tool and the type at fault:

`The tool could not be run. Nothing was done.`

**A task that Pawl gives up on after its result was saved.** `givenUp` for a `CallTool` first asks `isDue(...)`. If it isn't, it returns nothing and logs nothing above DEBUG.

- [ ] **Step 1: Dependencies.** `methodical-core` at a new property `methodical.version` 0.15.0-SNAPSHOT, and `varve-tool-annotation` in test scope. Run `./mvnw -q -pl :nessy-harness -am dependency:resolve`. Expected: exit 0. Tests' tool methods take only a `ToolContext`, since nothing here is compiled with `-parameters`.
- [ ] **Step 2: Write the failing tests**
  - `ToolContextsTest`: binds `ToolContext<ReturnFact>`, `ToolContext<?>`; leaves a `String` alone; refuses `ToolContext<? extends ReturnFact>`; outside a call it throws `IllegalStateException`.
  - `KnowledgeTest`, each on a real harness with a scripted model:
    - `a_tool_establishes_a_fact` and the factory's `knowledge` gives it, saved at the number of its `ToolSucceeded`
    - `two_tools_side_by_side_both_establish_theirs` (a `CyclicBarrier` holds them together)
    - `a_tool_sees_its_own_changes_at_once`
    - `a_tool_that_throws_changes_nothing`, and `a_tool_that_returns_a_failure_changes_nothing`
    - `a_slow_attempt_that_was_given_up_on_changes_nothing`: attempt timeout 1 second, the tool waits for a latch until its call has failed with `PAST_DEADLINE`, then establishes and returns. `factory.close()` waits for it. No row.
    - `two_attempts_save_the_facts_of_one`: `TaskPolicy.retrying(2)` with an attempt timeout of 1 second, the first attempt held until the second is recorded. One row, from the second.
    - `a_method_that_asks_for_other_facts_is_not_run`, and `a_tool_is_not_run_when_a_fact_cannot_be_read` (its `fact_type` changed to `Gone` by SQL): the tool's counter is 0 and the model is shown the message above
    - `a_harness_without_knowledge_still_gives_a_tool_its_agent_turn_and_key`
    - `a_fact_that_reads_back_differently_is_refused` (Review Focus 4)
    - `reading_the_knowledge_of_an_unknown_type_or_of_other_facts_is_refused`
  - `TellHarnessConfigTest`: refused with a family that isn't sealed; `knowledge` twice is refused.
  - `LoggingTest`: a fact that holds a secret word is established, refused for not reading back, and unreadable; the word is in no log at INFO or above.
  - `CrashTest`, with a payments tool that also establishes a fact: killed during the call, there is no fact and the model hears that nobody knows. **Killed after the result was saved** (`During.AFTER_A_RESULT`): one payment, one fact, the model is shown "paid", and nothing logs "nobody knows". `DoomedAgent` does this with a `DataSourceTransactionManager` whose `doCommit` halts the process right after the commit that made the row in `nessy_fact` visible to another connection.
- [ ] **Step 3: Run the scoped build.** Expected: it doesn't compile.
- [ ] **Step 4: Implement.** The knowledge a `ToolRun` starts from is read before the tool runs. `AgentTasks` handles one `AgentKnowledge<?, ?>` and never names `F`.
- [ ] **Step 5: Run the scoped build.** Expected: exit 0, with every earlier test of the module unchanged but for constructor arguments.
- [ ] **Step 6: Commit** `feat: tools establish facts, saved with their result or not at all`

---

### Task 4: Facts from input, and facts as evidence

**Files:** Create `KnowledgeEnricher`. Modify `KnowledgeConfig`, `TellHarnessConfig`, `AgentKnowledge`, `RunningTellHarness` (`feed`, `start`), `AgentTasks` (`approve`). Test: `KnowledgeTest`, `ApprovalTest`.

**Interfaces:**
- Consumes: Task 3.
- Produces:

```java
@FunctionalInterface public interface KnowledgeEnricher<F> { void enrich(ApprovalRequest request, AgentContext<F> context); }
// KnowledgeConfig<I, F>
public KnowledgeConfig<I, F> factsFromInput(BiConsumer<I, InputContext<F>> facts);   // the last one given
public KnowledgeConfig<I, F> enricher(KnowledgeEnricher<F> enricher);                // each one given, in order
// TellHarnessConfig<I>
public TellHarnessConfig<I> enricher(ApprovalEnricher enricher);                     // each one given, in order, before those above
```

`factsFromInput` runs in `RunningTellHarness.start`, inside the `try` that makes an input `Unusable`, with the turn `idle.seq().next().opensTurn()`. It is not run when an input is only told. Its changes are saved after `machine.tell`, at the number of the `TurnStarted`. Its Javadoc says that it may run again, so it must only compute.

Enrichers run in `AgentTasks.approve`, after the request is made and before the approver is asked. What they throw is thrown: the task is tried three times, and then the call isn't approved.

- [ ] **Step 1: Write the failing tests**
  - `KnowledgeTest`: facts from input are known when the turn starts, at the number of its `TurnStarted`; they aren't made while the agent is busy; `clearKnowledge` empties the knowledge; `an_input_whose_facts_cannot_be_made_does_not_lose_the_one_told_behind_it`: the first is refused to its teller when the agent is idle, and when it was busy both rows stay in the backlog.
  - `ApprovalTest`: plain enrichers run before typed ones; an enricher that throws three times leaves the call unapproved ("Nobody approved it.") and the approver is never asked; **the return scenario**: the customer claimed an order and nothing confirmed it, so the approver denies `create_return`, and the saved `ToolDenied` holds evidence without `order.confirmed`. Once `OrderConfirmed` is established it approves, and the saved evidence has it.
- [ ] **Step 2: Run the scoped build.** Expected: it doesn't compile.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run the scoped build.** Expected: exit 0.
- [ ] **Step 5: Commit** `feat: facts come from input, and become evidence`

---

### Task 5: What the model is shown and offered

**Files:** Create `ShownContext`. Modify `KnowledgeConfig`, `AgentKnowledge`, `AgentTasks.infer`, which hands over the making of its context. Test: `ShownContextTest`, `KnowledgeTest`.

**Interfaces:**
- Consumes: Tasks 2 to 4.
- Produces:

```java
// KnowledgeConfig<I, F>, the last one given of each
public KnowledgeConfig<I, F> knowledgeRenderer(KnowledgeRenderer<F> renderer);
public KnowledgeConfig<I, F> offerToolWhen(BiPredicate<ToolDescriptor, AgentContext<F>> offered);
final class ShownContext { InferenceContext of(AgentId agentId, TurnId turn, List<AgentEvent> events, Transcript.Story story); }
```

- **`state`:** one `Section("knowledge", text)`, rendered as of the turn's `TurnStarted`.
- **`ambient`:** the nth exchange of the active turn belongs to the turn's nth `ActionsRequested`. If anything changed between that event and the next one (or the last event there is), the exchange is made again with a section rendered as of the end of that stretch. Otherwise its ambient stays empty.
- Blank text means no section. Turns of the context are all but the refused ones.
- **Tools:** the harness's own, in their order: those `offerToolWhen` says yes to, and those called in a turn of the context. Then stand-ins, in the order they were first called: `new ToolDescriptor(name, "No longer available", new Schema("{\"type\":\"object\"}"))`, for names that match `[a-zA-Z0-9_-]{1,64}`.
- `offerToolWhen` is given the knowledge as it is now, and what it throws is thrown, so Pawl makes the attempt again, three times at most.

- [ ] **Step 1: Write the failing tests**
  - `ShownContextTest`, on events and rows made by hand: facts in `state`, unchanged after a round that changed them, with that round's exchange carrying the new text; a round that changed nothing carries nothing; two rounds that changed something each carry their own; a refuted fact is under "No longer true:" in the next turn's `state` too; without a renderer nothing is shown; **a made-up name such as `pay.now!` gets no stand-in** (Review Focus 5).
  - `KnowledgeTest`: a tool establishes a fact, and the next model call shows it and offers the tool that needs it; a tool called earlier is still offered though `offerToolWhen` says no, also after `clearKnowledge`; a harness made again without a tool offers a stand-in for it, and a call to that fails; when `offerToolWhen` throws once the turn still succeeds, and when it always throws the turn fails after three tries; **the second call's context equals the first's in everything before the active turn**.
- [ ] **Step 2: Run the scoped build.** Expected: it doesn't compile.
- [ ] **Step 3: Implement.** `ShownContext` reads the facts once for each call, and not at all without `knowledge(...)`.
- [ ] **Step 4: Run the scoped build.** Expected: exit 0.
- [ ] **Step 5: Commit** `feat: the model is shown what is known, and offered tools by it`

---

### Task 6: Say how to use it, and prove it whole

**Files:** Create `KnowledgeExampleTest` (container). Modify the Javadoc of `TellHarnessConfig.knowledge` and `KnowledgeConfig`, and both specs.

- [ ] **Step 1: Write `KnowledgeExampleTest`** with the spec's own sample: the tool, the whole `knowledge(...)` block and the web page's read, compiled as they are written there. One conversation: the customer gives a reason, `create_return` isn't offered, the order is confirmed and the customer verified, `create_return` is offered, approved on the evidence, and done.
- [ ] **Step 2: Run the scoped build.** Expected: exit 0. If the sample has to differ from the spec, correct the spec.
- [ ] **Step 3: Javadoc** on `knowledge(...)` says what the spec leaves to the guide: what was said and what was confirmed are different types, and evidence comes from what was confirmed; `offerToolWhen` says what is useful and not what is allowed; the renderer uses no clock and looks nothing up; descriptions present a customer's words as what was said.
- [ ] **Step 4: Specs.** In the knowledge spec: the status, and the two end columns. In the first-slice spec: tools have the idempotency key.
- [ ] **Step 5: Commit** `docs: how an agent's knowledge is used`
- [ ] **Step 6 (controller): the whole reactor,** `./mvnw -q -T 4 clean verify -Dnessy.excludedGroups=live`. Expected: exit 0. Then the final review.

## Where each "Done when" is proved

| Spec | Task | Spec | Task |
|---|---|---|---|
| 1 | 5 | 8 | 4 |
| 2, 3, 5, 6, 12 | 3 | 9 | 5 |
| 4 | 3 (`CrashTest`) | 10 | 2 and 5 |
| 7 | 5 | 11, 13 | 4 |
| | | 14 | 6 (the whole reactor; `git diff` shows no change in `nessy-core`) |
