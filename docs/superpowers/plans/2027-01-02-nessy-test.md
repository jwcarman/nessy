# nessy-test Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: superpowers:subagent-driven-development. The spec decides what each
> call does; this plan says where things go and what proves them.

**Goal:** a module that lets an application test its agents with a scripted model and everything else real.

**Spec:** `docs/superpowers/specs/2027-01-02-nessy-test-design.md` (approved by James, 2027-01-02)

**Tech stack:** Java 25, Varve 0.3.0, `nessy-harness`. Tests: JUnit, AssertJ, Mimeo.

## Global constraints

- Public types are `ScriptedModel`, its nested `Steps`, and `TestAgent`, with the calls in the spec's tables and no
  others. Anything else public needs James's yes: stop and report it.
- The only Nessy module it depends on is `nessy-harness`. In main scope, no test framework, assertion library or
  Awaitility. Waiting is a plain loop that looks every 20 ms.
- No settings, limits or checks beyond the spec's. No Spring type in the public API.
- Plain American English in Javadoc and docs, which describe what is.
- Never push or merge.

## Review focus

- Two agents, or two turns of one agent, on one `ScriptedModel`: each gets its own steps.
- A call denied by the approver still counts as a step, so the script goes on to the next.
- A subagent's approval, approved through its parent's `TestAgent`.
- A second turn: `awaitAnswer` after a second `tell` gives the second answer, not the first.
- Out of time says what the agent was doing, and never quotes an input or an argument.

### Task 1: The module

**Files**
- Create `nessy-test/pom.xml`, modeled on `nessy-summaries/pom.xml` without tables
- Create `nessy-test/src/main/java/org/jwcarman/nessy/test/{ScriptedModel,TestAgent}.java`
- Create `nessy-test/src/test/java/org/jwcarman/nessy/test/{ScriptedModelTest,TestAgentTest}.java`
- Modify the root `pom.xml` (module, managed version, and every mention of `nessy-testing` goes), `nessy-bom/pom.xml`,
  `nessy-coverage/pom.xml`, `CHANGELOG.md` and wherever else modules are listed

**Signatures**

```java
public final class ScriptedModel implements InferenceProvider {
  public static ScriptedModel answers(String text);
  public static ScriptedModel refuses(String reason);
  public static ScriptedModel fails(String reason);                 // Failure.Kind.PERMANENT
  public static Steps calls(String tool, String arguments);         // id "call-1" in step 1, "call-2" in step 2
  public static Steps calls(Block.ToolCallContent... content);
  public static ScriptedModel of(Function<InferenceContext, ScriptedModel> choice);
  public List<InferenceContext> shown();                            // a copy, in order

  public static final class Steps {
    public Steps thenCalls(String tool, String arguments);
    public Steps thenCalls(Block.ToolCallContent... content);
    public ScriptedModel thenAnswers(String text);
    public ScriptedModel thenRefuses(String reason);
    public ScriptedModel thenFails(String reason);
  }
}

public final class TestAgent {
  public static TestAgent of(HarnessFactory factory, AgentType type, AgentId id);
  public TestAgent within(Duration duration);                       // a new TestAgent; 10 seconds without it
  public ApprovalRequest awaitApproval();
  public void approve(ApprovalRequest request);
  public void deny(ApprovalRequest request, String reason);
  public Turn awaitTurn();
  public String awaitAnswer();
}
```

- `Steps` is immutable: each `then` gives a new one, so one beginning can have two endings.
- The step is `context.activeTurn().exchanges().size()`. With `of`, the model that is asked is the outer one: its
  `shown()` has every context, and the chosen model answers.
- Usage is `Usage.unreported("script")`, and the vendor is `script`.
- A narrator hears the text of an answer once, and each `Commentary` once.

**Steps**
- [ ] Write `ScriptedModelTest`, with no database. One test for each row of the spec's table and each bullet under it.
- [ ] See it fail, write `ScriptedModel`, see it pass.
- [ ] Write `TestAgentTest`, tagged `container`, on a Mimeo database with a real `HarnessFactory`. It covers each row of
      the spec's table, each bullet under it, and the review focus above. Tests that run out of time use
      `within(Duration.ofMillis(200))`.
- [ ] See it fail, write `TestAgent`, see it pass.
- [ ] Wire the module in, format, run the full build, commit `feat: nessy-test, a scripted model and an agent to wait for`.

### Task 2: The proof, and the guide

**Files**
- Delete `ScriptedProvider.java` in `chat-web`'s tests, and move the tests that use it to `ScriptedModel`
- Create `docs/guides/testing.md`, and add it to both lists in `mkdocs.yml`
- Modify `README.md` if it lists the modules

- [ ] `chat-web` takes `nessy-test` in test scope. Every test keeps what it asserts. `said` and the latch of `holding`
      stay private helpers in `chat-web`'s tests. Use `TestAgent` only where it makes a test shorter; most of these go
      through HTTP on purpose.
- [ ] Report plainly where `ScriptedModel` reads worse than what it replaces. Do not add to it to fix that.
- [ ] The guide shows the spec's test, then a refused turn, a model that depends on its input, a typed ask, and what a
      test has to wait for itself. Its code must compile: take it from tests.
- [ ] Full build, commit `test: chat-web is tested with nessy-test`, and `docs: testing your agents`.
