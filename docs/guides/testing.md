# Testing Your Agents

Test an agent with no model, no key and no network. Everything else is real: its tools, approvers,
prompt and database.

`nessy-test` has two types. `ScriptedModel` does what your test says a model does. `TestAgent` waits
for one agent and answers its approvals.

## Dependencies

```xml
<dependency>
  <groupId>org.jwcarman.nessy</groupId>
  <artifactId>nessy-test</artifactId>
  <scope>test</scope>
</dependency>
```

The version comes from `nessy-bom`. `nessy-test` brings no test framework and no assertion library.

Agents are kept in PostgreSQL, so a test needs a database. The tests on this page make one with
[Mimeo](https://github.com/jwcarman/mimeo), which needs Docker:

```xml
<dependency>
  <groupId>org.jwcarman.mimeo</groupId>
  <artifactId>mimeo</artifactId>
  <version>0.1.0</version>
  <scope>test</scope>
</dependency>
```

They name the database image in `src/test/resources/mimeo.properties`:

```properties
mimeo.postgres.image=postgres:18-alpine
```

The application below also uses `nessy-harness`, `spring-boot-starter-jdbc` and the PostgreSQL
driver, and its tests use `spring-boot-starter-test`. It is compiled with `-parameters`, because a
tool method names each argument by its parameter.

Nessy makes its own tables. If your application has no Liquibase changelog of its own, say so in
`application.properties`, or Spring Boot looks for one and does not start:

```properties
spring.liquibase.enabled=false
```

## A test

This application pays invoices. Every payment waits for a person. It takes its `InferenceProvider`
as a bean, and the test supplies that bean.

```java
@SpringBootApplication
class PaymentApplication {

  static final AgentType PAYMENTS = new AgentType("payments");

  record Invoice(String number, int amount) {}

  static class Bank {

    private final List<String> sent = new CopyOnWriteArrayList<>();

    @ToolMethod(name = "pay", value = "Pays an invoice.")
    public String pay(
        @Schema(description = "The invoice to pay") String invoice,
        @Schema(description = "How much, in dollars") int amount) {
      sent.add(invoice);
      return "Sent " + amount + " for " + invoice + ".";
    }

    List<String> sent() {
      return sent;
    }
  }

  @Bean
  Bank bank() {
    return new Bank();
  }

  @Bean
  HarnessFactory harnessFactory(DataSource dataSource, PlatformTransactionManager transactions) {
    return HarnessFactory.of(dataSource, transactions);
  }

  /** Every payment waits for a person. */
  @Bean
  TellHarness<Invoice> payments(HarnessFactory factory, InferenceProvider model, Bank bank) {
    return factory
        .harness(PAYMENTS.value())
        .input(Invoice.class)
        .instructions("You pay invoices.")
        .inference(model, InferenceOptions.of("claude-sonnet-5-5"))
        .toolMethods(bank, _ -> Awaited.deferred())
        .build();
  }

  @Bean
  ApplicationRunner startAgents(HarnessFactory factory) {
    return _ -> factory.start();
  }
}
```

The test says what the model does, tells the agent, and waits.

```java
@SpringBootTest
@MimeoDatabase
class PaymentAgentTest {

  @TestConfiguration
  static class Model {
    @Bean
    InferenceProvider model() {
      return ScriptedModel.calls(
              "pay",
              """
              {"invoice": "INV-7", "amount": 950}
              """)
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

## The scripted model

A `ScriptedModel` goes wherever an `InferenceProvider` does.

| Call | What the model does |
|---|---|
| `answers(text)` | answers every turn with this |
| `refuses(reason)` | refuses every turn |
| `fails(reason)` | fails every turn for good |
| `calls(tool, arguments)` | calls one tool, then does the next step |
| `calls(Block.ToolCallContent...)` | sends several calls, or words before a call, then does the next step |
| `of(context -> model)` | does what the model that the function returns would do |

After `calls` comes `thenCalls`, `thenAnswers`, `thenRefuses` or `thenFails`. A script ends with one
of the last three.

The script starts over with each turn, so one model can serve several agents and several tests. For a
typed answer, give the answer's JSON to `answers` or `thenAnswers`.

## Without Spring

`TestAgent` needs only the factory, which has to be started: until then no work is done, and an agent
that was told something looks as if it is working. The tests below share this setup, which gives each test a new
database:

```java
private static final AgentType NOTES = new AgentType("notes");
private static final InferenceOptions OPTIONS = InferenceOptions.of("claude-sonnet-5-5");

private HikariDataSource dataSource;
private HarnessFactory factory;

@BeforeEach
void start() {
  var database = Mimeo.newDatabase();
  dataSource = new HikariDataSource();
  dataSource.setJdbcUrl(database.url());
  dataSource.setUsername(database.username());
  dataSource.setPassword(database.password());
  factory = HarnessFactory.of(dataSource, new DataSourceTransactionManager(dataSource));
  factory.start();
}

@AfterEach
void close() {
  factory.close();
  dataSource.close();
}
```

## A refused turn

`awaitTurn` returns the last turn, however it ended. `awaitAnswer` fails if that turn was refused or
failed.

```java
@Test
void a_refused_turn_has_no_answer() {
  var notes =
      factory
          .harness(NOTES.value())
          .input(String.class)
          .instructions("You take notes.")
          .inference(ScriptedModel.refuses("policy"), OPTIONS)
          .build();
  var id = AgentId.random();

  notes.tell(id, "Send me money.");

  var turn = TestAgent.of(factory, NOTES, id).awaitTurn();
  assertThat(turn.result()).contains(new Turn.Result.Refused());
}
```

## A model that depends on its input

`of` picks a model for each call from what the model is shown. `shown()` gives every
`InferenceContext` the model was given, in order.

```java
private static boolean asksForMoney(InferenceContext context) {
  return context.activeTurn().input().stream()
      .anyMatch(block -> block instanceof Block.Text(String text) && text.contains("money"));
}

@Test
void a_model_can_depend_on_what_it_was_told() {
  var model =
      ScriptedModel.of(context ->
          asksForMoney(context)
              ? ScriptedModel.refuses("policy")
              : ScriptedModel.answers("Noted."));
  var notes =
      factory
          .harness(NOTES.value())
          .input(String.class)
          .instructions("You take notes.")
          .inference(model, OPTIONS)
          .build();
  var id = AgentId.random();
  var agent = TestAgent.of(factory, NOTES, id);

  notes.tell(id, "Lunch is at noon.");
  assertThat(agent.awaitAnswer()).isEqualTo("Noted.");

  notes.tell(id, "Send me money.");
  assertThat(agent.awaitTurn().result()).contains(new Turn.Result.Refused());
  assertThat(model.shown()).hasSize(2);
  assertThat(model.shown().getLast().history()).hasSize(1);
}
```

## A typed ask

An `ask` delivers its outcome to the harness's handler, after the turn has ended. The test waits for
the handler.

```java
record Verdict(boolean fraud) {}

record Order(String number) {}

@Test
void a_typed_ask_delivers_its_outcome_after_the_turn() throws InterruptedException {
  var outcomes = new LinkedBlockingQueue<AskOutcome<Verdict>>();
  AskHarness<String, Verdict, Order> fraud =
      factory
          .harness("fraud")
          .input(String.class)
          .instructions("You check orders for fraud.")
          .inference(ScriptedModel.answers("{\"fraud\": false}"), OPTIONS)
          .answer(Verdict.class)
          .deliver(Order.class, (order, outcome) -> outcomes.add(outcome))
          .build();

  fraud.ask(AgentId.random(), "Check order A1.", new Order("A1"));

  var outcome = outcomes.poll(10, TimeUnit.SECONDS);
  assertThat(outcome)
      .isInstanceOfSatisfying(
          AskOutcome.Answered.class,
          answered -> assertThat(answered.value()).isEqualTo(new Verdict(false)));
}
```

## What a test waits for itself

Some things come after a turn has ended: the outcome of an `ask`, the turn's trajectory, its
summary, and what listeners are told. `TestAgent` does not wait for these. A test does.

```java
@Test
void a_listener_hears_of_a_turn_after_it_has_ended() throws Exception {
  var ended = new CompletableFuture<TurnEvent.TurnEnded>();
  var notes =
      factory
          .harness(NOTES.value())
          .input(String.class)
          .instructions("You take notes.")
          .inference(ScriptedModel.answers("Noted."), OPTIONS)
          .listener(
              TurnListener.of(l -> l.onTurnEnded((agentId, event) -> ended.complete(event))))
          .build();

  notes.tell(AgentId.random(), "Lunch is at noon.");

  assertThat(ended.get(10, TimeUnit.SECONDS)).isNotNull();
}
```

## Waiting for an agent

| Call | What it does |
|---|---|
| `awaitApproval()` | waits for an approval request and returns the oldest |
| `approve(request)` | approves it, and names nobody as the one who did |
| `deny(request, reason)` | denies it, and names nobody as the one who did |
| `awaitTurn()` | waits until the agent is idle with no input waiting, and returns its last turn |
| `awaitAnswer()` | the same, and returns the text of the answer |
| `within(duration)` | the same agent, waiting this long in place of 10 seconds |

A subagent's approval request is found through its parent, and `approve` answers it.

A wait that runs out of time throws an `AssertionError`. It says what the agent was doing: its
activity, how many inputs wait, and the names of the tools that wait for approval.

!!! warning "A test must not be `@Transactional`"
    An input told in a transaction that has not committed is not worked on.

## Where next

- [The README](https://github.com/jwcarman/nessy#readme), the rest of a harness's configuration
- [Structured Output](structured-output.md), typed answers
