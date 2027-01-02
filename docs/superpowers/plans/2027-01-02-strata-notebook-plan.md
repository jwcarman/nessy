# Every Stratum, the Notebook and the Plan: Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task.

**Goal:** An application or a feature can add to each stratum of Varve's `InferenceContext`, and the notebook and the plan install themselves on the new harness through it.

**Architecture:** What a model was shown is already in the record of each call, so nothing new is saved: later calls of a turn take their state and memory, and what was ambient earlier in the turn, from the records of that turn's calls.

**Spec:** `docs/superpowers/specs/2027-01-01-harness-builder-design.md`, "What the model is shown" and "Features".

## Global Constraints

Those of `2027-01-01-harness-builder.md`. Also: no timers, waiting loops or limits around a source that is slow or fails.

## Review Focus

- A call is made again after a crash or a failed model call: the state and memory are those of the turn's first record, even if the source says something else by now.
- A plan changes three times in a turn: each earlier text stays where it was, so the request only grows at its end.
- A source that returns null, blank text or throws.
- A note or a task that holds `</notebook>` or a line such as "No longer true:".
- Two agents of one type, or one id under two types: each sees its own notes and plan only.

---

### Task 1: The four settings

**Files:** `HarnessConfig`, `HarnessBuilder`, `BuilderSteps`, `ShownContext`, `Past` or `CallRecords` where the record is read, `AgentTasks`; test `StrataTest` (new), beside the existing tests of these.

**Produces:** on `HarnessBuilder.Settings` and `HarnessConfig`

```java
state(String name, BiFunction<AgentId, Turn, String> source)
memory(String name, BiFunction<AgentId, Turn, String> source)
ambient(String name, BiFunction<AgentId, Turn, String> source)
```

and on `HarnessConfig` only, `instructions(String text)`. `Turn` is Varve's, the turn under way as far as it has got. No new public type.

- The name is the `Section`'s kind, checked when given, by the rule `Section` has. One name twice in one stratum, whoever gave it, is refused by `build()`, and so is the name the harness uses there itself. One name in two strata is allowed.
- Null or blank shows nothing. What throws fails the attempt, as a contributor of the history does, and the log has the name and the class of the exception, no content.
- Sections are in the order given: the facts, then features', then the harness's own.
- State and memory are asked for the first call of a turn, outside any transaction. Each later call of that turn shows what the record of the first names, as the past does.
- Ambient is asked before each model call. Where the turn has got further, the earlier points show what was shown there, from the record of the call that led to that round.
- Instructions follow the harness's own after a blank line each, features' in order. Blank is refused. They are fixed by `build()`.

- [ ] **Step 1: Failing tests** in `StrataTest`, with a scripted provider that keeps each `InferenceContext`:
  `each_stratum_shows_what_was_given_under_its_name`, `state_and_memory_stay_the_same_for_a_turn_though_their_source_changes`, `a_call_made_again_shows_the_state_of_the_first`, `ambient_is_asked_before_every_call_and_what_was_said_earlier_stays`, `a_memory_source_is_given_the_input`, `nothing_is_shown_for_null_or_blank`, `a_source_that_throws_fails_the_attempt_and_is_asked_again`, `one_name_twice_in_a_stratum_is_refused`, `a_name_the_harness_uses_is_refused`, `a_feature_adds_to_the_instructions_after_the_harness_s_own`, `what_was_shown_is_saved_encrypted`.
- [ ] **Step 2:** See them fail. Implement. See them pass, with the tests of facts unchanged.
- [ ] **Step 3: Commit** `feat: an application can add to every stratum the model is shown`

### Task 2: The notebook and the plan

**Files:** `nessy-memory/notebook`, `nessy-planning`: poms (`nessy-harness` in place of the old tool API, `varve-tool-annotation` only if `toolMethods` needs it), `NotebookTools`, `PlanTools`, the changesets, the tests. Both had their sources and tests on main, and keep what they assert.

**Produces:** `NotebookTools.feature(Notebook)` and `PlanTools.feature(Plans)`, each a `Customizer<HarnessConfig>`, as on main. The tools' names, descriptions, argument names and what they answer stay word for word: they were tuned.

- The notebook's index is `state("notebook", ..)`, so it holds still for a turn. What a tool did in the turn is in its result. The plan is `ambient("plan", ..)`.
- Each tool is `Approver.allow()`: it changes only what the agent keeps for itself.
- The tools learn the agent from `ToolContext<?>`. A bad argument is a failed result the model can read.
- `nessy_note` has a UUIDv7 `id`, made in Java, as its key, and is ordered by it. `ordinal` and the query for the next one go. `(agent_type, agent_id, note_id)` is unique. The plan's `ordinal` is its place in the list, and stays.
- The public records of the old tools' arguments, and `index(..)` and `plan(..)`, go where annotated methods replace them.

- [ ] **Step 1:** Move the tests, then add `a_note_written_in_a_turn_is_in_the_index_of_the_next`, `the_plan_is_shown_as_it_is_before_each_call`, `agents_keep_their_notes_apart` and the same for the plan, each on a harness with a scripted provider.
- [ ] **Step 2:** See them fail. Implement. Whole build. **Commit** `feat!: the notebook and the plan install themselves on the new harness`

### Task 3: In the web chat

**Files:** `nessy-examples/chat-web`: `ChatConfiguration`, pom, `ContentColumnsTest`'s allowlist, README; what the page shows for them on main.

- [ ] **Step 1:** Install both as features. Main's test that the notebook's and the plan's tools are offered once each comes back.
- [ ] **Step 2:** Run it against the local model in a browser: a preference is remembered and used in the next turn, and a task of several steps makes a plan. The report has what was seen.
- [ ] **Step 3: Commit** `feat: the web chat keeps notes and a plan`
