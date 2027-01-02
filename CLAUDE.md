# Nessy project rules

## Model policy — the right model for the job, every time

Activities in this repository pin model families. Subagent dispatches MUST
specify the model explicitly (an omitted model silently inherits the session's,
usually the most expensive). Agent definitions in `.claude/agents/` carry the
defaults; the table is the law:

| Activity | Model | How |
|---|---|---|
| Writing or revising specifications | Fable | main session (`/model`) |
| Writing implementation plans | Opus, or the session model if Opus-tier or above | main session |
| Executing plan tasks | Sonnet | `implementer` agent |
| Verbatim transcription tasks (the brief contains the complete code) | Haiku | `implementer` + model override |
| Per-task review | Sonnet | `task-reviewer` agent |
| High-risk review (reducer semantics, engine concurrency, transcript invariants) | Opus | `task-reviewer` + model override |
| Scoped re-review of a small fix diff | Haiku | `task-reviewer` + model override |
| Final whole-branch review | Opus | `final-reviewer` agent |
| Fix-loop rounds 4–5 | one tier above the stuck implementer | model override |

These are defaults with a judgment clause, not absolutes: downshift when the
work is mechanical, escalate when it is stuck or risky, and say which model was
used and why in the ledger. Never pay Opus prices for transcription; never send
Haiku to review concurrency.

## Design authority — new concepts need a yes

A NEW CONCEPT — a public type, abstraction, or vocabulary word we have not
explicitly discussed — requires James's sign-off BEFORE it lands. Surface the
problem and the proposed shape in conversation and wait for the yes. Burying a
new concept in a plan or a dispatch brief does not count as discussion: call
it out, by name, as a question. Mechanical internals (private helpers, test
fixtures, captured fields) need no asking; anything that appears on the API
surface or in the design vocabulary does.
(Origin: `ToolGrant.Judgment`, invented un-discussed inside the action-wave
plan to dodge an erasure problem — ruled a shitty design and executed in the
context-pipeline reform.)

## Build

- Full verification: `./mvnw -q clean verify` — must pass with no API key and
  no model-provider network access, always.
- **Build economics**: `clean verify` on the whole reactor is the FINAL GATE,
  run ONCE per task before its last commit — never per step. While iterating,
  use warm scoped builds: `./mvnw -q -pl :<artifactId> -am test` (no `clean`).
  **Select by artifactId, with the colon** — `-pl :nessy-inference-openai`, never
  `-pl nessy-inference/openai`. The path form breaks whenever a module moves; the
  artifactId form does not, and modules live under family directories
  (`nessy-inference/`, `nessy-backend/`, `nessy-memory/`, `nessy-spring-boot/`,
  `nessy-examples/`). Pass `-am` whenever the change touches a module the selected
  one depends on: without it a stale jar in `~/.m2` shadows the source and you get
  "cannot find symbol" for a type you are looking at. Worse, when the signature
  merely CHANGED rather than appeared, the stale jar links and the run HANGS
  instead of failing — test classes compiled against the new shape, calling the
  old one. If a scoped run hangs after an interface change, suspect this before
  suspecting the code, and prime the repo with
  `./mvnw -pl :<changed>,:<dependent> -am install -DskipTests` first.
  Never run two Maven processes concurrently in one worktree (they collide on
  `target/`, and the resulting errors name modules you never touched). Parallel
  reactor builds (`-T 1C`) are permitted once verified green in a worktree.
- **Database tests are excluded by default.** `nessy.excludedGroups` defaults to
  `live,container`, so a plain `clean verify` skips every `@Tag("container")`
  test — which is most of the `engine.jdbc` suite and `DurableDirectHarnessTest`.
  Anything touching JDBC, locks or the backends gates on
  `./mvnw -q clean verify -Dnessy.excludedGroups=live`, which keeps the
  token-spending tests out and lets the Testcontainers ones run.
- `spotless:check` runs BEFORE compilation, so one unformatted file reports as a
  build failure with no compiler output at all. Run `spotless:apply` before
  reading errors.
- **Required before every push**: `./mvnw spotless:apply license:format`. Every source file
  carries the Apache header, and the formatting is google-java-format; both are enforced, so a
  push that skips this fails CI at its first job. `./mvnw spotless:check license:check` is what
  CI runs — it compiles nothing and takes seconds, so run it rather than guessing.
  - A mass header addition is its own commit. When `license:format` touches far more files than
    the work did, commit the headers alone first, then make the real change on top — otherwise
    the diff under review is buried.
- Live (token-spending) tests: excluded by default; run with
  `./mvnw test -Dnessy.excludedGroups=`.

## Test conventions

- Exception-assertion lambdas (`assertThatThrownBy`, etc.) contain exactly ONE
  invocation that can throw; arrange all setup — construction, lookups — outside
  the lambda (Sonar S5778).
- Assert emptiness before any all/none-match-style assertion predicate on the
  same collection, so the predicate can't pass vacuously (S5841-family).

## Data in logs, traces and metrics

**Say what happened, never what was said.**

- Nessy itself never writes content to any of the three, at any level: inputs, prompts, answers,
  tool arguments and results, facts, files, recipients, memory.
- Agent types, tool names, outcomes, error types, counts, times and usage: in all three.
- Ids, trajectory fingerprints and labels: in logs and traces, never on a metric. A label is the
  application's own word for an input, made to be seen.
- A metric's tags take only values from a small, fixed set. A name that a model made up is not one.
- Nessy's own messages say the kind of failure and the id, and so does what it reports when a
  codec cannot read what was stored.
- What others say went wrong is reported as it is, with message and causes: an application's code
  (a tool, an approver, a listener, a renderer), whatever that code calls, and a model vendor.
  These may quote content.
- Nessy puts nothing in baggage, and adds nothing to protect an application from what its own
  code logs or throws.

## Design of record

`docs/superpowers/specs/2026-08-18-agent-as-scope-design.md`, its companion
`docs/superpowers/specs/2026-08-20-durable-computation.md`, the vocabulary
amendment `docs/superpowers/specs/2026-08-20-action-and-tool-vocabulary.md`
(which amends `2026-08-16-authorization-design.md`), the substrate spec
`docs/superpowers/specs/2026-08-21-scoped-store-design.md` (which supersedes
the durable spec's storage mechanics), the delivery spec
`docs/superpowers/specs/2026-08-22-durable-deliveries-design.md` (which reshapes
the durable spec's execution semantics), and the harness-first spec
`docs/superpowers/specs/2026-08-22-harness-first-design.md` (the API doors)
are the design of record. Its decisions (zones, naming conventions, the grant
principle, sealed-grammar etiquette, the no-mocking-library promise, prose test
style) bind all work here; propose spec amendments rather than quietly
diverging.
