# Nessy Example: Chat Web

A chat with an agent in a browser, with the thing a terminal cannot show well:
**a tool that waits for a person, and keeps waiting if the page closes or the
server restarts.**

It is built on `nessy-harness`. There is no Nessy Spring Boot starter here, so
`NessyConfiguration` makes the harness factory and the agents' streams itself.
The rest is the application: how it reaches a model, what its tools are, which
of them needs a person, and where that person is asked.

## What it shows

**An agent that is told.** `POST /api/agents/{id}/messages` tells the agent and
answers at once: `202` with an empty body. The turn runs on the factory's own
threads, so no request is held while the model works. A message with no text,
or only blanks, is a `400`. The id is a UUID that the caller makes; a new one is
a new conversation.

**Uploads are media blocks.** The body of `POST /api/agents/{id}/messages` is
`{"text": "...", "attachments": [{"name": "...", "mediaType": "image/png", "data": "<base64>"}]}`;
`attachments` may be left out. Each attachment becomes a `Block.Media` after
the text, so that a model that can read an image or a PDF is given it. A file
that the model's vendor does not take is replaced with a note, and the model is
told that it could not be given the file. A blank or missing `name` means the
file has none. An attachment `Block.Media` refuses (a bad media type, bad
base64, a name over 200 characters) is a `400` with `{"error": "..."}`, and
nothing is queued. A message still needs text. A transcript line shows a file
as `[image/png "pixel.png"]`, or `[image/png]` when it has no name.

**The tools are annotated methods.** `ChatTools` has `days_until`, which runs at
once, and `send_email`, which a person approves. `toolMethods` gives each to the
agent with its approver, and `describeAction` writes the line a person reads
before approving an email.

**A notebook and a plan** come from `nessy-memory-notebook` and `nessy-planning`,
each installed with one `feature(..)` line in `ChatConfiguration`. The model
keeps notes with `remember`, `revise`, `recall` and `forget`, and its task list
with `update_plan`. Neither waits for a person, as both change only what the
agent keeps for itself. The model is shown an index of its notes, as it was when
the turn started, and its plan as it stands before each call. Both are kept per
conversation, in the database, so a new chat has neither. The page shows them
only as the tool chips of the turn that used them.

**Messages sent while the agent is working are batched.** They wait in the
agent's queue and are given to it together, as one message: joined with a blank
line, in the order they arrived, and answered in one turn
(`BacklogPolicy.mergeBy` in `ChatConfiguration`). A message to an idle agent
starts its turn at once. A message that waits is not in the transcript until its
turn starts: a page reloaded in the meantime shows it when the turn starts.

**A long conversation is summarized** by `SummarizedHistory` of
`nessy-summaries`, with the agent's own model, once a call's input passes
`chat.history-tokens`, 100,000 unless set. **The model must be able to read more
than twice that.** A local model is often loaded with far less, so set
`CHAT_HISTORY_TOKENS` below half the context it is loaded with: for a model
loaded with 8192 tokens, 3000. The instructions and the tools count against the
limit too.

**One stream carries what happens.** `GET /api/agents/{id}/events` is an Odyssey
stream with the events of a turn, written by `OdysseyTurnListener`. Each event
is named by its kind and has the turn's `turnId`:

| Event | What it says |
|---|---|
| `turn-started`, `turn-ended` | a turn began, or is over |
| `model-called` | a model call began, one made again included: a new draft |
| `text-delta`, `thinking-delta` | the next words |
| `tool-call-requested` | the model asked for a tool |
| `approval-requested` | a call waits for a person |
| `tool-call-completed` | a call is over, and whether it failed; a denial is a failure |
| `subagent-event` | an event of a subagent; this agent has none |

An event of a call also has its `callId` and the tool's name. An event carries
no arguments, results or reasons. The page reads what was said,
and how a turn ended, from `GET /api/agents/{id}`, which returns the transcript,
the approvals that wait and whether the agent is working. A browser that
reconnects with `Last-Event-ID` is sent what it missed. A stream is kept for a
day after its last event.

**The approval waits in Nessy.** The email tool's approver puts its answer off
and keeps nothing, so the application holds no approval state. The request
outlives the page and the process. A card is listed from
`factory.work().status(..).waitingApprovals()`. A decision is
`POST /api/agents/{id}/approvals/{key}` with `{"decision": "approve"}`, or
anything else for a denial. The key is the call's idempotency key, and it is the
same after a restart. The controller passes the decision to
`factory.replies().approve(type, agent, key, result)`. `Applied` is `202`.
`Ignored` is `409`: the request was already answered, its deadline passed, or
the key is not waiting. A key that is not a UUID is `400`. After a `202` or a
`409` the page redraws its cards from the state. If the answer does not go
through, the buttons come back and the page says to try again. If the answer is
refused with a `400`, the buttons come back and the page says the answer was
refused. An approval waits for 10 days.

**The page shows what the agent is doing.** While a turn is in progress the page
shows a typing bubble, and "waiting for you…" while an approval card is waiting.
What a turn does on the way to its answer is one quiet steps block above that
answer. The input is never disabled, because a message sent now is accepted.

**A page opened or reconnected mid-turn catches up from the state.** The page
opens the stream first, then reads the state when the stream opens, and reads it
again on every reconnect. A stream joined without an event id replays nothing,
so what happened before the page joined is found in the state. A turn the page
joined in the middle has only its later words on screen; when it ends, the page
draws the whole turn from the state. A reconnect that replays nothing redraws
from the agent's state any turn that ended while the page was away, and the turn
in progress, and keeps the rest of the screen. If the browser closes the stream
for good, because the server answered with something other than an event stream,
or if the state read fails, the page opens a new stream after three seconds.

**The address names the conversation.** Back, Forward or an edited address open
the conversation it names, with what you had typed and attached for it. An address
that names no conversation is put back to the one on screen. If a message fails to
send after you have moved to another conversation, its text and files go back to
the box of its own conversation.

**Two tabs on one conversation** show the same thing. The tab that did not send a
message draws it from the state when its turn starts, and a card answered in one
tab goes from the other.

**Metrics and traces** go over OTLP to the Grafana of the compose file. The harness factory is
given the application's `ObservationRegistry`, and `NessyConfiguration` declares `NessyMetrics`,
`NessyTracing` and `PawlTracing` ahead of Boot's own handlers; Varve's starter declares its own. Open
Grafana on <http://localhost:3000>: Explore, then Tempo for the traces and Prometheus for the
metrics. Each turn has a span `invoke_agent chat` and the `gen_ai.invoke_agent.*` metrics; the names
are in [Observability](../../docs/guides/observability.md).

**The endpoint decides who may answer.** Nessy does not check who is answering.
This example puts no login in front of the page's endpoint, so an application
that copies it must guard it.

The example has no sign-in, so whoever has a conversation's link can read it,
write in it and approve its emails.

`send_email` sends nothing. It is the right *shape* — outward-facing and
irreversible — without being something you could point at a stranger.

## Using the page

The page is three static files (`index.html`, `app.js` and `style.css`) with
no build step. It also loads markdown-it, highlight.js and Lucide (the icons),
which the application serves from WebJars (`/webjars/...`), so nothing is
fetched from the internet but the brand faces.

**The message box keeps the cursor.** The cursor is in the box when the page
loads, after you send, after you answer a card and when a turn ends. It stays
where it is when you are selecting text or using another control. The box
grows with what you type, up to six lines, and then scrolls.

| Key | What it does |
|---|---|
| Enter | Sends the message. An empty message is not sent. |
| Shift+Enter | Starts a new line. |
| Up, with the cursor on the first line | Brings back your earlier messages in this conversation, newest first. |
| Down | Goes back toward the newest message, then to what you were typing before. |
| Escape | Clears the box. |

A message you have not sent is kept for the tab, per conversation, and is still
in the box after a reload. **New chat** is the pen button beside the box. If the
conversation has messages, it asks first. It then takes a new id: the old
conversation stays as it is, and opening its address again shows it.

**Attaching files.** The paperclip beside the message box picks images or documents. The chosen
files are listed by name above the box, each with a button to remove it, and are sent with the next
message and then cleared. Until then they stay with the conversation they were
attached in, as typed text does, but a reload drops them. The page refuses a file over 10 MB, before it is sent, and says which.

**Answers are formatted.** Answers are rendered as Markdown by markdown-it,
with raw HTML off. Headings, lists, quotes, links, tables and code blocks are
drawn as such; a code block shows its language, and highlight.js colours it
when it knows that language. Text that looks like HTML is
shown as text, and images are not loaded. A link opens in a new tab. An answer
that is still streaming is formatted as it arrives. Your own messages are shown
as you typed them.

**Copy.** Each finished answer has a copy icon in the strip along its bottom.
It copies the answer's Markdown, as the agent wrote it.

**The steps block.** What a turn did on the way to its answer is one block above
the answer, hanging off a thin rule and closed until you open it. It holds the
model's thinking, what it said before calling a tool, and the tool calls. While
the turn works, its heading says "Thinking…" or "Calling a tool…", light sinks
down the rule (a steady rule if you prefer reduced motion), and the closed block
shows the last three lines of the thinking, the oldest dimmed. Once the answer
starts, the block settles, and its heading says how long the work took and how
many tools it called, for example "Worked for 38s with 1 tool". An open block
keeps its heading pinned at the top while you scroll through it, so you can
close it from anywhere. Words the model writes are shown as a bubble while they
stream; if a tool call follows them, they were on the way to the answer, and
they move into the block. Thinking is only seen live: the state does not have
it, so after a reload a turn's block holds what it said and the calls it made.

**Tool calls are chips.** In an open steps block, each run of calls is a row of
chips, one for each call, in the order they were asked for. A chip is named for
its tool, with a check when the call is done and a cross when it failed or was
denied. Opened, it shows the tool's name, not the arguments; "you approved it"
or "you denied it" if you answered its card in this tab; and how the call ended.
For a call the page watched end that is "days_until done" or "send_email
failed"; for one drawn from the state it is the result's text, which begins
"failed:" or "denied:" when there is none to give. Pointing at a chip shows that
last line.

**Scrolling.** While you are at the bottom of the conversation, new content
keeps the view at the bottom. If you scroll up, the view stays where you put
it, and a **Jump to latest** button takes you back.

**Approval cards** come up like toasts in the conversation's bottom corner and
stay until answered. Each shows what will be done, the tool, how long is left to
answer (in days and hours while there is a day or more) and the arguments.
Approve comes first.

**Themes.** The page uses a light or a dark theme, as your system is set,
in the Nessy palette from `brand/`: the header is the mark and the wordmark on
Deep Teal with a waterline under it, and the tab icon is the Nessy face. The
brand faces load from Google Fonts, with system faces when they cannot. The
button at the right of the header switches between light and dark; the page
remembers the choice in the browser and follows the system until you choose.

**The agent is typing.** While the agent works, the reply starts as a bubble
at the foot of the conversation with three humps swimming and a clock that
counts how long the agent has been at it. The answer's words take the bubble's
place when they arrive. The humps stay still if your system asks for reduced
motion. While a card waits for you there is no bubble, and the page says
"waiting for you…".

## Run it

Run the example from the repository root. `spring-boot:run` starts the compose
file beside this README (Postgres and Grafana) and stops it on exit. Defaults target
[LM Studio](https://lmstudio.ai) on `localhost:1234`:

```bash
./mvnw -q -pl :nessy-example-chat-web -am install -DskipTests
./mvnw -q -pl :nessy-example-chat-web spring-boot:run
```

The `install` builds the example and everything it depends on; `spring-boot:run`
then runs the example alone. Run the `install` again after changing any module.
The compose file publishes Postgres on port 5432, and Grafana on 3000, 4317 and 4318, on the
loopback address only, so nothing else on the network reaches them, and the example cannot run
beside another one that uses those ports.

Then open <http://localhost:8080>. Ask it to email someone and watch the card
appear. Close the tab and open it again: the card is still there.

| Variable | Default | What it sets |
|---|---|---|
| `CHAT_PROVIDER` | `lmstudio` | which of `varve.providers` answers |
| `CHAT_MODEL_ID` | `qwen/qwen4-35b-a3b` | the model |
| `CHAT_MODEL_URL` | `http://localhost:1234/v1` | the base URL of the `lmstudio` provider |
| `CHAT_HISTORY_TOKENS` | `100000` | the input tokens over which older turns are summarized; below half the context the model is loaded with |
| `SPRING_DATASOURCE_URL`, `_USERNAME`, `_PASSWORD` | the compose file's database | where the agents are kept |
| `OTLP_TRACES_URL` | `http://localhost:4318/v1/traces` | where traces go |
| `OTLP_METRICS_URL` | `http://localhost:4318/v1/metrics` | where metrics go |

## What it does not do

**It needs Postgres.** Agents, their turns, their notes and plans, what waits for
a person and the streams are all rows. The `docker-compose.yml` beside this README runs the
database the defaults point at (`localhost:5432/nessy`, user `nessy`, password
`nessy`); `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` and
`SPRING_DATASOURCE_PASSWORD` point it somewhere else.
