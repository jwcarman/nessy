# nessy-test

Status: approved by James, 2027-01-02, as written.

An application that uses Nessy has nothing to test its agents with. Our own tests get by with a scripted model,
written twice, and waiting loops written by hand. `nessy-test` gives applications both, as two public types.

**Goals**

- Test an agent with no model, no key and no network, and everything else real: its tools, approvers, prompt and
  database.
- Say what the model does in a line or two, and wait for the agent in one.
- When an agent does not get where the test expects, say what it was doing.

**Not goals**

- Testing whether a prompt works on a real model.
- Making a database. Mimeo does that.
- In-memory storage. Tests would run on something nobody ships.
- Moving the clock, such as to see an approval run out of time.

## A test

```java
@SpringBootTest
@MimeoDatabase
class PaymentAgentTest {

  @TestConfiguration
  static class Model {
    @Bean
    InferenceProvider model() {
      return ScriptedModel
          .calls("pay", """
              {"invoice": "INV-7", "amount": 950}""")
          .thenAnswers("Paid.");
    }
  }

  @Autowired TellHarness<Invoice> payments;
  @Autowired HarnessFactory factory;
  @Autowired Bank bank;

  @Test
  void a_payment_waits_for_a_person() {
    var id = AgentId.random();
    var agent = TestAgent.of(factory, PAYMENTS, id);

    payments.tell(id, new Invoice("INV-7", 950));

    var request = agent.awaitApproval();
    assertThat(bank.sent()).isEmpty();

    agent.approve(request);

    assertThat(agent.awaitAnswer()).isEqualTo("Paid.");
    assertThat(bank.sent()).containsExactly("INV-7");
  }
}
```

Nothing here needs Spring. `ScriptedModel` goes wherever an `InferenceProvider` does, and `TestAgent` needs only
the factory.

## `ScriptedModel`

A Varve `InferenceProvider`.

| Call | What the model does |
|---|---|
| `answers(text)` | answers every turn with this |
| `refuses(reason)` | refuses every turn |
| `fails(reason)` | fails every turn for good |
| `calls(tool, arguments)` | calls one tool, then does the next step |
| `calls(Block.ToolCallContent...)` | the same with whatever a model sends: several calls, or words before a call |
| `of(context -> model)` | does what the model that the function returns would do |

After `calls` comes `thenCalls`, `thenAnswers`, `thenRefuses` or `thenFails`. Only the last three give a
`ScriptedModel`, so a script that stops half way does not compile. `calls` returns a nested type, `Steps`.

- **It starts over with each turn**, and finds its step by counting the exchanges the turn holds already. It keeps
  no position of its own, so a restart, a retry or several agents at once do not confuse it.
- A typed answer is its JSON, given to `answers` or `thenAnswers`.
- `calls(tool, arguments)` gives the call the id `call-1` in the first step, `call-2` in the second, and so on.
- It tells a narrator the whole text of an answer in one piece, so that what shows words as they arrive can be
  tested too.
- `shown()` is every `InferenceContext` it was given, in order, to check what a prompt came to. One model shared by
  several tests has those of all of them.
- `of` is for a model that differs by input, or that throws once, which the harness tries again, and then works:

```java
ScriptedModel.of(context -> asksForMoney(context)
    ? ScriptedModel.refuses("policy")
    : ScriptedModel.answers("Noted."))
```

## `TestAgent`

One agent, by its factory, type and id. It only reads what `HarnessFactory` already offers, and answers approvals
through `replies()`.

| Call | What it does |
|---|---|
| `awaitApproval()` | waits until the agent has an approval request waiting, and returns the oldest |
| `approve(request)` | approves it, and names nobody as the one who did |
| `deny(request, reason)` | denies it, likewise |
| `awaitTurn()` | waits until the agent is idle with no input waiting, and returns its last turn |
| `awaitAnswer()` | the same, and returns the text of the answer |
| `within(duration)` | the same agent, waiting this long in place of 10 seconds |

- An approval of a subagent is found too, and is answered where it belongs.
- **Out of time is an `AssertionError`** that says what the agent was doing: its activity, how many inputs wait,
  and the names of the tools that wait for approval.
- `awaitAnswer` also fails if the last turn was refused or failed, and says which.
- Approving or denying what no longer waits is an `AssertionError`, and so is waiting for a turn of an agent that was
  never told anything.

Its Javadoc says two things about use. An input told in a transaction that has not committed is not worked on, so a
test must not be `@Transactional`. And some things come after a turn has ended: the
outcome of an `ask`, the turn's trajectory, its summary, and what listeners are told. A test waits for those itself.

## The module

- `nessy-test`, package `org.jwcarman.nessy.test`, in the BOM. Applications use it in test scope.
- It depends on `nessy-harness` alone. It brings no test framework and no assertion library.
- Every mention of `nessy-testing`, a module that no longer exists, goes from the root POM.
- `chat-web`'s own `ScriptedProvider` is replaced by `ScriptedModel`, as the proof that it is enough. The harness
  keeps its own: Maven does not allow a module's tests to use a module that depends on it.
- A guide, `docs/guides/testing.md`, with the test above.

## For James to approve

1. The names: `nessy-test`, `ScriptedModel` (with `Steps`) and `TestAgent`.
2. Waiting for the outcome of an `ask`, and for listeners, is left to the test.
3. Time cannot be moved.
