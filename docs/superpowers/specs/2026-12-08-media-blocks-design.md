# Media blocks: images and documents in the block grammar

**Status: DESIGN. Every question ruled by James, 2026-12-08 (§10); the spec as a whole awaits
approval.** Every name marked **(Q-n)** is a new public concept under the design-authority rule;
§10 records each ruling.

Date: 2026-12-08. Amends `Block` (the sealed content grammar in `nessy-api`) and the
`InferenceProvider` SPI. Cites `2026-08-28-actor-composition-design.md` §9 item 4 ("dropping an
image silently would be the wrong answer"), `2026-09-24-inline-inference-and-the-turn-executor-design.md`
§7.2 (`record Screenshot(byte[] png)` needs an image block), and
`2026-09-29-openai-responses-design.md` §8 ("when it grows one, `OpenAiRequests` is where it
lands").

Written on Opus 5.5, not Fable. The model policy puts specs on Fable; James may want a Fable pass
before ratifying.

---

## 1. The gap

`Block` has four kinds: `Text`, `Commentary`, `Provider` and `ToolCall`. Content is text. An agent
cannot be shown a screenshot, a PDF or a chart, and a tool cannot hand one back. Every current
harness for Claude, OpenAI and Gemini can do both, and the 2026-12-08 review ranked it a major gap.

It used to be possible. The pre-transplant grammar had `ImageBlock(String mediaType, String
base64Data)`, legal in user content only, and the transplant of the nessyng engine dropped it.
Nothing ruled it out; it was not carried across.

Where the hole shows today:

- **No input can carry media.** `InputRenderer<I>` already returns `List<Block.InputContent>`, and
  its javadoc says that is "what lets an input carry more than text later without a second door
  being cut for it". The door exists; the grammar has nothing to put through it.
- **MCP tools encode media as prose.** `McpTool.toToolResult` writes an `ImageContent` or
  `EmbeddedResource` as the JSON of the content object, base64 included, into one `Block.Text`.
  The model receives a few hundred kilobytes of base64 as text. The README calls this "v1 degrades
  honestly".
- **Every adapter flattens tool results to text.** Anthropic, Bedrock, Gemini and both OpenAI
  projections pass a `Succeeded` outcome through a `text(blocks)` helper.
- **No adapter refuses anything.** There is no point at which a provider says "I cannot carry
  this". A block an adapter does not understand would be dropped by its `text()` helper.

## 2. What the vendors carry

Read from vendor documentation and SDK source on 2026-12-08. "Tool result" means the tool-result
slot of the wire (`tool_result`, `function_call_output`, `functionResponse`, `toolResult`).

| | Anthropic | OpenAI Responses | OpenAI Chat | Gemini | Bedrock Converse |
|---|---|---|---|---|---|
| Image in input, inline bytes | yes (base64) | yes (data URL) | yes (data URL) | yes (`inlineData`) | yes (raw bytes) |
| Image media types | jpeg png gif webp | jpeg png webp gif (non-animated) | same as Responses | jpeg png webp heic heif | jpeg png gif webp |
| PDF in input, inline bytes | yes (`document`) | yes (`input_file`, `file_data`) | yes (`file`, PDF only) | yes (`inlineData`) | yes (`document`, `format=pdf`) |
| Other documents | `text/plain` only | txt md json html xml csv xlsx docx pptx … | no | txt md html xml docx xlsx pptx … | txt md csv html doc docx xls xlsx |
| Image in a tool result | yes | yes (`input_image` item) | **no** — tool messages are text only | yes on Gemini 3+ (`FunctionResponsePart`) | per model (Claude, Nova) |
| PDF in a tool result | yes | yes (`input_file` item) | **no** | yes on Gemini 3+ | per model |
| URL source | image, PDF | image, file | image | image (`fileData`) | none |
| Provider file reference | Files API `file_id` | Files API `file_id` | `file_id` | Files API URI (expires in 48 h) | S3, Nova only |
| Name required | no (`title` optional) | `filename` with `file_data` | `filename` | no | **yes**, 1–200 chars, alphanumerics, single spaces, `-()[]`, no dots |
| Per-item ceiling | image 10 MB (5 MB on Bedrock/Vertex) | file 50 MB | file 50 MB | 20 MB inline for the whole request | image 3.75 MB, document 4.5 MB |
| Per-request ceiling | 128 MB; 600 images | 512 MB; 50 MB of files | — | 20 MB inline | 20 images, 5 documents |

MCP's `CallToolResult` content is `text`, `image` (base64 + `mimeType`), `audio`,
`resource_link` (a URI) and `resource` (embedded; `text` or base64 `blob`, with a `mimeType`).

Three things fall out of the table:

1. **Inline bytes are the only source every vendor accepts.** URLs are missing on Bedrock;
   provider file references are vendor-scoped, workspace-scoped, and on Gemini expire in two days.
2. **Images and documents are separate kinds on every wire but Gemini's.** Anthropic has `image`
   and `document`, OpenAI `input_image` and `input_file`, Bedrock `ImageBlock` and
   `DocumentBlock`. Gemini has one `Part` keyed by MIME type, which can carry either.
3. **The tool-result slot is where the vendors disagree.** OpenAI Chat cannot carry media there at
   all, Gemini only from version 3, Bedrock only on some models.

## 3. Two new kinds

```java
/** A picture, for the model to look at. */
record Image(String mediaType, String data)            // (Q-1, Q-2)
    implements InputContent, ToolResultContent { … }

/** A document, for the model to read: a PDF, a spreadsheet, a page of text with its layout. */
record Document(String name, String mediaType, String data)   // (Q-1, Q-2, Q-3)
    implements InputContent, ToolResultContent { … }
```

Jackson discriminators `image` and `document`, beside `text`, `provider`, `commentary` and
`tool-call`. They are a compatibility surface from the day they ship, because stored transcripts
name them.

### 3.1 Why two kinds and not one

One `Media(mediaType, data)` record would follow Gemini, which keys everything by MIME type. Four
of the five wires do not: each has an image block and a document block, with different fields
(a document has a name; an image has none) and different rules (a document on Bedrock needs a
`format` and a sanitized name, a document on Anthropic can be cited). The adapter would recover
the split by inspecting the media type, and two adapters would recover it differently. The block
should say which it is, as `Commentary` and `Text` do, so nothing downstream infers it.

**Not "File".** Every vendor uses "file" for a stored upload referenced by id (Anthropic's and
OpenAI's Files API, Gemini's `fileData`). A Nessy `File` block holding bytes would read as one of
those to anyone who knows the wires. `Document` is Anthropic's and Bedrock's word for exactly this.

### 3.2 Bytes as base64 text, not `byte[]`

`data` is the content base64-encoded (RFC 4648, standard alphabet, padded).

A `byte[]` component would make the record not a value: arrays compare by identity, and a caller
holding the array can change a stored block afterwards. That is the same argument `ToolCall`
makes against a `JsonNode`, and the same answer: hold text, which is immutable, compares by value,
and serialises as itself. Base64 is also what three of the five wires want (Anthropic, OpenAI,
and MCP all speak base64), so for them the adapter passes it straight through.

Construction is through factories that take bytes, so nobody encodes by hand:

```java
Block.Image.of("image/png", bytes)               // (Q-4)
Block.Document.of("q3-report", "application/pdf", bytes)
image.bytes()                                    // decodes; a fresh array every call
```

The canonical constructor checks that `data` is non-empty and is valid base64. Decoding on
construction costs one pass over the bytes; a block that cannot be decoded would otherwise fail in
an adapter, mid-turn, where the only move is to fail the turn.

### 3.3 What the block checks, and what it leaves to the provider

The block checks shape, never support:

- `mediaType` is a well-formed `type/subtype` with no parameters. `Image` requires the `image/`
  type; `Document` refuses it (a PNG is an image, whatever it was called).
- `name` (on `Document`) is non-blank and at most 200 characters. It is the document's name as the
  application gives it: `"q3-report"`, `"invoice 2026-11.pdf"`. Each adapter makes it legal for
  its own wire (§5); the block does not impose Bedrock's character rules on everyone.
- `data` is non-empty, valid base64.

Whether a media type is *supported* is a fact about a provider, and changes when the vendor ships.
It is checked by the provider (§4), not baked into the grammar. `image/heic` is a legal `Image`; it
is refused at the door by every provider except Gemini.

### 3.4 Positions

Legal in `InputContent` and `ToolResultContent`. Not legal in:

- **`AnswerContent` or `ActionRequestContent`.** No adapter here asks a model to produce images.
  When one does, the record grows a position and the fold's switches say what it means.
- **`AmbientContent`, `MemoryContent`, `StateContent`.** These are assembled afresh for every call
  and never stored. Media there is plausible (a standing reference diagram) but nothing needs it
  yet, and every one would be re-sent on every call. Left for a request that has a use for it.
  **(Q-5)**

### 3.5 Only inline bytes, for now

A source that is a URL or a provider file id is deliberately not offered:

- **History outlives the source.** A transcript is re-sent on every later turn, for the life of
  the agent. A URL can change or vanish; a Gemini file is gone in 48 hours; an Anthropic file can
  be deleted. A turn that was answerable becomes unsendable, and the agent is wedged, which is the
  failure `Block.Text`'s empty-string rule exists to prevent.
- **History outlives a provider choice.** `Block.Provider` already answers "what does one vendor's
  id mean to another": nothing, so it is dropped. Media cannot be dropped (§6), so a vendor-scoped
  id in a block is a promise the next vendor cannot keep.
- **A URL hands the fetch to the vendor.** What it fetched is not in the transcript, so the audit
  cannot say what the model was shown, which `2026-09-24` §7.2 names as the audit-relevant fact.

Uploading to a vendor's Files API to avoid re-sending large bytes is a real optimisation, and it
belongs inside an adapter as a cache from content hash to file id, not in the grammar. No block
changes when that lands.

## 4. Refusing at the door

### 4.1 The provider says what it can carry

`InferenceProvider` gains two abstract methods, beside `validate(InferenceOptions)`: **(Q-6)**

```java
/** Refuses input content this provider cannot carry. */
void validateInput(List<? extends Block.InputContent> content);

/** Refuses tool-result content this provider cannot carry in a tool result. */
void validateResult(List<? extends Block.ToolResultContent> content);
```

Each throws `IllegalArgumentException` naming the kind, the media type and the vendor, and never
the content: "anthropic cannot carry a document of type text/csv". Two methods, because the two
slots differ on real wires: OpenAI Chat carries an image in input and not in a tool result.

**No default.** Nessy is pre-1.0, so the SPI breaks rather than guesses: every provider —
the five shipped adapters, the engine's test providers, and any extender's — states what its wire
carries, and a provider that has not thought about media does not compile. (Ruled by James,
2026-12-08.) A default either way would be wrong for someone: accepting lets a provider drop media
silently, and refusing hides a decision its author never made. The changelog entry names both
methods under breaking changes.

Per-item size ceilings from §2 are checked here too. Per-request ceilings are not checkable at the
door, because a request includes history; §6.2 covers what happens there.

### 4.2 Where the engine asks

- **Direct door, `ask`.** After `renderer.render(input)`, before the lock. A refused input throws
  to the caller and writes nothing — no payload, no event, no turn.
- **Queued door, `tell`.** The renderer is pure, so `tell` renders once to validate and throws
  before the arrival is written to the backlog. The fold renders again when the turn starts, as it
  does today. A provider can still change between `tell` and the fold (a redeploy onto another
  model); that is the replay case, §6.
- **Tool results.** Before a `Succeeded` outcome is recorded, the engine asks `validateResult`.
  On a refusal the call is still recorded as `Succeeded`: the tool ran, and may have changed the
  world, so `Failed` — which "means no tool output exists" (`2026-08-29-tool-outcome-and-deferral-design.md`
  §1) — would be a lie. Each refused block is replaced by the placeholder (§6.2) before the
  outcome is stored; the text blocks beside it are kept. What is stored is what the model is shown,
  so the audit stays true. A tool's own result is not the application's to refuse, so this is the
  one place a refusal becomes data rather than an exception.

A block accepted at the door can still meet a request that cannot carry it — a later model, a
growing history, a model narrower than its vendor's wire. §6.2 covers each; in every case the answer
is the placeholder, never a failed turn.

## 5. Adapters

| Adapter | `Image` | `Document` | In a tool result |
|---|---|---|---|
| Anthropic | `ImageBlockParam` + `Base64ImageSource`; jpeg png gif webp | `application/pdf` → `DocumentBlockParam` + `Base64PdfSource`; `text/plain` → `PlainTextSource` (decoded); `title` = `name` | both, as `ToolResultBlockParam.Content.Block` image/document |
| OpenAI Responses | `ResponseInputImage`, data URL | `ResponseInputFile`, `file_data` data URL, `filename` = `name` | `ResponseFunctionCallOutputItem` list (`ResponseInputImageContent`, `ResponseInputFileContent`) |
| OpenAI Chat | `ChatCompletionContentPartImage`, data URL | `application/pdf` only, `ChatCompletionContentPart.File` | **refused** (Q-7) |
| Gemini | `Part` with `inlineData` `Blob` | `Part` with `inlineData` `Blob` | `FunctionResponsePart` with `FunctionResponseBlob`, `displayName` = `name` |
| Bedrock | `ImageBlock`, `format` from media type, raw bytes | `DocumentBlock`, `format` from media type, raw bytes, name sanitized | `ToolResultContentBlock` image/document |

Notes that bind the implementation:

- **The mapping replaces each adapter's text-only result path.** Every `answering` method stops
  calling `text(blocks)` for a `Succeeded` outcome and maps the list, block by block, in order.
  Every `switch (block)` in an adapter gains two arms, which the compiler will insist on.
- **Bedrock's document name** is derived from `name` deterministically: characters outside
  `[A-Za-z0-9 \-()\[\]]` become `-`, runs of spaces collapse, cut to 200, and an empty result
  becomes `document`. Deterministic, because the same block must map to the same bytes on every
  re-send (prompt caching keys on it).
- **Bedrock wants a text block beside a document** in the same message. When an input holds a
  document and no text, the adapter adds none and the request fails; validation refuses it
  instead, naming the rule.
- **Gemini's tool-result parts need Gemini 3**, and only some Bedrock models (Claude, Nova) take
  tool-result images. These are model limits, narrower than the wire. Left to the vendor's 400,
  they wedge the agent (§6.2 case 4), so the adapter has to know them. **(Q-11)**
- **The Anthropic mapping is written against anthropic-java 3.18.0**, where `MessageParam` became a
  per-role union (branch `deps/anthropic-java-3`). The repo is on 2.68.0 today. This work lands
  after that upgrade, not beside it.
- **The OpenAI and Gemini mappings** use the type names in the table, which were read from SDK
  `main`. Their upgrades are in flight in their own sessions; implementation checks the names
  against whatever version lands first.

## 6. Storage and replay

### 6.1 Where the bytes live

In the block, in the payload that holds the block's list, exactly as text does. An input, an
answer and a tool result are each one `Payloads.put` of their block list; the row's `content` is
`BYTEA` and goes through the storage transform. `ContentColumnsTest`'s invariant holds with no
change: no new column, and the only column the bytes reach is already `nessy_payload.content`.

The cost, stated so it is chosen rather than discovered:

- **Base64 inside JSON is a third bigger than the bytes**, and a compressing transform wins little
  of it back from a PNG or a PDF, which are already compressed.
- **Every window rebuild reads the rows back**, so a 5 MB PDF in the third turn is read and sent on
  every turn after it, until newer media push it out of the request budget (§6.2 case 1) or a
  chapter summarises it away.
- **Deduplication is per list, not per image.** The same screenshot in two inputs is two rows.

What the claim check already gives: events carry a `PayloadRef` and a short line, never the
content, so the event, effect and backlog rows stay small however large the media. A story lists
events without resolving payloads; `StoryContent.turn(TurnId)` resolves one turn's payloads on
demand, and a reader asking for a turn holding an image wants the image.

The alternative — hoist each media block's bytes into its own payload row and store the block with
a reference — dedups per image and keeps event-adjacent rows small, but it gives the block two
shapes (bytes in the API, a reference in storage) and a codec that rewrites blocks on the way in
and out. Not worth it until a measurement says so. **(Q-8)**

### 6.2 Replay

**The rule.** Stored history is re-sent on every turn, so a request the vendor refuses because of
stored media is refused again on every later turn: the agent is wedged. Nessy therefore never lets
stored media fail a request. Whatever an adapter cannot send, it replaces with **the placeholder**:
a `Text` in the same position saying what was left out and why —
`[document "q3-report" (application/pdf) omitted: this model cannot read it]`. The model is told,
not deceived; nothing is silently dropped. **(Q-9)**

Four cases reach it:

1. **Accumulated size.** Each block passed the per-item ceiling at the door, but together they
   exceed the vendor's per-request ceiling (§2: Anthropic 600 images and 128 MB; OpenAI 50 MB of
   files; Gemini 20 MB inline; Bedrock 20 images and 5 documents). Waiting for a chapter is no
   answer: every turn in between fails, and a chapter may never close. Instead the adapter walks the
   history newest first, keeps media while they fit the budget, and sends each older one as the
   placeholder (`… omitted: older than this model's request limit`). The newest media are the ones
   a conversation is most likely about. The cut is a pure function of the history, so the same
   history maps to the same request; it does move as new media arrive, which costs the prompt
   cache a prefix when it does.
2. **A provider switch.** An agent's history holds a PDF; the harness is redeployed onto a provider
   that cannot carry PDFs. The adapter sends the placeholder.
3. **The queued gap** (§4.2): an arrival accepted by `tell` under one provider, folded under
   another. Same as case 2.
4. **A model narrower than its wire** (§5): an image in a tool result, sent to a Gemini 2 model or
   a Bedrock model without tool-result images. The wire carries it, the model does not. How the
   adapter learns this is **Q-11**; once it knows, the answer is the placeholder.

`Block.Provider` blocks are dropped on a switch, silently, because they carry nothing the model
said. Media is something the model was *shown*, so its absence has to be said.

**This is not what stateless SDKs do, and the difference is why.** Vercel's AI SDK throws
`UnsupportedFunctionalityError` while converting a part its provider cannot carry. That is right
there: the caller owns the message array and can edit the part out and retry. Nessy owns the
history and re-sends it on every turn, so a refusal at replay fails every later turn too, and the
only way out would be an operator tool for editing an agent's stored history — a concept nobody
has asked for. The placeholder keeps the agent running and the model told.

### 6.3 Text renderings

The places that render blocks to a line of text gain an arm each:

- `ToolConfig.resultText()` skips non-text blocks today, and keeps doing so; a result that is only
  an image records an empty line, as its javadoc already allows.
- `Transcripts` (chapter summaries) renders media as `[image (image/png)]` and
  `[document "q3-report" (application/pdf)]`. A summary describes that something was shown; it
  does not try to describe what.
- The `chat-web` and `watchman` controllers render the same placeholders.

## 7. Tools

A tool returns media by returning the block:

```java
return ToolResult.ok(List.of(
    new Block.Text("Here is the dashboard as of 14:02."),
    Block.Image.of("image/png", screenshot)));
```

No new API: `ToolResult.ok(List<ToolResultContent>)` already takes it once `Image` is a
`ToolResultContent`.

**MCP tools map content item by item** instead of joining into one text:

| MCP content | Block |
|---|---|
| `text` | `Text` |
| `image` | `Image(mimeType, data)` — the base64 passes through |
| `resource` with `blob` | `Document(name from the URI's last segment, mimeType, blob)`, or `Image` when the MIME type is `image/*` |
| `resource` with `text` | `Text` |
| `resource_link` | `Text` naming the URI — Nessy does not fetch it, for §3.5's reasons |
| `audio` | `Text` saying audio was returned and not carried — no audio kind yet |

The "v1 degrades honestly" paragraph in `nessy-tool-mcp/README.md` is replaced.

## 8. Input

Nothing new at the door. An application whose input carries media writes a renderer that returns
it:

```java
record Upload(String text, String name, String mediaType, byte[] bytes) {}

.inputRenderer(upload -> List.of(
    new Block.Text(upload.text()),
    upload.mediaType().startsWith("image/")
        ? Block.Image.of(upload.mediaType(), upload.bytes())
        : Block.Document.of(upload.name(), upload.mediaType(), upload.bytes())))
```

The queued door stores the application's own `I` in the backlog through the value codec, so an
input type holding bytes is stored as the application's codec writes it — Jackson writes a
`byte[]` as base64. Nothing in Nessy changes for that.

`chat-web` gains an upload, to prove the path end to end with a real browser. **(Q-10)**

## 9. Tests

Prose names, no mocking library, as the house rules require.

- **`Block`**: each kind's construction rules — media type shape, the `image/` split, blank and
  long names, empty and malformed base64 — and `bytes()` round-tripping `of(…)`. Records compare
  by value. Golden JSON for both kinds pins the discriminators and field names.
- **Payload round trip**: a list holding text, an image and a document survives
  `JdbcPayloads` and `InMemoryPayloads` byte-identical, through an encrypting transform; the
  reference is stable across two puts. `ContentColumnsTest` runs unchanged and passes.
- **Each adapter**, against its existing request-mapping test style:
  - an input with text, an image and a PDF maps to the wire's blocks in order;
  - a tool result with text and an image maps to the wire's tool-result content;
  - `validateInput` and `validateResult` accept what the table in §5 says and refuse the rest,
    each refusal naming kind, media type and vendor;
  - per-item ceilings refuse one byte over;
  - Bedrock's name sanitizer on dots, runs of spaces, an all-illegal name and a 300-character one;
  - a stored image replayed to a provider that refuses it maps to the placeholder text;
  - a history over the request budget keeps the newest media and sends the older ones as
    placeholders, and the same history maps to the same request twice;
  - a tool-result image sent to a model the adapter knows cannot read one maps to the placeholder.
- **Engine**, with a scripted provider that refuses images:
  - `ask` with an image throws, and nothing is written;
  - `tell` with an image throws, and the backlog is empty;
  - a tool returning text and an image records `Succeeded` with the text kept and the image
    replaced by the placeholder, and the next inference sees exactly that.
- **MCP**: each content type in §7's table maps as stated, against an in-process MCP server.
- **Live** (tagged, excluded by default): one image and one PDF, in input and in a tool result,
  per vendor, asking a question only the content can answer.

## 10. Questions for James

Each is a new public name or a design choice the rule says needs a yes. Rulings from James,
2026-12-08, are recorded beside each.

- **Q-1. Two new kinds, `Block.Image` and `Block.Document`.** Two kinds rather than one `Media`;
  `Document` rather than `File` (§3.1). Discriminators `image` and `document`. **Approved.**
- **Q-2. `data` holds base64 text**, not a `byte[]` (§3.2). **Approved, named `data`** ("more
  succinct").
- **Q-3. `Document.name` is required.** Bedrock and OpenAI both need one; Anthropic and Gemini can
  use it. Each adapter sanitises it for its wire. **Approved.**
- **Q-4. The factories `Image.of(mediaType, bytes)`, `Document.of(name, mediaType, bytes)` and
  the accessor `bytes()`.** **Approved.**
- **Q-5. Positions: input and tool result only.** Not ambient, memory, state, or answers (§3.4).
  **Approved.**
- **Q-6. `InferenceProvider.validateInput` and `validateResult`.** **Approved, without a default
  implementation** — pre-1.0, every provider implements them (§4.1).
- **Q-7. OpenAI Chat refuses media in tool results**, rather than hoisting it into a following user
  message. **Approved.**
- **Q-8. Bytes stay inline in the payload row** (§6.1), not hoisted into rows of their own.
  **Approved** — the claim check already keeps the bytes out of every event row, which is
  sufficient.
- **Q-9. A provider switch sends a stated placeholder** for media it cannot carry (§6.2), rather
  than failing the turn. **Approved: the placeholder.** Not borrowed practice — see §6.2.
- **Q-10. A `chat-web` upload** as the end-to-end example. **Approved.**
- **Q-11. How an adapter learns a model's limits when they are narrower than its wire** (§5,
  §6.2 case 4). **Open.** Two ways:
  - **A per-model table in the adapter** — "Gemini before 3: no tool-result media", "Bedrock: tool-
    result images on Claude and Nova only". Checked at the door like everything else, and
    deterministic. It must be kept current, and a model it does not list is trusted to its wire.
  - **React to the vendor's refusal**: when a request carrying media is refused, retry it with the
    media as placeholders. Covers models nobody listed, but it means reading vendor error text to
    tell "media refused" from every other 400, which is fragile and differs per vendor.

  Recommendation: the table. The known gaps are few and documented, and a wrong guess there fails
  loudly at the door instead of wedging an agent.

Revised 2026-12-08 after review of what still wedges an agent: a refused tool result is
`Succeeded` with placeholders rather than `Failed` (§4.2); accumulated size is handled by keeping
the newest media within the request budget rather than by waiting for a chapter (§6.2 case 1); and
Q-11 is added.

Deferred, with reasons in the text: URL and provider-file sources (§3.5), an adapter-side Files API
cache, audio and video, model-generated images.
