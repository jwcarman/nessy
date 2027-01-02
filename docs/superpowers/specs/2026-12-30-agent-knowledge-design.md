# Knowledge: what an agent has learned, as facts the application can use

Status: approved by James, 2026-12-30, names included, and built in `nessy-harness`. It adds to
`2026-12-29-tell-harness-first-slice-design.md`.

## Why

An application's rules depend on where an agent has got to: which order it is about, whether the customer
is verified. Today that is only in the conversation, where the model can overlook it and code can't read it.

So the application defines the **facts** that matter. All of an agent's facts are its **knowledge**.

1. Tools establish facts, and refute those that turn out not to be so.
2. The model is reminded of them, and they decide which tools it is offered.
3. Enrichers turn the ones that matter to a call into evidence on its approval request.
4. Approvers decide on the evidence.

What an application already keeps in its own database stays there. An agent that settles one invoice may
need no knowledge at all.

## What using it looks like

```java
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
sealed interface ReturnFact {
  @JsonTypeName("reason-given")
  record ReasonGiven(String reason) implements ReturnFact {}      // the customer said so
  @JsonTypeName("order-confirmed")
  record OrderConfirmed(OrderId order) implements ReturnFact {}   // the system said so
  @JsonTypeName("customer-verified")
  record CustomerVerified() implements ReturnFact {}
}
```

A tool takes a context as a parameter, which the model never hears of:

```java
@ToolMethod("Finds an order by its number")
Order findOrder(
    @Schema(description = "The order number") String number,
    ToolContext<ReturnFact> context) {
  var order = orders.find(number);
  context.establish(new OrderConfirmed(order.id()));
  return order;
}
```

The tools are made with Nessy's resolver, which supplies the context. An argument that the model fills in
goes by the name of its parameter, so the tools are compiled with `-parameters`:

```java
AnnotatedTools.of(new Lookups(), tools -> tools.resolver(ToolContexts.resolver()))
```

The harness is given the type of the facts when it is made, and everything it is told is typed by it:

```java
harnesses.create(type, ReturnRequest.class, ReturnFact.class, config -> config
    .factsFromInput((input, context) -> context.establish(new ReasonGiven(input.reason())))
    .knowledgeRenderer(KnowledgeRenderer.eachFact(fact -> switch (fact) {
      case ReasonGiven(var reason) -> "The customer says the reason is: " + reason;
      case OrderConfirmed(var order) -> "Order " + order + " is confirmed.";
      case CustomerVerified() -> "The customer's identity is verified.";
    }))
    .tools(lookups, Approver.allow())
    .tools(returns, onConfirmedOrders, tools -> tools
        .offerWhen((tool, context) ->
            context.knowledge().has(OrderConfirmed.class)
                && context.knowledge().has(CustomerVerified.class))
        .enricher((request, context) ->
            context.knowledge().latest(OrderConfirmed.class)
                .ifPresent(fact -> request.evidence("order.confirmed", fact.order().toString())))))
```

The harness that comes out is a `TellHarness<ReturnRequest>`. Whoever sends it work doesn't see the type of its
facts (James, 2026-12-30). An agent without knowledge is made with `create(type, inputType, config)`.

A web page reads knowledge through the factory:

```java
Knowledge<ReturnFact> known = harnesses.knowledge(type, agentId, ReturnFact.class);
```

## Names

```java
interface AgentContext<F> {                          // read only, for everybody but tools and new input
  AgentId agentId();
  TurnId turn();
  Knowledge<F> knowledge();
}

interface ToolContext<F> extends AgentContext<F> {   // for tools
  IdempotencyKey idempotencyKey();
  void establish(F fact);
  void refute(F fact);
}
```

| Name | What it is |
|---|---|
| `Knowledge<F>` | What is established now, oldest first: `all()`, `all(Class)`, `latest(Class)`, `has(Class)`. Read only, always |
| `InputContext<F>` | For `factsFromInput`: an `AgentContext` with `establish`, `refute` and `clearKnowledge` |
| `KnowledgeRenderer<F>` | `String render(Knowledge<F> known, List<F> refuted)`. `eachFact(...)` makes one from a line for each fact |
| `create(type, inputType, factType, config)` | On the factory, for an agent with knowledge |
| `knowledgeRenderer`, `factsFromInput`, `enricher` | On `TellHarnessConfig<I, F>` |
| `offerWhen`, `enricher` | On `ToolsConfig<F>`, for the tools of one source |
| `harnesses.knowledge(type, agentId, factType)` | For everybody outside a harness |

An `ApprovalEnricher`, which uses no facts, like the risk module's, can be given wherever a
`KnowledgeEnricher<F>` can.

James approved these names on 2026-12-30. "Knowledge" often means a library of documents that an agent searches;
here it never does.

Two more came out of Fable's review, and James approved them the same day:

- `KnowledgeEnricher<F>`: an enricher that is also given an `AgentContext<F>`.
- `ToolContexts.resolver()`: the Varve resolver that hands a method its `ToolContext`.

Later that day James moved what is about tools to the tools: `offerWhen` was `offerToolWhen` in a
`knowledge(...)` block, which is gone, and its `KnowledgeConfig` with it.

`offerWhen` takes a `BiPredicate<ToolDescriptor, AgentContext<F>>` and needs no type of its own. It is given the
tool because one source may hold many.

## Who sees knowledge

| Who | How | When |
|---|---|---|
| Tools | `ToolContext`: read, establish, refute | with this |
| New input (`factsFromInput`) | `InputContext`: the same, and `clearKnowledge` | with this |
| The tool hook, enrichers | `AgentContext`, read only | with this |
| The model | what the `knowledgeRenderer` makes of the facts | with this |
| The application, such as a web page | `harnesses.knowledge(...)`, read only, as it is now | with this |
| Memory, state and ambient sources | `AgentContext`, so that what they look up can depend on what is known | when the new harness has them |
| Lifecycle events | read only, as it was at that event | when there are lifecycle events |

**Not approvers,** which decide on the evidence. **Not yet the input renderer or the turn policy:** the renderer
is also tried when an input is told, before its turn has begun, and nothing needs either so far.

## Facts become evidence

What an `ApprovalRequest` carries about its call is its **evidence** (James, 2026-12-30), so that a fact is
only ever part of an agent's knowledge. Not *notes*, because the notebook has those.

| | Evidence | Facts |
|---|---|---|
| About | one call | the agent |
| Added by | enrichers | tools and new input |
| Shape | by name, as text or JSON, as today | the application's own types |
| Read by | whoever approves, and later whoever audits | the tool hook, enrichers, the model, pages |
| Lasts | with the record of that decision | as long as the agent |

**Facts are typed because one application owns them. Evidence isn't, because many contribute to it:** the
application, the risk module, a policy engine that wants JSON.

**The enricher is where one becomes the other.** It belongs to a harness, so it can know that harness's facts.
The approver is given only the request, as today, which has two advantages:

- One approver can serve agents of several kinds.
- The evidence is saved with the decision, so what was known then is on record even if a fact is refuted later.

**The evidence is closed before the approver is asked** (James, 2026-12-30). It is gathered once, saved, and
given to the approver, which can't add to it. If the approver fails, it is asked again with the same evidence,
because a person may still answer the first request. So what is saved with a decision is what the approver was
given, however early the answer comes. An approver explains itself in its answer: who decided, and why not.

**A gate is two objects** (James, 2027-01-02): an enricher, which works a verdict out and adds it as evidence, and
an approver, which reads it and acts, so that an approver holds no engine and no assessor of its own that it could
have skipped while it acted on what another object left. `Risk.assessing` and `PolicyEnricher` are the enrichers;
`Risk.approvingBelow` and `PolicyApprover` are the approvers. An approver that finds no verdict denies the call.

**Tools may have enrichers of their own** (James, 2026-12-30), for evidence that only their approver needs:

```java
.enricher(principal)                                     // every call
.tool(orders, Approver.allow())
.tool(payments, PolicyApprover.of(policy -> policy.delegate("humans", desk)), tools -> tools
    .enricher(Risk.assessing(assessor))                  // this tool alone
    .enricher(new PolicyEnricher(opa)))
```

The harness's enrichers run first, in the order given, and then the tool's own, so a policy reads all that was
gathered before it. All of them may use facts.

An enricher that throws is treated like an approver that throws: asking for the approval is tried three times,
and then the call isn't approved.

The name `evidence` is used in the public API, the core's commands, the saved events, the approval modules and
the watchman. A database from before it is recreated, and `nessy-ap` has to follow.

## Rules for facts

- **A fact is a small record in one flat family, a sealed interface.** The compiler then notices a fact that
  nobody described. A family that isn't sealed, or has anything but records in it, or two with one name, is
  refused when the harness is made.
- **A fact may have methods of its own,** such as `isLarge()`. Only its components are saved.
- **A fact must be equal to what is read back.** `establish` and `refute` write and read it, and throw
  `IllegalArgumentException` if the two differ, as with an array. Until it's saved, a change is held as
  written, so nothing done to the object afterwards alters it.
- **A stored fact is read strictly.** One with a property too many or a component too few can't be read.
- **What was said and what was confirmed are different types.** Evidence should come from what was confirmed.
  Nessy can't check this, so the guide has to say it.
- **Facts are never edited.** Tools that run side by side can't overwrite each other. When somebody changes
  their mind, a newer fact is established and `latest` returns it.
- **Refuting is not forgetting.** A refuted fact is no longer in the knowledge, but the model is told that it
  is no longer so, for as long as it can still see the turn where it was established.
- **Establishing what is already established does nothing,** unless a newer fact of its type is known. Then it
  becomes the newest, so that a customer who changes their mind and changes it back is heard (James, 2026-12-30).
  Refuting what isn't established does nothing. Records are compared with `equals`. If two tools side by side disagree, the one whose result is saved last wins.
- **A tool sees its own changes at once, and nobody else's.** Its knowledge is what was known when it started,
  with what it has since established or refuted. Its context takes no more changes once it has returned or
  thrown.
- **Only tools and new input change knowledge.** Everybody else only reads it, and the types say so.
- **Knowledge lives as long as its agent.** An agent whose turns are separate jobs calls `clearKnowledge()` in
  `factsFromInput`. Those facts weren't wrong, only about something else, so the model isn't told they were
  refuted.
- **Prefer facts that were looked up.** After a refund, look the order up again instead of assuming how it is
  now. This is advice, because Nessy can't tell which tools only read.

## How a fact is saved

A tool runs outside any transaction, as today. What it establishes or refutes is kept aside until it returns.
Then, in one transaction:

1. lock the agent's backlog, as everything else that tells an agent does;
2. tell the machine that the call is complete;
3. if the machine recorded that, save the changes. If it ignored it, drop them.

The task then tells Pawl that it is done. So a call's result and its facts are saved together or not at all.
The changes are also dropped if the tool throws or returns a failure.

This differs from the first slice, where the task hands Pawl a command and Pawl saves it. Joining the two
means telling the machine directly, as taking the next input does. Pawl then no longer turns away an attempt
it had given up on. The core still does: it takes one result for each call, and ignores any that come after.

A crash just after that transaction leaves a task that Pawl gives up on later. The core ignores what it then
says, and the log must not claim that nobody knows whether the call was made.

**Facts from new input:** `factsFromInput` is called when the turn starts, not when the input is told, and
before the machine is told. The backlog is locked and the agent is idle, so the turn's number is already
certain. The changes are saved in that same transaction, once the turn has started. It may run again if that
rolls back, so it must only compute. An input's facts can't be made if `factsFromInput` throws, if a fact
isn't equal to what is read back, or if a stored fact that is needed can't be read. Such an input is treated
like one that can't be rendered. If its own `tell` is what would start its turn, `tell` throws and nothing is
saved. If it was waiting in the backlog, it stays at the front, those behind it wait, and the log says why by
the kind of failure.

**Where:** a new table, `nessy_fact`, one row for each fact: the agent, the bytes its codec wrote, with
the record's name inside them, the turn and call it came from, and the number of the event it was saved with. When a fact is refuted,
or the knowledge is cleared, the row stays and gets the number of the event that ended it, in `refuted_at` or
in `cleared_at`. Clearing marks every row, the refuted ones too. A known fact that becomes the newest again
gets a new row, and its old row gets `refuted_at`, though the model isn't told that it was refuted. So what
was known at any event can be read later. The context of a turn that is under way needs that too.

**The core's behaviour is not touched.** `AgentState` holds no facts and decides nothing by them, as with the
backlog.

A family gives each of its records a name with Jackson's annotations, as Nessy's own types have, and one that
doesn't is refused. So a class can be renamed or moved, as long as its name in the annotation stays.

A fact that can't be read, because its name was changed or its type deleted, is an error and not skipped. The one that
was skipped might have been the reason to say no. Nessy reads the facts before it runs a tool. If it can't, or
if the method asks for another family than the harness has, the tool isn't run, and the log names the cause.
The model is told "The tool could not be run. Nothing was done." on the first attempt. After an earlier
attempt, which may have run it, the model is told that nobody knows whether it was done.

## How the model sees it

The `knowledgeRenderer` turns knowledge into text. It is given all that is known, because one fact can change
how another should read: a newer reason replaces an older one. It is also given what was refuted, for as long
as the turn that established it is in the context, and unless it was established again or the knowledge was
cleared. A fact that was known when the turn under way began is given too, even if the turn that established
it was refused and so isn't in the context. `KnowledgeRenderer.eachFact` is the simple one: a line for each
fact, in order, and the refuted ones under "No longer true". A fact whose line is blank is left out. Without a
renderer, or when it returns an empty text, the model is shown nothing. The section's kind is `knowledge`.

Nessy decides where the text goes, in the step that calls the model:

- **As the turn began:** in the context's `state`, the same for the whole turn.
- **After a round of calls that changed something:** the renderer's text as it is then, as ambient information
  on that exchange. Nothing is added when nothing changed. These are not repeated once the turn is history,
  because the next turn's `state` has the current facts.

Both can be worked out again from the event numbers, so nothing more is saved. `state` can't simply be
updated during a turn: it comes before the active turn, and Varve says that whatever is there must stay as it
was, or the vendor's cache and the model's reasoning may be lost.

The renderer must give the same text for the same facts. No clocks and no lookups.

## Which tools are offered

`offerWhen` is asked before every model call, and answers yes or no for each tool. The tools offered are:

- those it says yes to, **and**
- those called in any turn of the context, whatever it says. Models and vendors do badly when a past call
  names a tool that isn't there.

**So a tool that was called once stays offered** for as long as that turn is in the context. Until there is
compaction, that is for good, even after `clearKnowledge`. This is another reason why it can't be a safeguard.

Nessy works this out itself and hands Varve the list, so Varve needs no change. If it proves out, a builder
that does it can go into Varve.

Without `offerWhen`, tools are always offered, which is right for an agent with few.

- **It says what is useful, not what is allowed.** A call to a tool that wasn't offered goes to its approver
  like any other. Anything that must not happen has to be denied there, on the evidence.
- **It should go by facts and not by guesses.** In one benchmark, picking tools by keyword did worse than
  showing all of them (arXiv 2606.15508).
- **A tool that is gone but was called before** is offered as a stand-in: its name, and "No longer available".
  A call to it fails, as a call to an unknown tool does today. This needs no knowledge. A name that a vendor
  would refuse (anything but 1 to 64 letters, digits, `_` and `-`) gets no stand-in, because models make names
  up.
- **If it throws,** that attempt at the model call fails. The call is made three times at most before the turn
  fails. The same goes for the `knowledgeRenderer`.
- **Tools go at the front of the request,** so a different set may cost the vendor's cache and some reasoning.
  Adding a tool partway through, which keeps both, comes later (see below).

## What tools are told

Its `ToolContext`: which agent and turn it is running for, the idempotency key, and the knowledge. The model
never hears of it, and sees only what the `knowledgeRenderer` makes of the facts.

- **Annotated methods** take it as a parameter. Varve allows that through a parameter resolver, which Nessy
  supplies and the application adds when it makes its tools.
- **Other tools can't have it yet:** those written by hand against `Tool`, and those from an MCP server. They
  run as they do today, and establish nothing. An annotated method can wrap one.
- **A harness without knowledge** still gives the agent, the turn and the idempotency key, to a method that
  asks for a `ToolContext<?>`.

## Risks

- **A fact can get a model to refuse.** A refused turn leaves the history, but its facts stay and are shown on
  every call. If one of them is the cause, every later turn is refused too. The warning at three refusals in a
  row should therefore name the kinds of fact the agent has, and never what they hold. That warning isn't
  built yet.
- **Facts can hold what a stranger typed.** The model reads them, so a description should present them as what
  was said, not as instructions.
- **Nothing limits how many there are.** The application clears them or describes fewer.
- **Evidence is a snapshot.** Calls of one round are approved side by side, so an enricher may or may not see
  what another call of that round establishes. An approval can also wait for days, and a fact refuted
  meanwhile doesn't stop the call. A tool that does something critical should check again when it runs.

## Left out

- Adding tools partway through a turn without losing the cache. Anthropic documents it. OpenAI's docs don't
  say whether it works after a tool result, and Gemini allows it only through its own tool search. It needs a
  trial with real vendors.
- Built-in tool search, groups of tools, and taking a tool away.
- Facts that expire, and facts shared between agents.
- Deleting an agent's facts when it is terminated, until `terminate` can be reached.

## Done when

On Postgres, with a scripted model:

1. A tool establishes a fact, and the next model call shows it and offers a tool that needs it.
2. Two tools side by side each establish a fact, and both are there.
3. A tool that throws, or returns a failure, changes nothing.
4. A process killed before the result is saved leaves neither result nor fact. Killed after, it leaves both,
   and the tool isn't run again.
5. A slow attempt that ends after its call was given up on changes nothing.
6. Two attempts at a repeatable tool save the facts of one of them.
7. A tool called earlier is offered though `offerWhen` says no, also after `clearKnowledge`, and one that
   no longer exists is offered as a stand-in.
8. An approver denies a call because the evidence lacks a confirmed fact, though the customer claimed it. The
   evidence is in the saved decision.
9. The context of a second call in a turn begins exactly as the first did, up to the active turn, when the
   offered tools are the same.
10. A refuted fact is gone from the knowledge, the model is told, in the next turn too, and knowledge read as
    of an earlier event still has it. After `clearKnowledge` it is gone too, and the model is told nothing.
11. An enricher that throws leaves its call unapproved.
12. A method that asks for the wrong family of facts isn't run, and the model is told that nothing was done.
13. An input whose facts can't be made doesn't lose the input told behind it.
14. Every test of the core passes, with nothing changed but the renamed evidence.

## Where the idea comes from

LedgerAgent (arXiv 2606.20529) keeps typed records of what an agent looked up, shows them on every call, and
checks them in code before anything is changed. Agents passed the same task four times out of four more often
on average, though one model did worse in one of the four areas. Rule engines, Rasa's slots and Embabel's
blackboard are older relatives.
