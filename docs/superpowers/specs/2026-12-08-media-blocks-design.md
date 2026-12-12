# Media blocks: images, documents and other bytes in the block grammar

**Status: DESIGN.** Decisions ruled by James, 2026-12-08 to 2026-12-12, are recorded in §9. The
spec as a whole awaits approval.

Date: 2026-12-08, simplified 2026-12-12. Amends `Block` (the sealed content grammar in
`nessy-api`). Cites `2026-08-28-actor-composition-design.md` §9 item 4 ("dropping an image silently
would be the wrong answer"), `2026-09-24-inline-inference-and-the-turn-executor-design.md` §7.2
(`record Screenshot(byte[] png)` needs an image block), and `2026-09-29-openai-responses-design.md`
§8 ("when it grows one, `OpenAiRequests` is where it lands").

Drafted on Opus 5.5 and reviewed on Fable.

---

## 1. The gap

`Block` has four kinds: `Text`, `Commentary`, `Provider` and `ToolCall`. Content is text. An agent
cannot be shown a screenshot, a PDF or a chart, and a tool cannot hand one back.

It used to be possible. The pre-transplant grammar had `ImageBlock(String mediaType, String
base64Data)`, and the transplant of the nessyng engine dropped it.

Where the hole shows today:

- **No input can carry media.** `InputRenderer<I>` already returns `List<Block.InputContent>`, and
  its javadoc says that is "what lets an input carry more than text later without a second door
  being cut for it". The door exists; the grammar has nothing to put through it.
- **MCP tools send media as text.** `McpTool.toToolResult` writes an image or an embedded resource
  as the JSON of the content object, base64 included, into one `Block.Text`. The model receives
  hundreds of kilobytes of letters instead of a picture.
- **Every adapter flattens to text**: tool results in all four, and user input in both OpenAI
  projections (`OpenAiRendering.text`).

## 2. The design in one paragraph

One new block, `Block.Media`: bytes, their media type, and an optional name. Legal in input and in
tool results. Stored inline, like text. Each adapter sends it as its vendor's image or document
block, chosen by media type, and sends a short text note in its place for anything its wire cannot
carry. MCP tools map their images and binary resources to it. Nothing else changes: no new SPI
method, no new check at the doors, no change to how tool results are recorded.

## 3. What the vendors carry

Read from vendor documentation and SDK source in December 2026; corrected after the Fable review.

| | Anthropic | OpenAI Responses | OpenAI Chat | Gemini | Bedrock Converse |
|---|---|---|---|---|---|
| Image in input | yes | yes | yes | yes | yes |
| Image types | jpeg png gif webp | jpeg png webp gif (non-animated) | same | jpeg png webp heic heif | jpeg png gif webp |
| PDF in input | yes | yes | yes | yes | yes |
| Other documents | `text/plain` | txt md json html xml csv xlsx docx pptx … | no | txt md html xml docx xlsx pptx … | txt md csv html doc docx xls xlsx |
| Image in a tool result | yes | yes | **no** (tool messages are text) | Gemini 3+ | Claude and Nova models only |
| PDF in a tool result | yes | yes | **no** | Gemini 3+ | per model |
| Name | optional `title` | `filename` with `file_data` | `filename` | optional | document `name` required; alphanumerics, single spaces, `-()[]`, no dots |
| Per-item ceiling | image 10 MB base64-encoded (5 MB on Bedrock and Vertex) | file 50 MB | file 50 MB | file 50 MB | image 3.75 MB, document 4.5 MB |

Images and documents are separate blocks on four of the five wires, and which one to use is decided
entirely by the media type: `image/*` is an image, anything else is a document. So the split lives
in the adapters, as one line each, and the block does not carry it.

## 4. `Block.Media`

```java
/** Bytes for the model to look at or read: an image, a PDF, a spreadsheet. */
record Media(String mediaType, String data, Optional<String> name)
    implements InputContent, ToolResultContent { … }

Block.Media.of("image/png", bytes)
Block.Media.of("application/pdf", bytes, "q3-report")
media.bytes()      // decodes; a fresh array every call
```

Jackson discriminator `media`. It is a compatibility surface from the day it ships, because stored
transcripts name it.

- **`data` is base64 text** (RFC 4648, standard alphabet, padded), not a `byte[]`. A `byte[]`
  component would make the record not a value: arrays compare by identity, and a caller holding the
  array could change a stored block afterwards. The factories take bytes, so nobody encodes by hand.
- **`mediaType`** must be a well-formed `type/subtype` with no parameters. Whether a provider can
  read that type is the adapter's business (§5), not the block's.
- **`name`** is optional, non-blank when present, at most 200 characters. Wires that need one (OpenAI
  and Bedrock documents) use a fixed default when it is absent.
- **`data`** must be non-empty, valid base64, and at most 75 MB of encoded text, below Jackson 3's
  default limit of 100 million characters for one string, so every stored block can be read back.
  The check does not allocate the decoded bytes.
- **`toString()`** prints the media type, the name and the size, never `data`, so a block in a log
  line or an assertion message is one line, not megabytes.

**Positions: input and tool result.** Not answers or action requests (no adapter asks a model for
images), and not ambient, memory or state, which are rebuilt and re-sent on every call.

**Inline bytes only.** No URL or vendor file id. A transcript is re-sent for the life of the agent,
and a URL can vanish, a Gemini file expires in 48 hours, and one vendor's file id means nothing to
another. Uploading to a vendor's Files API to avoid re-sending large bytes can come later inside an
adapter, as a cache from content hash to file id, without changing the block.

## 5. Adapters

Each adapter maps `Media` in input and in tool results, in order, beside the text blocks:

| Adapter | `image/*` | anything else |
|---|---|---|
| Anthropic | `ImageBlockParam`, `Base64ImageSource` | `application/pdf`: `DocumentBlockParam`, `Base64PdfSource`; `text/plain`: `PlainTextSource`; `title` = name |
| OpenAI Responses | `input_image`, data URL | `input_file`, `file_data` data URL, `filename` = name or `document` |
| OpenAI Chat | image content part, data URL | `application/pdf`: file content part; else the note |
| Gemini | `Part` with `inlineData` | `Part` with `inlineData` |
| Bedrock | `ImageBlock`, `format` from the media type | `DocumentBlock`, `format` from the media type, name sanitized |

In a tool result: Anthropic, OpenAI Responses, Gemini and Bedrock use their tool-result forms
(`ToolResultBlockParam` content blocks, `function_call_output` items, `FunctionResponsePart`,
`ToolResultContentBlock`). OpenAI Chat cannot carry media in a tool message, so it sends the note.

### 5.1 The note

**Anything an adapter cannot send, it replaces with a text note in the same position:**
`[image/heic omitted: this model cannot read it]`. That covers:

- a media type the wire does not take (HEIC on Anthropic, a spreadsheet on OpenAI Chat);
- a position the wire does not take (any media in an OpenAI Chat tool result);
- a block over the vendor's per-item ceiling in §3 (`[application/pdf omitted: larger than this
  model accepts]`);
- a provider switch: an agent's history holds a PDF and the harness now runs on a provider that
  cannot read one.

The note names the media type and the reason, never the `name`, which a tool controls. It is not
silent: the model is told something was there.

This is the adapters' existing habit, made audible. They already drop `Block.Provider` blocks they
do not own, without a word, because those carry nothing the model was shown. Media is something
the model was shown, so its absence is said.

### 5.2 What this deliberately does not do

A vendor can still refuse a request that carries media: a model narrower than its vendor's wire
(Gemini 2 and tool-result images), too many images in one request, a corrupt or encrypted PDF.
Because history is re-sent, that refusal repeats on every later turn. **That is the same as text
today:** a conversation that outgrows a model's context window fails every turn too. Media gets the
same treatment as text, no stronger promise. If it bites in practice, the fix belongs to oversized
history in general, not to media.

### 5.3 Details that bind the implementation

- **Every text-only helper stops being the path for these positions.** Each adapter's `answering`
  maps a `Succeeded` result block by block, and both OpenAI projections build user input as content
  parts instead of one string. A `text()` helper keeps serving only positions that cannot hold
  media; adding an empty arm to one would compile and drop media silently.
- **Anthropic cache markers.** `carrying()` in `AnthropicRequests` marks text, tool-use and
  tool-result blocks; it gains image and document arms, so a message ending in media is still
  marked.
- **Bedrock's document name** comes from `name` deterministically: characters outside
  `[A-Za-z0-9 \-()\[\]]` become `-`, runs of spaces collapse, cut to 200, and an empty result or no
  name at all becomes `document`. Deterministic, because the same block must map to the same request
  on every re-send. A Bedrock message holding a document also gets a text block if it has none,
  because Bedrock requires one.
- **SDK versions.** Anthropic is written against anthropic-java 3.18.0 (#106), OpenAI against
  openai-java 5.0.0 (#107) and Gemini against google-genai 2.8.0 (#105). This lands after those.

## 6. Tools

A tool returns media by returning the block:

```java
return ToolResult.ok(List.of(
    new Block.Text("Here is the dashboard as of 14:02."),
    Block.Media.of("image/png", screenshot)));
```

No new API: `ToolResult.ok(List<ToolResultContent>)` takes it once `Media` is a
`ToolResultContent`. A result is recorded exactly as today. `ToolConfig.resultText()` skips
non-text blocks, as it already does.

**MCP tools map content item by item** instead of joining it into one text:

| MCP content | Block |
|---|---|
| `text` | `Text`; an empty one is skipped |
| `image` | `Media(mimeType, data)`; the base64 passes through |
| `audio` | `Media(mimeType, data)`; adapters that cannot carry audio send the note |
| `resource` with `blob` | `Media(mimeType, blob, name from the URI's last segment)` |
| `resource` with `text` | `Text` |
| `resource_link` | `Text` naming the URI; Nessy does not fetch it |

An item with no media type, a malformed one, or a name the block refuses maps to a `Text` saying
what was returned, so a tool that already ran never fails on our mapping. When `isError` is set,
only the text items make the failure message, so base64 never reaches an event row. The "v1
degrades honestly" paragraph in `nessy-tool-mcp/README.md` is replaced.

## 7. Storage, input and summaries

- **Storage.** In the block, in the payload row that holds its list, like text. Events carry only
  the `PayloadRef`, so event, effect and backlog rows never hold the bytes. `nessy_payload.content`
  is already `BYTEA`, so `ContentColumnsTest` holds unchanged. Base64 inside JSON is about a third
  bigger than the bytes, and identical media in two different inputs is stored twice; neither is
  worth a second stored shape. (Ruled, Q-8.)
- **Input.** Nothing new at the door. An application whose input carries media writes a renderer
  that returns `Media` blocks. The queued door keeps the application's own `I` in the backlog until
  the turn starts, so an input type holding bytes puts those bytes in the backlog row and has them
  rendered and written under the agent's lock; that is the application's choice of input type.
- **Summaries.** `Transcripts` renders `Media` as `[image/png]` or `[application/pdf "name"]`. Once a
  chapter closes over a turn, the model sees only that line.
- **`chat-web`** gains an upload, to prove the path end to end in a browser. (Ruled, Q-10.)

## 8. Tests

Prose names, no mocking library.

- **`Block.Media`**: construction rules (media-type shape, blank and long names, empty, malformed
  and oversize base64), `bytes()` round-tripping `of(…)`, value equality, `toString()` without
  `data`, and golden JSON pinning the discriminator and field names.
- **Payload round trip**: text, an image and a PDF survive `JdbcPayloads` and `InMemoryPayloads`
  byte-identical through an encrypting transform; `ContentColumnsTest` passes unchanged.
- **Each adapter**, in its existing request-mapping test style:
  - input with text, an image and a PDF maps to the wire's blocks in order;
  - a tool result with text and an image maps to the wire's tool-result content;
  - each note case in §5.1 maps to the note, one byte over a ceiling included;
  - OpenAI Chat: media in a tool result is the note;
  - Bedrock: the name sanitizer, and the text block added beside a document;
  - Anthropic: a user message ending in media carries the cache marker.
- **MCP**: each row of §6's table, the malformed cases, and `isError` with media, against an
  in-process MCP server.
- **Live** (tagged, excluded by default): an image and a PDF, in input and in a tool result, per
  vendor, asking a question only the content can answer.

## 9. Decisions

- **One block, `Block.Media`**, with `mediaType`, `data` and an optional `name`; discriminator
  `media`. Approved by James, 2026-12-12, replacing the earlier `Image`/`Document` pair: the split is
  one line in each adapter, and one block matches how MCP and Gemini carry bytes.
- **`data` holds base64 text.** Approved (Q-2).
- **Factories `of(...)` and the accessor `bytes()`.** Approved (Q-4).
- **Legal in input and tool results only.** Approved (Q-5).
- **OpenAI Chat sends the note for media in a tool result**, rather than moving it into a following
  user message. Approved (Q-7).
- **Bytes inline in the payload row.** Approved (Q-8).
- **A text note for anything an adapter cannot send.** Approved (Q-9), and widened in the
  simplification to cover media types, positions and per-item ceilings.
- **A `chat-web` upload.** Approved (Q-10).
- **No provider validation SPI** (`validateInput`/`validateResult`), no per-model tables, no
  request-size budgets, no retries. Dropped in the 2026-12-12 simplification (§5.2): media is held
  to the same promise as text.

Deferred: URL and vendor file-id sources, an adapter-side Files API cache, model-generated media,
media in ambient, memory and state.
