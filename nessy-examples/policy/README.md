# Nessy Example: a policy engine decides

Wiring, and nothing else. The pieces live in the library now:

- `nessy-approval-policy` — `Verdict`, `PolicyEngine`, `PolicyEnricher`, `PolicyApprover`
- `nessy-approval-policy-opa` — `OpaPolicyEngine`, `InputDocumentRenderer`, `DecisionInterpreter`

This example used to carry its own copy of the OPA adapter. It doesn't any
more, which is the point: an example that reimplements the library isn't
showing you how to use the library.

## The whole thing

```java
var opa = OpaPolicyEngine.of(policy -> policy
    .url("http://localhost:8181")
    .decisionPath("nessy/tools/decision"));

harness
    .enricher(new PolicyEnricher(opa))
    .tool(payments, PolicyApprover.of(policy -> policy.delegate("humans", desk)));
```

There are two objects, and both are needed. `PolicyEnricher` asks the engine and
adds the verdict to the call's evidence, which the harness saves.
`PolicyApprover`, the tool's approver, reads that verdict and carries it out. An
approver that finds no verdict denies the call.

`desk` is your own `Approver`, the one that parks a call for a person.

Two decisions belong to the application and nothing else: **which policy**, and
**who the policy is allowed to name**. `delegate` is an allowlist — given a
registry of every approver in the process, a policy file could name one that
always says yes, and the gate would be one text edit from being no gate at all.

## Three verdicts, and why not four

```rego
default decision := {"effect": "deny", "reason": "no rule allowed this"}

decision := {"effect": "allow"} if {
    input.toolName in {"disk_usage", "containers"}
    not production
}

decision := {
    "effect": "delegate",
    "to":     "humans",
    "term":   "PT72H",
    "reason": sprintf("%s targets production", [input.toolName]),
} if production

production if startswith(object.get(input, ["arguments", "target"], ""), "prod-")
```

`allow`, `deny`, `delegate`. There's no `ask`, because a desk that parks a call
and waits **is** an approver — so asking a person was never a kind of answer,
only delegation to a particular one. That's what lets a policy name a review
agent or a change board tomorrow without any Java changing.

Note `term`. "Production waits three days" is a sentence in the policy rather
than a constant in Java, and it reaches the desk as the evidence `policy.term`.
Everything else the policy attaches rides along the same way, under any name but
`verdict`, which is taken: a call whose decision has such a field is not approved.

## Your decision rule needs a default

Not style — it's the only way to tell a working gate from a broken one.
Measured against the real binary:

| | HTTP | body |
|---|---|---|
| `/v1/data/nessy/tools/decision` | 200 | `{"result":{...}}` |
| `/v1/data/nessy/tools/decisionn` *(typo)* | **200** | **`{}`** |
| rule undefined | 200 | `{}` |
| policy never loaded | 200 | `{}` |

OPA answers 200 to nearly everything, and a mistyped path is byte-identical to
a rule that legitimately didn't fire. Read `{}` as "no" and a misconfiguration
denies **everything, forever**, with nothing in any log. With a `default` the
rule is always defined, so the presence of `result` becomes a health check —
and its absence is reported as a broken gate instead of served as a denial.

## The document is built field by field

A policy engine logs its input and is frequently somebody else's service, so
`InputDocumentRenderer` builds the document field by field rather than
serializing the `ApprovalRequest`. A field added to the request later cannot
reach a policy engine until somebody decides it should. There are tests for the
standard shape and for AuthZEN's.

## A broken control is not permission

An engine that's down, slow, or misconfigured **throws**, so the request is tried
three times and then the call is not approved, and the log names the failure.
That is what you need at 3am: a failed request means the gate is broken; a
denial means the gate worked.

## AuthZEN

`InputDocumentRenderer.authzen(mapper)` and `DecisionInterpreter.authzen()` speak the OpenID
Foundation's Authorization API 1.0, for a shop already running such endpoints.
Be aware of the limit: AuthZEN's response is
`{"decision": <boolean>, "context": {...}}` — it standardizes allow and deny
and **cannot express `delegate`**. A policy that needs to route a call to a
person needs a richer answer than AuthZEN defines, which is the argument for
the interpreter being a seam rather than one shape for everybody.

## Running it

Tagged `container` and skipped by default, so `clean verify` still passes with
no Docker:

```bash
./mvnw -pl :nessy-example-policy test -Dnessy.excludedGroups=
```

It loads the shipped `nessy.rego` — not a copy — into the real OPA binary.
Rego can't be reasoned about from Java: a rule either sees a field or it
doesn't, and the only honest way to know is to run it.
