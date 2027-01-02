# Observability

Four things say what an agent does. It helps to keep them apart:

- **Turn events**: what an agent is doing, for a person or a UI, told to a `TurnListener` as it
  happens.
- **The record**: the events an agent saves, [Events](../concepts/events.md), and a row for each
  turn with the path it took, [Trajectories](../concepts/trajectories.md).
- **Traces**: the spans of the work, to find out what happened in one turn.
- **Metrics**: counts and times, for a dashboard.

## What is in them

**Say what happened, never what was said.**

- Nessy itself writes no content into a log, a trace or a metric, at any level: no input, prompt,
  answer, tool argument or result, fact, file, recipient or memory.
- Agent types, tool names, outcomes, error types, counts, times and usage are in all three.
- Ids, trajectory fingerprints and labels are in logs and traces, never on a metric. A label is
  your own word for an input, and is published: do not make one out of what was said.
- A metric's tags take only values from a small, fixed set.
- What Nessy cannot read of its own stores it names by kind and id.
- What others say went wrong is reported as it is, with message, causes and stack: your tools,
  tool sources, approvers, enrichers, renderers, labels, listeners, sources of context, delivery
  handlers and backlog policies, whatever they call, and the model vendor. These may quote content.
  One exception: if a codec's failure is among the causes of what a task or Nessy's own work
  meets, only what the codec itself said is reported, and no causes.

So what your code throws is read by whoever reads your logs. Throw what may be read there. A
thrown tool is logged whole, is tried again only as its policy says, once by default, and the model
is told only that nobody knows whether it was done. To tell the model what went wrong, return
`ToolResult.failed(call, text)`: the text goes to the model and into no log.

Nessy puts nothing in baggage. Baggage that you put there travels with the trace context, which is
saved with each task. To take content out of what is exported, redact it in your OpenTelemetry
Collector.

### From a trace to what was said

The span of a turn names the agent (`gen_ai.agent.name`), its id (`gen_ai.conversation.id`) and
the turn (`nessy.turn.id`). With those, read the turn out of the record:

```java
Turn turn = factory.turns(type, agentId).get(turnId);
```

While developing, a listener can log each turn as it ends:

```java
.listener(
    TurnListener.of(
        l ->
            l.onTurnEnded(
                (agentId, event) ->
                    log.debug("{}", factory.turns(type, agentId).get(event.turnId())))))
```

This writes what was said into your log, so leave it out where that log must not hold it.

## Traces and metrics

Give your Micrometer `ObservationRegistry` to the factory, before the first `harness(..)`, and to
the provider that calls the model:

```java
HarnessFactory factory = HarnessFactory.of(dataSource, transactions).observations(registry);
InferenceProvider model =
    AnthropicProvider.of(config -> config.fromEnv().observations(registry));
```

Nothing is reported without a registry. The factory reports what Pawl does for the agents, every
call of a tool, and every turn that is over. The provider reports the model calls.

### The handlers

Micrometer's own handlers do not know these observations. Put the handlers of Nessy, Varve and Pawl
ahead of them, in the same `FirstMatchingCompositeObservationHandler`:

```java
registry
    .observationConfig()
    .observationHandler(
        new FirstMatchingCompositeObservationHandler(
            new PawlTracing(tracer, propagator),
            new VarveTracing(tracer, propagator),
            new NessyTracing(tracer),
            new PropagatingReceiverTracingObservationHandler<>(tracer, propagator),
            new PropagatingSenderTracingObservationHandler<>(tracer, propagator),
            new DefaultTracingObservationHandler(tracer)))
    .observationHandler(
        new FirstMatchingCompositeObservationHandler(
            new VarveMetrics(meters),
            new NessyMetrics(meters),
            DefaultMeterObservationHandler.builder(meters).build()));
```

`NessyMetrics` and `NessyTracing` are in `org.jwcarman.nessy.harness.observation`. Without them,
a turn's timer and span still have its tags, but they have the times of the report and not of the
turn, and not the names and types of the conventions. `nessy-harness` does not bring
`micrometer-core` or `micrometer-tracing`: add the ones whose handler you use.

In Spring Boot, add `spring-boot-starter-actuator` and `spring-boot-starter-opentelemetry`, and
declare the handlers as beans ahead of Boot's own:

```java
@Bean
@Order(500)
NessyMetrics nessyMetrics(MeterRegistry meters) {
  return new NessyMetrics(meters);
}

@Bean
@Order(500)
NessyTracing nessyTracing(Tracer tracer) {
  return new NessyTracing(tracer);
}

@Bean
@Order(500)
PawlTracing pawlTracing(Tracer tracer, Propagator propagator) {
  return new PawlTracing(tracer, propagator);
}
```

The starter of [Varve](https://jwcarman.org/varve/guides/observability/) registers its own. The
[chat example](https://github.com/jwcarman/nessy/tree/main/nessy-examples/chat-web) shows all of
it.

If you send metrics with OTLP, set this, because Micrometer sends milliseconds otherwise and the
conventions ask for seconds:

```yaml
management:
  otlp:
    metrics:
      export:
        base-time-unit: seconds
```

## What Nessy reports

The names, units and buckets of a turn are those of OpenTelemetry's
[semantic conventions for generative AI](https://github.com/open-telemetry/semantic-conventions-genai),
for an agent's invocation. OpenTelemetry still marks those conventions as in development. Varve's
and Pawl's names are in their own guides.

A turn is reported once, just after it ends, with the times it started and ended. A server that
dies between saving the turn's row and reporting it leaves that one turn unreported.

### Metrics

| Metric | Unit | What it is | Tags |
|---|---|---|---|
| `gen_ai.invoke_agent.duration` | seconds | how long a turn took | `gen_ai.operation.name`, `gen_ai.agent.name`, `error.type` |
| `gen_ai.invoke_agent.inference_calls` | `{inference_call}` | the model calls of a turn, a call that was tried again counted each time | `gen_ai.operation.name`, `gen_ai.agent.name` |
| `gen_ai.invoke_agent.tool_calls` | `{tool_call}` | the tool calls of a turn, failed and denied ones too | `gen_ai.operation.name`, `gen_ai.agent.name` |
| `nessy.approval` | seconds | how long a person was waited for, once for each approval that was put off | `gen_ai.agent.name`, `gen_ai.tool.name`, `nessy.approval.answer` |

`gen_ai.operation.name` is `invoke_agent` and `gen_ai.agent.name` is the agent type.
`nessy.approval.answer` is `approved`, `denied`, or `failed` if nobody answered in time or asking
failed. An approver that decides at once is not in `nessy.approval`.

`error.type` is there only if the turn did not answer:

| `error.type` | The turn ended because |
|---|---|
| `refused` | the model refused |
| `stopped` | the turn policy stopped it |
| `permanent` | a model call failed in a way that trying again cannot help, or the input could not be used |
| `transient` | a model call kept failing in a way that might have passed |
| `unknown` | nobody knows what became of a model call, or the turn could not go on |

A turn whose answer was cut off did answer, so it has no `error.type`. A turn whose input could not
be used counts one model call, as its row does, though no model was asked.

### The span of a turn

The span is `invoke_agent {agent type}`, of kind `INTERNAL`, from when the turn started to when it
ended.

| Attribute | What it is |
|---|---|
| `gen_ai.operation.name` | `invoke_agent` |
| `gen_ai.agent.name` | the agent type |
| `gen_ai.conversation.id` | the agent id |
| `error.type` | as on the metric |
| `gen_ai.usage.input_tokens` | the tokens the turn's model calls read, those of a cache too |
| `gen_ai.usage.output_tokens` | the tokens the turn's model calls wrote, reasoning too |
| `nessy.turn.id` | the turn |
| `nessy.turn.label` | the label of the input that started it |
| `nessy.turn.outcome` | `ANSWERED`, `TRUNCATED`, `REFUSED`, `FAILED` or `STOPPED` |
| `nessy.turn.rounds` | the rounds of tool calls |
| `nessy.trajectory.hash` | the fingerprint of the path it took |
| `nessy.trajectory.version` | the version of the fingerprint |
| `nessy.trajectory.novel` | whether no turn before it took this path |

The two counts of tokens are sums over the turn's own model calls, the failed and the retried ones
too, and not those of its subagents. A call that reported no count adds nothing, and an attribute is
left out if no call reported it.

The span of a turn that did not answer has the status `Error`, with no description. Micrometer sets
that status only with a throwable, so the span also has an exception event that names
`UnansweredTurnException`. Nothing threw it, and it has no message and no stack.

The span is in the trace where the turn ended. A turn that waited for an answer from outside, such
as a person's approval, goes on in the trace of that answer, which Pawl links to the trace that
asked. So the calls before the wait are in an earlier trace than the turn's span. Search for
`nessy.turn.id` and `gen_ai.conversation.id`, or follow the link.

A tool that throws has its exception on its span, message included.

## Where next

- [Events](../concepts/events.md), the durable record a turn leaves behind
- [Trajectories](../concepts/trajectories.md), the path each turn took
