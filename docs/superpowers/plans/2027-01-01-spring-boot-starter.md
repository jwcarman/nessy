# Spring Boot Starter Implementation Plan

> **On hold after Task 2.** Tasks 3 to 8 are to be reworked for `2027-01-01-harness-builder-design.md` once that is built. Do not carry them out as written.

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A Spring Boot application gets working agents from one dependency, a few properties and one bean for each kind of agent, and stops within a bounded time.

**Architecture:** The harness moves to Pawl 0.4.0, and gains `start()`, `close(Duration)` and settings for every harness. An auto-configuration makes a `HarnessFactory` from the application's database, Substrate's mailboxes and Varve's providers, and starts and stops it with Spring's lifecycle. The starter module holds dependencies only.

**Tech Stack:** Java 25, Spring Boot 4.2.1, Pawl 0.4.0, Varve 0.1.0, Substrate 0.13.0-SNAPSHOT, Codec, migratory 0.2.0, Postgres, JUnit, AssertJ, Awaitility, Mimeo.

**Spec:** `docs/superpowers/specs/2027-01-01-spring-boot-starter-design.md`

## Before Task 1

Pawl 0.4.0 must be on Maven Central:

```bash
curl -s https://repo1.maven.org/maven2/org/jwcarman/pawl/pawl-core/maven-metadata.xml | grep 0.4.0
```

Check `pawl-postgres` and `pawl-test` the same way. If any is missing, stop. Never install a local Pawl into `~/.m2`. Checked on 2027-01-01: all three are there, and the released API is the one Task 1 uses.

## Global Constraints

- Work on `next-generation` in `.claude/worktrees/next-generation`. Never push or merge.
- Public API added to the harness is exactly: `HarnessFactory.start()`, `HarnessFactory.close(Duration limit)`, and two overloads of `HarnessFactory.of(..)` with a last parameter `List<Customizer<HarnessConfig<?, ?>>> everyHarness`. Any other new public type or method needs James's yes first.
- Public types of the auto-configuration module are its auto-configuration classes and `NessyProperties`. Everything else is package-private.
- Artifacts: `nessy-spring-boot-autoconfigure` and `nessy-spring-boot-starter`, in `nessy-spring-boot/autoconfigure` and `nessy-spring-boot/starter`. Package: `org.jwcarman.nessy.spring.boot`.
- Properties: `nessy.provider` and `nessy.model` only.
- No Substrate type in any public signature beyond `MailboxFactory`, which is there already.
- No suppressed warnings, no star imports, no mocking library. Every source file carries the Apache header.
- Tests have prose names, as the harness's tests do. An exception-assertion lambda holds one call that can throw. Tests on a database are tagged `container`, and no test needs a key or a model over the network.
- Javadoc and docs are in plain American English and describe what is, not what was.
- Use the latest GA version of anything newly added, pinned exactly. Versions of `spring-*` and Boot artifacts come from Boot's BOM, imported last in the module that needs it and never in the root POM.
- One Maven run at a time. Build in a copy of the worktree, because the editor's Java server writes into `target/`:
  `/private/tmp/claude-501/s/661752700799/scratchpad/build.sh <maven args>` copies and then runs there, and prints `maven exit N`. Judge a run by that exit code. Below, `BUILD` stands for that script.
- Formatting runs in the worktree: `./mvnw -q spotless:apply license:format`, then `./mvnw -q spotless:check license:check`.
- The whole build, `BUILD -q clean verify -Dnessy.excludedGroups=live`, runs once for each task, before its last commit.
- Commit messages end with `Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>`.

## Review Focus

Inputs and failures the spec implies and that are most likely to bite, each with the task that tests it:

1. An agent bean is made, the application restarts, and work saved before is never taken up because nothing called `start()`. Expected: it is taken up, under lazy initialization too. (Task 7)
2. `createAsk` fails on a fresh application because Substrate allows a mailbox 30 minutes. Expected: it works with nothing set. (Task 5)
3. A model call hangs while the application stops. Expected: the stop ends within the limit, and a second close returns at once. (Tasks 3 and 7)
4. Somebody waits on `PendingAnswer.await` while the factory closes with a limit. Expected: the wait ends before `close(limit)` returns. (Task 3)
5. An agent's own history is refused because one was given for every harness. Expected: the agent's own replaces it. (Task 4)

## Files

| File | Change | Task |
|---|---|---|
| `nessy-harness/pom.xml` | Pawl 0.4.0 | 1 |
| `nessy-harness/.../PawlCore.java`, `AfterTurns.java`, `RunningTellHarness.java`, `HarnessFactory.java` | the new builder | 1 |
| `RunningTellHarness.java`, `HarnessFactory.java`, `Audience.java` | starting | 2 |
| `RunningTellHarness.java`, `RunningAskHarness.java`, `HarnessFactory.java`, `SubagentCalls.java` | stopping | 3 |
| `HarnessFactory.java`, `HarnessConfig.java` | settings for every harness | 4 |
| `nessy-spring-boot/**`, root `pom.xml`, `nessy-bom/pom.xml`, `nessy-coverage/pom.xml` | the two modules | 5–7 |
| `nessy-examples/support-desk/**`, READMEs, `CHANGELOG.md` | the example and docs | 8 |

Main sources of the harness are in `nessy-harness/src/main/java/org/jwcarman/nessy/harness/`, its tests in the same package under `src/test/java`.

---

### Task 1: The harness on Pawl 0.4.0

Nothing an agent does changes, except that a summary due for a turn that ends during closing waits for the next start.

**Files:**
- Modify: `nessy-harness/pom.xml` (`pawl.version`), `PawlCore.java`, `AfterTurns.java`, `RunningTellHarness.java`, `HarnessFactory.java`
- Test: `PawlCoreTest`, `PawlCoreOnPostgresTest`, `AfterTurnsTest`, `AfterTurnTest`

**Interfaces:**
- Consumes: Pawl's `Pawl.on(Backend, CodecFactory)`, `start()`, `close()`, and `stateMachine(name).states(Class, id -> S).events(Class, (S, E) -> S).tasks(Class, TaskHandler).decider(Decider).build()`.
- Produces: `static AgentState PawlCore.initial(String instanceId)`, `static AgentState PawlCore.apply(AgentState, AgentEvent)`, `static State AfterTurns.initial(String instanceId)`, `static State AfterTurns.apply(State, Event)`. A `HarnessFactory` whose one `Pawl` is in a field, started in its constructor and closed once in `close()`.

- [ ] **Step 1: Move the tests to the new builder**

`PawlCoreTest`'s helpers become:

```java
PawlFixture.with(StoredJson.CODECS).running(pawl ->
    pawl.stateMachine("rules")
        .states(AgentState.class, PawlCore::initial)
        .events(AgentEvent.class, PawlCore::apply)
        .tasks(AgentTask.class, handler)
        .decider(new PawlCore(policy, PAUSES, Reports.NONE))
        .build());
```

`rules(policy)` uses `PawlFixture.with(StoredJson.CODECS).of(AgentState.class, AgentEvent.class, AgentTask.class, projection, decider)`, where the projection holds `PawlCore::initial` and `PawlCore::apply`. The `Recorded` values in `AfterTurnsTest:140-150` gain their version as the first component, counting from 1. `PawlCoreOnPostgresTest` and `AfterTurnTest.leaveWorkWithOneMoreTurnEnded` use `PostgresBackend`. The former starts and closes its `Pawl` in place of the machine, and the latter stays `testable()`. No assertion changes its meaning.

- [ ] **Step 2: Set `pawl.version` to 0.4.0 and see it fail**

Run: `BUILD -q clean test-compile -pl :nessy-harness -am`
Expected: compile errors naming `PostgresStorage`, `startingAt` or the builder.

If Pawl's POM asks for a later Codec than `codec.version` in the root POM, move `codec.version` to it in this step.

- [ ] **Step 3: Move the main code**

- `PawlCore` and `AfterTurns` keep `decide`, and their `initial` and `apply` become the static methods above.
- `HarnessFactory` uses `PostgresBackend` and calls `pawl.start()` in its constructor. Task 2 moves that call.
- `RunningTellHarness` builds both machines with `build()`. Its `started` future stays, because a machine built after `pawl.start()` begins at once.
- No state machine can be closed by itself any more. `HarnessFactory.close()` closes every harness's `subagentCalls`, then `pawl.close()` once, then every `audience`, then the asked harnesses.

- [ ] **Step 4: Run the harness and summaries tests**

Run: `BUILD -q clean test -pl :nessy-harness,:nessy-summaries,:nessy-narration-odyssey -am -Dnessy.excludedGroups=live`
Expected: `maven exit 0`.

- [ ] **Step 5: Format, run the whole build, commit**

```bash
git commit -am "build!: move the harness to Pawl 0.4.0"
```

---

### Task 2: `HarnessFactory.start()`

**Files:**
- Modify: `HarnessFactory.java`, `RunningTellHarness.java`, `Audience.java`, and the Javadoc of `create(..)` and `createAsk(..)`, which say that work starts at once
- Modify tests: `Harnesses.java` and every other caller of `HarnessFactory.of` (`grep -rn "HarnessFactory\.of" nessy-* --include='*.java'`), the one in `nessy-narration-odyssey` and the two in `nessy-summaries` included
- Test: create `StartingTest.java`

**Interfaces:**
- Consumes: Task 1's factory.
- Produces: `public synchronized void start()` on `HarnessFactory`, and package-private `void start()` on `RunningTellHarness`, which starts the audience and the looking for subagents' answers.

- [ ] **Step 1: Write the failing tests** (`StartingTest`, tagged `container`)

Each makes its own factory with `HarnessFactory.of(.., QUICK)` and does not start it.

```java
@Test void nothing_is_done_before_the_start_and_what_was_told_is_done_after_it()
    // tell; await().during(500 ms) that model.shown, listener events and ended turns are all empty;
    // factory.start(); await the turn in Turns.heard; model.shown has size 1
@Test void a_question_asked_before_the_start_is_answered_after_it()
    // ask; pending.await(300 ms) is empty; start(); pending.await(LIMIT) is AskOutcome.Answered
@Test void an_approval_given_before_the_start_is_used_after_it()
    // one factory asks for approval (deferred) and is closed; a second is made and not started;
    // replies().approve(..) is ReplyOutcome.Applied and the tool has not run; start(); the tool runs once
@Test void a_subagents_answer_is_not_taken_up_before_the_start()
    // an open nessy_subagent_call from a closed factory; the new factory's listening() is 0 until start()
@Test void a_harness_made_after_the_start_works_at_once()
    // start(); then create, tell, await the turn. Run it 50 times over fresh types.
@Test void starting_again_does_nothing()
    // start() twice; one turn told; model.shown has size 1
@Test void a_closed_factory_cannot_be_started()
    // close(); start() throws IllegalStateException with "closed" in its message
```

- [ ] **Step 2: Run them and see them fail to compile**

Run: `BUILD -q clean test -pl :nessy-harness -am -Dtest=StartingTest -Dsurefire.failIfNoSpecifiedTests=false -Dnessy.excludedGroups=live`
Expected: "cannot find symbol: method start()".

- [ ] **Step 3: Implement**

- `start()`: closed gives `IllegalStateException("the factory is closed")`. Started already returns. Otherwise start each harness, then `pawl.start()`, in that order, so that a listener is there for the first event.
- The constructor no longer starts Pawl. A harness made on a started factory is started by `create`. For such a one the audience has to be started before its machine is built.
- `Audience` no longer starts its thread when it is made. `hand` still queues.
- The class Javadoc of `HarnessFactory` says what waits for `start()`, that telling and asking do not, and that a bean or a method must not ask and wait before it.

- [ ] **Step 4: Call it everywhere else**

`Harnesses.factory(..)` and `Harnesses.Server` start what they make. Every other caller starts after making its agents or before, whichever leaves its test meaning what it did.

- [ ] **Step 5: Run the harness, summaries and Odyssey tests as in Task 1 Step 4**

Expected: `maven exit 0`.

- [ ] **Step 6: Format, run the whole build, commit**

```bash
git commit -am "feat!: agents begin work when HarnessFactory.start() is called"
```

---

### Task 3: `HarnessFactory.close(Duration)`

High risk: concurrency. Review on Opus.

**Files:**
- Modify: `HarnessFactory.java`, `RunningTellHarness.java`, `RunningAskHarness.java`, `SubagentCalls.java`, `LookingForCallsTest.java`
- Test: create `ClosingTest.java`

**Interfaces:**
- Consumes: Task 2's factory. Pawl 0.4.0 has no `stop()` that returns without waiting, only `close()`.
- Produces: `public synchronized void close(Duration limit)`. `SubagentCalls.stop()` (signals, does not wait) and `SubagentCalls.join()` in place of `close()`. `RunningTellHarness` and `RunningAskHarness` no longer implement `AutoCloseable` and have no method named `close` or `shutdown`, public or not: theirs are called `stopListening()` and `letGo()`.

- [ ] **Step 1: Write the failing tests** (`ClosingTest`, tagged `container`)

"Hangs" is a scripted model that waits on a latch the test releases in `@AfterEach`. Time limits are measured with `System.nanoTime()`.

```java
@Test void a_call_that_never_ends_is_left_behind_at_the_limit()
    // close(500 ms) returns in under 3 s; one WARN is logged that says work was still running
@Test void closing_again_returns_at_once()
    // after the above, close(LIMIT) and close() each return in under 200 ms
@Test void close_without_a_limit_waits_for_what_is_running()
    // the model ends after 1 s; close() returns only then, and the turn is over in the saved history
@Test void two_harnesses_are_waited_for_together()
    // two agents whose models take 2 s each; close() takes under 3.5 s
@Test void no_new_work_is_taken_after_closing()
    // two harnesses, one with a summaries contributor; close(ZERO); tell both;
    // await().during(1 s) that no model and no afterTurn has been called
@Test void what_was_told_after_closing_is_done_by_the_next_factory()
@Test void a_turn_that_ends_while_closing_has_its_work_after_turns_done_by_the_next_factory()
@Test void somebody_waiting_for_an_answer_is_let_go_before_closing_returns()
    // model hangs; a thread in pending.await(LIMIT); close(500 ms); the thread has ended within 1 s
    // with IllegalStateException
@Test void a_subagents_answer_that_cannot_be_given_does_not_use_up_more_than_the_limit()
    // a test transaction holds the asking agent's backlog lock while the subagent's answer comes in
@Test void a_negative_limit_is_turned_away()
    // IllegalArgumentException, and the factory still works after it
@Test void spring_finds_nothing_to_close_on_a_harness()
    // neither running class is AutoCloseable, nor has a public method close or shutdown
```

- [ ] **Step 2: Run them and see them fail to compile**

Run: as Task 2 Step 2 with `-Dtest=ClosingTest`.

- [ ] **Step 3: Implement**

The order matters, so it is given in full:

1. Refuse a negative limit before anything else.
2. If closed already, return. Set `closed`.
3. `SubagentCalls.stop()` on every harness.
4. On a virtual thread named `nessy-closing`: `pawl.close()`, then `SubagentCalls.join()` on every harness.
5. Join that thread for the limit, or without one for `close()`. If the caller is interrupted, stop waiting and restore the interrupt flag.
6. In a `finally`: `stopListening()` on every harness (its audience), then `letGo()` on every asked harness.
7. If the thread of 4 has not ended, log one WARN that names the limit and says that what is running was left and will be taken up again.

`close(ZERO)` can return a moment before the workers are told. So `no_new_work_is_taken_after_closing` waits 200 ms between closing and telling, and the Javadoc says that new work stops within a moment.

- [ ] **Step 4: Run `ClosingTest` ten times, then the three modules' tests**

Run: the command of Step 2, ten times in a loop that stops on a failure, and then that of Task 1 Step 4.
Expected: `maven exit 0` each time.

- [ ] **Step 5: Format, run the whole build, commit**

```bash
git commit -am "feat: HarnessFactory.close(Duration) stops within a limit"
```

---

### Task 4: Settings for every harness

**Files:**
- Modify: `HarnessFactory.java`, `HarnessConfig.java`
- Test: create `EveryHarnessTest.java`

**Interfaces:**
- Produces:

```java
public static HarnessFactory of(DataSource dataSource, PlatformTransactionManager transactions,
    List<Customizer<HarnessConfig<?, ?>>> everyHarness)
public static HarnessFactory of(DataSource dataSource, PlatformTransactionManager transactions,
    MailboxFactory mailboxes, List<Customizer<HarnessConfig<?, ?>>> everyHarness)
```

and package-private forms of both with a `Timing` before the list, for tests.

- [ ] **Step 1: Write the failing tests** (`EveryHarnessTest`, tagged `container`)

```java
@Test void a_model_given_for_every_harness_is_used_by_an_agent_that_names_none()
@Test void an_agents_own_model_wins()
@Test void a_later_one_wins_over_an_earlier_one()
    // two turn policies; the second decides how many calls are made
@Test void tools_enrichers_and_listeners_add_up()
    // one of each for every harness and one of each from the agent; the model is shown both tools,
    // the approver sees both pieces of evidence, both listeners hear the turn
@Test void an_agents_own_history_replaces_the_one_for_every_harness_and_its_summaries()
    // every: history(h1, s1); own: history(h2); s1 is never asked for summaries or told of a turn
@Test void a_history_set_twice_by_the_agent_is_still_refused()
@Test void a_history_set_twice_for_every_harness_is_refused_when_an_agent_is_made()
@Test void how_long_answers_are_kept_applies_to_the_asked_and_is_passed_over_by_the_told()
    // every: keepAnswersFor(1 day); create(..) works; the asked agent's mailbox expires in a day
@Test void a_told_agent_that_says_how_long_to_keep_answers_is_still_refused()
@Test void a_list_changed_afterwards_changes_nothing()
```

- [ ] **Step 2: Run them and see them fail to compile**

- [ ] **Step 3: Implement**

`configure(..)` applies each of `everyHarness` to the new config, calls the package-private `HarnessConfig.beginOwn(boolean asked)`, and then applies the agent's customizer. `beginOwn` lets the history be set once more, and for a told agent forgets `answersKept`. The Javadoc of both `of` forms gives the order and the two rules, and says that one of these cannot name a subagent, since subagents are made by the same factory.

- [ ] **Step 4: Run the harness tests. Expected: `maven exit 0`.**

- [ ] **Step 5: Format, run the whole build, commit**

```bash
git commit -am "feat: settings for every harness a factory makes"
```

---

### Task 5: The two modules, the factory and the mailboxes

**Files:**
- Create: `nessy-spring-boot/pom.xml`, `nessy-spring-boot/autoconfigure/pom.xml`, `nessy-spring-boot/starter/pom.xml`. Start from the released ones (`git show main:nessy-spring-boot/<path>`), keep the comments that are still true, and drop every dependency on a module that is gone.
- Create in `autoconfigure/src/main/java/org/jwcarman/nessy/spring/boot/`: `NessyAutoConfiguration.java`, `NessyDefaults.java` (an `EnvironmentPostProcessor`)
- Create: `autoconfigure/src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`, `autoconfigure/src/main/resources/META-INF/spring.factories`, `autoconfigure/src/main/resources/nessy-defaults.properties`
- Modify: root `pom.xml` (the module, and `excludeArtifacts` with a comment as for the harness), `nessy-bom/pom.xml`, `nessy-coverage/pom.xml`
- Test: `NessyAutoConfigurationTest.java`, `MailboxDefaultTest.java`, `Databases.java` and `ScriptedModel.java` as test helpers

**Interfaces:**
- Consumes: `HarnessFactory.of(.., List)` from Task 4.
- Produces: beans `nessyHarnessFactory` (`HarnessFactory`) and `nessyReplies` (`Replies`).

The starter depends on: `nessy-spring-boot-autoconfigure`, `nessy-harness`, `varve-spring-boot-starter`, `varve-tool-annotation`, `substrate-core`, `substrate-postgresql`, `codec-spring-boot-starter`, `codec-jackson`, `migratory-spring-boot-starter`, `spring-boot-starter-jdbc`, and `postgresql` at runtime scope. It does not bring summaries, notebook, planning, Odyssey or a Varve vendor module. The auto-configuration module has the same ones at compile scope only where its code needs them, and the rest at test scope.

- [ ] **Step 1: Write the failing tests**

`NessyAutoConfigurationTest` uses `ApplicationContextRunner` with the auto-configurations the starter brings, on a Mimeo database:

```java
@Test void an_application_with_a_database_has_a_factory_and_its_replies()
@Test void the_tables_are_there_before_an_agent_is_made()
    // an agent bean made with create(..) on an empty database; the context starts
@Test void without_a_database_there_is_no_factory_and_the_context_starts()
@Test void with_two_data_sources_and_no_primary_there_is_no_factory()
@Test void an_applications_own_factory_wins_and_the_replies_are_its_own()
@Test void an_applications_own_replies_win()
@Test void without_mailboxes_told_agents_still_work_and_asked_ones_say_what_is_missing()
    // Substrate's auto-configuration left out: create(..) works, createAsk(..) is IllegalStateException
```

`MailboxDefaultTest` uses `SpringApplicationBuilder`, because a context runner skips environment post-processors:

```java
@Test void an_agent_can_be_asked_with_nothing_set_about_mailboxes()
@Test void the_default_is_thirty_days()               // substrate.mailbox.max-ttl is 30d
@Test void an_applications_own_setting_wins()         // given as a command line argument: 20d
@Test void too_short_a_setting_names_the_property()   // 1h: createAsk fails, naming substrate.mailbox.max-ttl
```

- [ ] **Step 2: Write the POMs, and run to see the tests fail**

Run: `BUILD -q clean test -pl :nessy-spring-boot-autoconfigure -am -Dnessy.excludedGroups=live -Dtest='NessyAutoConfigurationTest,MailboxDefaultTest' -Dsurefire.failIfNoSpecifiedTests=false`

- [ ] **Step 3: Implement**

- `NessyAutoConfiguration` comes after Boot's `DataSourceAutoConfiguration` and `DataSourceTransactionManagerAutoConfiguration`, and by name after Boot's Hibernate JPA, Substrate's and Varve's auto-configurations.
- The factory: `@ConditionalOnSingleCandidate` of `DataSource` and of `PlatformTransactionManager`, `@ConditionalOnMissingBean`, `@DependsOnDatabaseInitialization`. The `MailboxFactory` comes from `ObjectProvider.getIfUnique()`. Spring may infer its `close()`: it is quick once Task 7 has stopped it.
- The replies: `@ConditionalOnBean(HarnessFactory.class)` and `@ConditionalOnMissingBean`.
- `NessyDefaults` adds `nessy-defaults.properties` (`substrate.mailbox.max-ttl=30d`) as the last property source. That is below everything the application sets, and above Substrate's own default, which arrives later through `@PropertySource`.

- [ ] **Step 4: Run the tests. Expected: `maven exit 0`.**

- [ ] **Step 5: Check what the starter brings**

Run: `BUILD -q dependency:tree -pl :nessy-spring-boot-starter -am`
Expected: everything named above, and none of `nessy-summaries`, `nessy-memory-notebook`, `nessy-planning`, `odyssey`, `varve-openai`, `varve-anthropic`.

- [ ] **Step 6: Format, run the whole build, commit**

```bash
git add nessy-spring-boot && git commit -am "feat: a Spring Boot starter that makes the harness factory"
```

---

### Task 6: The default model, and settings and listeners for every agent

**Files:**
- Create: `NessyProperties.java`, `EveryHarness.java` (package-private, gathers the list), `autoconfigure/src/main/resources/META-INF/spring-configuration-metadata.json`
- Modify: `NessyAutoConfiguration.java`
- Test: `DefaultModelTest.java`, `EveryAgentTest.java`, `NessyConfigurationMetadataTest.java`

**Interfaces:**
- Produces: `@ConfigurationProperties("nessy") public record NessyProperties(String provider, String model)`, in which blank becomes null.

- [ ] **Step 1: Write the failing tests**

```java
// DefaultModelTest: the providers are ScriptedModel beans
@Test void an_agent_that_names_no_model_uses_the_default()       // ScriptedModel.asked has the model's name
@Test void an_agents_own_model_wins()
@Test void with_neither_set_an_agent_without_a_model_is_refused()
@Test void one_without_the_other_stops_the_application()          // both ways; message names both properties
@Test void blank_counts_as_not_set()
@Test void a_provider_that_is_not_there_stops_the_application()   // message has its name and the names there are

// EveryAgentTest
@Test void customizer_beans_apply_in_springs_order_after_the_default_model()
@Test void a_customizer_bean_for_one_kind_of_agent_reaches_none_by_itself()
    // a bean declared as Customizer<HarnessConfig<String, Void>>, and one as a class that implements
    // Customizer<HarnessConfig<?, ?>>, which does apply
@Test void every_listener_bean_hears_every_agent_in_springs_order()
@Test void an_application_with_its_own_factory_is_warned_once_about_what_it_does_not_use()
    // OutputCapture; the warning names nessy.provider, the customizer bean and the listener bean
@Test void an_application_with_its_own_factory_and_nothing_unused_is_not_warned()

// NessyConfigurationMetadataTest
@Test void every_property_is_listed()   // each component of NessyProperties has an entry with a description
```

- [ ] **Step 2: Run them and see them fail**

- [ ] **Step 3: Implement**

- The list is: the default model if both are set, as `config.inference(provider, InferenceOptions.of(model))`, then the customizer beans, then one customizer that adds each `NarrationListener` bean with `listener(..)`.
- A customizer bean counts if its declared type, as `Customizer`, is of `HarnessConfig` with two unbounded wildcards. Take the type from the merged bean definition's `getResolvableType()`, falling back to the bean's class. Keep Spring's order by filtering `ObjectProvider.orderedStream()` down to those beans.
- Look up only the provider that is named. The names there are come from `getBeanNamesForType(InferenceProvider.class)`.
- The warning is logged once, when there is a `HarnessFactory` bean that is not the starter's and any of the three is there.
- The metadata is written by hand, since Boot's processor makes none on this JDK. Model the test on `ClewConfigurationMetadataTest` in `~/IdeaProjects/clew`.

- [ ] **Step 4: Run the module's tests. Expected: `maven exit 0`.**

- [ ] **Step 5: Format, run the whole build, commit**

```bash
git add nessy-spring-boot && git commit -am "feat: a default model, and settings and listeners for every agent"
```

---

### Task 7: Starting and stopping with the application

High risk: concurrency. Review on Opus.

**Files:**
- Create: `HarnessLifecycle.java` (package-private, a `SmartLifecycle`)
- Modify: `NessyAutoConfiguration.java`, `autoconfigure/pom.xml` (`spring-boot-web-server` at test scope, for its phase constant)
- Test: `StartingAndStoppingTest.java`

**Interfaces:**
- Consumes: `start()` and `close(Duration)` from Tasks 2 and 3.
- Produces: a lifecycle bean for every `HarnessFactory` bean there is, whoever made it.

- [ ] **Step 1: Write the failing tests**

```java
@Test void an_agent_does_nothing_until_every_bean_is_in_place()
    // work saved by an earlier context; a last bean that is slow to make records that no model was called
@Test void agents_start_before_the_web_server_and_stop_after_it()
    // a recording SmartLifecycle in the phase of WebServerApplicationContext's start and stop
@Test void a_bean_that_cannot_be_made_means_no_agent_has_begun()
@Test void a_failure_in_a_later_phase_stops_the_agents_within_the_limit()
    // the model hangs; a SmartLifecycle in the web server's phase throws from start()
@Test void stopping_during_a_call_that_never_ends_keeps_to_springs_limit()
    // spring.lifecycle.timeout-per-shutdown-phase=500ms; context.close() returns in under 5 s
@Test void a_tools_bean_is_destroyed_only_after_the_agents_have_stopped()
    // a tool takes 1 s; its bean's destroy finds the call ended
@Test void saved_work_is_taken_up_under_lazy_initialization()
@Test void a_context_that_is_paused_and_resumed_still_has_working_agents()
@Test void an_applications_own_factory_is_started_and_stopped_too()
@Test void two_factories_share_one_limit()
```

- [ ] **Step 2: Run them and see them fail**

- [ ] **Step 3: Implement**

- `getPhase()` is `SmartLifecycle.DEFAULT_PHASE - 3072`, below the web server's. `isPauseable()` is false.
- `start()` starts every factory. `stop()` closes every factory within one deadline that they share.
- The limit comes from Boot's `LifecycleProperties` bean if it is there, and is 30 seconds if not.
- A static `LazyInitializationExcludeFilter.forBeanTypes(HarnessFactory.class, TellHarness.class, AskHarness.class, HarnessLifecycle.class)`.
- The condition for the lifecycle bean is checked after all `HarnessFactory` definitions are known, so it goes in an auto-configuration of its own if the order inside one class does not guarantee that.

- [ ] **Step 4: Run `StartingAndStoppingTest` five times, then the module's tests. Expected: `maven exit 0`.**

- [ ] **Step 5: Format, run the whole build, commit**

```bash
git add nessy-spring-boot && git commit -am "feat: agents start and stop with the application"
```

---

### Task 8: The example and the docs

**Files:**
- Create: `nessy-examples/support-desk/` with `pom.xml` (artifact `nessy-example-support-desk`), `README.md`, `compose.yaml` (`postgres:18-alpine`), `src/main/resources/application.yml`, and in `org.jwcarman.nessy.examples.supportdesk`: `SupportDeskApplication`, `Agents` (the two agent beans), `DeskTools`, `DeskController`, `PriceQuestion`, `Quote`
- Create: `nessy-spring-boot/README.md`
- Modify: `nessy-examples/pom.xml`, root `pom.xml` (`excludeArtifacts`), `README.md` (the note on the unfinished branch), `CHANGELOG.md`
- Test: `SupportDeskTest.java`

**Interfaces:**
- Consumes: the starter, `spring-boot-starter-webmvc`, `varve-anthropic`. Nothing of Nessy's is named but the starter.

- [ ] **Step 1: Write the failing test** (tagged `container`; runs the application with `SpringApplicationBuilder` on a Mimeo database, `nessy.provider=scripted` and a scripted bean of that name)

```java
@Test void a_refund_waits_for_approval_across_a_restart()
    // POST /tickets/{agent}; the approver has been asked and the tool has not run; close the context;
    // start another on the same database; POST /approvals/{agent}/{key}; the refund is made once and
    // the turn is over
@Test void a_question_about_a_price_is_answered()
    // POST /quotes returns a Quote
```

- [ ] **Step 2: Run it and see it fail**

- [ ] **Step 3: Implement**

- The told agent, `triage`, has a tool `refund` whose approver defers and logs the `curl` command that approves it, with the agent's id and the call's key. The asked agent is `quotes`.
- `application.yml` reads the key from `ANTHROPIC_API_KEY` and sets `nessy.provider: anthropic` and `nessy.model: claude-opus-5-6`. No key or password that matters is in git. The database password is the Compose file's own and for a local container only, read from the environment with no default. The README says how to set it.
- The README of the example gives the commands to run it and to stop it half way. The README of the starter covers, each in a few lines: what it brings, the two properties, settings for every agent, listeners and Odyssey, an application's own factory, and what the spec says a guide must say: a tool reaches for nothing but what its bean was given, nobody asks and waits before the start, what a cut-off costs, the two limits and Kubernetes' 30 seconds, a web request let go at once, and Spring's task executors stopping first.
- `CHANGELOG.md` names `start()`, `close(Duration)`, the settings for every harness and the starter.

- [ ] **Step 4: Run the test, then start the example once by hand**

Run it with the fake Anthropic server in the scratchpad (`fake.py`, on `127.0.0.1:18765`) and a made-up key, if the provider's base URL can be set by property. Tell it something, and stop it with Ctrl+C. Expected: the process ends within a few seconds. Stop only what you started.

- [ ] **Step 5: Format, run the whole build, commit**

```bash
git add nessy-examples nessy-spring-boot && git commit -am "feat: the support desk example, on the starter alone"
```

---

## At the end

A review of the whole branch since `af1903867` on Opus. Then James is told the results and given the command to run the example with his own key. Nothing is pushed.
