# Media Blocks, Phase 1 — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add `Block.Media` and carry it end to end through Anthropic, Bedrock, MCP and the
chat-web example. OpenAI and Gemini send the note in this phase.

**Architecture:** One new record in the sealed `Block` grammar, legal in input and tool results,
stored inline in the existing payload rows. Each adapter maps it to its vendor's image or document
block by media type, or sends a fixed text note in its place. Phase 2 (a separate plan, after
jwcarman/nessy#105 and jwcarman/nessy#107 merge) gives OpenAI and Gemini real mappings.

**Tech Stack:** Java 25, Jackson 3, anthropic-java 3.18.0, AWS SDK v2 `bedrockruntime` 2.60.0,
MCP Java SDK 2.2.0, Spring Boot, JUnit 5 + AssertJ.

**Spec:** `docs/superpowers/specs/2026-12-08-media-blocks-design.md` (approved 2026-12-12).

## Global Constraints

- Branch from `origin/main` (which already has anthropic-java 3.18.0): `feat/media-blocks`.
- `Block.Media` is the only new public type. Any other public name a task seems to need is a
  question for James, not a decision (CLAUDE.md, "Design authority"). Helpers are private.
- The note's exact text: `[<mediaType> omitted: this model cannot read it]` and, for a block over a
  vendor's per-item ceiling, `[<mediaType> omitted: larger than this model accepts]`. It never
  contains `name`.
- Summary and transcript rendering: `[<mediaType>]`, or `[<mediaType> "<name>"]` when named.
- Exhaustive switches over `Block` get an explicit `Media` arm, never `default`.
- Tests: prose `snake_case` method names in `@Nested` classes, no mocking library, one throwing
  call per `assertThatThrownBy` lambda, emptiness asserted before all/none-match predicates.
- Coverage: every changed line and branch covered (aim 100%, not the 80% Sonar gate).
- Iterate with `./mvnw -q -pl :<artifactId> -am test`; run `./mvnw spotless:apply license:format`
  before each commit; `./mvnw -q clean verify` once per task before its last commit; tasks touching
  payload storage also run `./mvnw -q clean verify -Dnessy.excludedGroups=live`.
- Commits end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- Model policy: implementer and task-reviewer on Sonnet; Task 1's review on Opus (it changes the
  sealed grammar); final whole-branch review on Opus.

## Review Focus

1. **A media type in capitals** (`image/PNG`, from a browser or an MCP server): a reasonable person
   expects it to work. `Media` lowercases it at construction; Task 1 pins it.
2. **A media type with parameters** (`text/plain; charset=utf-8`, common from MCP servers): `Media`
   refuses it, so the MCP mapping must turn it into a text note rather than fail a tool that ran.
   Task 4 pins it.
3. **Base64 with line breaks** (MIME-style, from some servers): `Media` refuses it; MCP maps it to a
   note. Task 4 pins it.
4. **A message that is only a document** on Bedrock: the adapter adds the text block Bedrock
   requires. Task 3 pins it.
5. **An upload too large for `Media`, or a blank file name, from the chat-web page**: the endpoint
   answers 400 for the first and treats the second as no name, never 500. Task 5 pins both.

---

### Task 1: `Block.Media`, and every switch that must name it

**Files:**
- Modify: `nessy-api/src/main/java/org/jwcarman/nessy/api/block/Block.java`
- Test: `nessy-api/src/test/java/org/jwcarman/nessy/api/block/BlockTest.java`
- Modify (one `Media` arm each): `nessy-engine/.../chapter/Transcripts.java:141`,
  `nessy-inference/anthropic/.../AnthropicRequests.java` (`toParam`, `text`),
  `nessy-inference/bedrock/.../BedrockRequests.java` (`toContent`, `text`),
  `nessy-inference/gemini/.../GeminiRequests.java` (`content` ~:381, `text` ~:444),
  `nessy-inference/openai/.../OpenAiRendering.java` (`readable` ~:170),
  `nessy-examples/chat-web/.../ChatController.java:267`,
  `nessy-examples/watchman/.../ApprovalsController.java:176`
- Test: `nessy-engine/src/test/java/org/jwcarman/nessy/engine/chapter/TranscriptsTest.java`, each
  adapter's `*RequestsTest`, the in-memory and JDBC payload tests

**Interfaces:**
- Produces:
  ```java
  record Media(String mediaType, String data, Optional<String> name)
      implements InputContent, ToolResultContent
  static Media of(String mediaType, byte[] bytes)
  static Media of(String mediaType, byte[] bytes, String name)
  byte[] bytes()            // Base64.getDecoder().decode(data); fresh array each call
  String toString()         // never contains data
  ```
  Jackson discriminator `media`, registered in `@JsonSubTypes`.

- [ ] **Step 1: Write the failing tests** in `BlockTest`, nested class `Media`:
  - `of_round_trips_bytes` — `Media.of("image/png", new byte[]{1,2,3}).bytes()` equals `{1,2,3}`.
  - `data_is_standard_padded_base64` — `of("image/png", new byte[]{1,2,3,4}).data()` is `"AQIDBA=="`.
  - `two_medias_with_the_same_content_are_equal` — equal and same `hashCode`.
  - `bytes_returns_a_fresh_array` — mutating one result leaves the next `bytes()` unchanged.
  - `the_media_type_is_lowercased` — `of("image/PNG", …).mediaType()` is `"image/png"`.
  - `a_media_type_must_be_type_slash_subtype` — each of `"png"`, `"image/"`, `"/png"`,
    `"text/plain; charset=utf-8"`, `" image/png"` throws `IllegalArgumentException` naming
    `mediaType`.
  - `data_must_be_non_empty_valid_padded_base64` — `""`, `"AQI"` (length not a multiple of 4),
    `"AQ=D"`, `"AQ\nID"`, `"AQ-_"` (URL alphabet) each throw naming `data`.
  - `data_over_75_million_characters_is_refused` — a string of `75_000_004` `'A'`s throws naming
    `data`; one of `75_000_000` is accepted.
  - `a_name_when_present_is_non_blank_and_at_most_200_characters` — `Optional.of(" ")` and a
    201-character name throw naming `name`; 200 characters is accepted; `Optional.empty()` is fine.
  - `to_string_never_prints_the_data` — for `of("application/pdf", new byte[2048], "q3-report")`,
    `toString()` is exactly `Media[application/pdf "q3-report", 2048 bytes]`; unnamed,
    `Media[image/png, 3 bytes]`.
  - `media_is_stored_under_its_own_discriminator` — encoding `of("image/png", {1,2,3}, "x")` with
    the test's codec yields JSON containing `"type":"media"`, `"mediaType":"image/png"`,
    `"data":"AQID"` and `"name":"x"`, and decodes back equal; an unnamed one decodes back with
    `name()` empty.

- [ ] **Step 2: Run to verify they fail**

Run: `./mvnw -q -pl :nessy-api test -Dtest=BlockTest`
Expected: compilation failure, `Media` not found.

- [ ] **Step 3: Implement `Block.Media` in `Block.java`**, after `Commentary`, with a javadoc in the
  file's voice (why one kind not two, why base64 text not `byte[]`, why inline only — spec §4).
  Canonical constructor: null checks; lowercase `mediaType` with `Locale.ROOT` and match
  `[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*`; check `data` by a single character loop
  (alphabet `A-Z a-z 0-9 + /`, at most two trailing `=`, length a positive multiple of 4, at most
  `75_000_000`) without decoding; check `name`. Size in `toString` is
  `data.length() / 4 * 3 - padding`.

- [ ] **Step 4: Run to verify they pass** — same command, expected PASS.

- [ ] **Step 5: Give every exhaustive switch its arm.** Build the reactor
  (`./mvnw -q clean verify -DskipTests` after `spotless:apply`) and fix each "the switch statement
  does not cover all possible input values" with:
  - `Transcripts`, `ChatController`, `ApprovalsController`: the summary rendering
    (`[image/png]`, `[application/pdf "q3-report"]`).
  - Each adapter's `text()` helper, `AnthropicRequests.toParam`, `BedrockRequests.toContent`,
    `GeminiRequests.content`, `OpenAiRendering.readable`: the note
    `[<mediaType> omitted: this model cannot read it]`, from one private helper per adapter.
    Tasks 2 and 3 replace this for Anthropic and Bedrock; Gemini and OpenAI keep it until phase 2.

- [ ] **Step 6: Tests for the arms**
  - `TranscriptsTest`: `a_media_block_is_summarised_as_its_media_type_and_name` — an input of
    `Text("look")` and `Media.of("application/pdf", {1}, "q3-report")` renders
    `look\n[application/pdf "q3-report"]`; unnamed renders `[image/png]`.
  - `GeminiRequestsTest` and the OpenAI chat and responses request tests:
    `media_is_sent_as_the_note_until_this_adapter_maps_it` — a user input holding
    `Media.of("image/png", {1})` produces text `[image/png omitted: this model cannot read it]`,
    and a tool result holding it produces the same text in the tool-result slot.
  - In-memory payload test and the JDBC payload test (`@Tag("container")`):
    `media_round_trips_byte_identical` — `put(List.of(Text, Media))` then `get` returns an equal
    list, through the encrypting transform the existing tests use; two puts give one reference.

- [ ] **Step 7: Verify** — `./mvnw -q clean verify -Dnessy.excludedGroups=live`, expected
  `BUILD SUCCESS`; `ContentColumnsTest` passes unchanged.

- [ ] **Step 8: Commit** — `feat: Block.Media carries images, documents and other bytes`.

---

### Task 2: Anthropic maps `Media`

**Files:**
- Modify: `nessy-inference/anthropic/src/main/java/org/jwcarman/nessy/inference/anthropic/AnthropicRequests.java`
- Test: `nessy-inference/anthropic/src/test/java/org/jwcarman/nessy/inference/anthropic/AnthropicRequestsTest.java`

**Interfaces:**
- Consumes: `Block.Media` (Task 1).
- Produces: nothing public. Private: `ContentBlockParam media(Block.Media)` for messages,
  `ToolResultBlockParam.Content.Block resultBlock(Block.ToolResultContent)` for results, and
  `result(CallId, List<ToolResultBlockParam.Content.Block>, boolean)` replacing the string form.

Mapping (spec §5):

| media type | sent as |
|---|---|
| `image/jpeg`, `image/png`, `image/gif`, `image/webp` | `ImageBlockParam` with `Base64ImageSource` (`data`, `MediaType.of(mediaType)`) |
| `application/pdf` | `DocumentBlockParam` with `Base64PdfSource(data)`, `title` = name when present |
| `text/plain` | `DocumentBlockParam` with `PlainTextSource` of the bytes decoded as UTF-8, `title` = name |
| anything else | text `[<mediaType> omitted: this model cannot read it]` |
| an image whose `data` is over `10_000_000` characters | text `[<mediaType> omitted: larger than this model accepts]` |

In a tool result the same blocks go through `ToolResultBlockParam.Content.Block.ofImage` /
`ofDocument` / `ofText`, in order. `Failed` and `Denied` keep their single text block.

- [ ] **Step 1: Write the failing tests** (nested class `Media`):
  - `an_input_with_text_an_image_and_a_pdf_is_sent_in_order` — user content is
    `[text, image(png, data), document(pdf, data, title "q3-report")]`.
  - `plain_text_is_sent_as_a_plain_text_document` — `of("text/plain", "hello".getBytes(UTF_8))`
    becomes a document whose source data is `hello`.
  - `a_media_type_this_wire_does_not_take_is_the_note` — `image/heic` and `text/csv`.
  - `an_image_over_the_ceiling_is_the_note` — `data` of `10_000_004` characters gives the
    "larger" note; `10_000_000` is an image.
  - `a_tool_result_carries_text_and_an_image` — `Succeeded(id, [Text("chart"), Media png])` maps
    to tool-result content `[text "chart", image]`, `isError` false.
  - `a_user_message_ending_in_media_carries_the_cache_marker` — the last block (image, and
    separately a document) has `cacheControl` set; no earlier block does.

- [ ] **Step 2: Run to verify they fail** — `./mvnw -q -pl :nessy-inference-anthropic -am test -Dtest=AnthropicRequestsTest`, expected FAIL (the note is sent today).

- [ ] **Step 3: Implement.** `toParam`'s `Media` arm calls `media(...)`; `answering`'s `Succeeded`
  arm maps each block with `resultBlock`; `carrying` gains `isImage()` and `isDocument()` arms with
  `toBuilder().cacheControl(marker)`. `text()` keeps its note arm (it now serves only positions
  that cannot hold media); confirm with `grep -n "text(" AnthropicRequests.java` that no media
  position still calls it.

- [ ] **Step 4: Run to verify they pass**, then `./mvnw -q clean verify`.

- [ ] **Step 5: Commit** — `feat: the Anthropic adapter sends images and documents`.

---

### Task 3: Bedrock maps `Media`

**Files:**
- Modify: `nessy-inference/bedrock/src/main/java/org/jwcarman/nessy/inference/bedrock/BedrockRequests.java`
- Test: `nessy-inference/bedrock/src/test/java/org/jwcarman/nessy/inference/bedrock/BedrockRequestsTest.java`

**Interfaces:**
- Consumes: `Block.Media` (Task 1).
- Produces: nothing public. Private `static String documentName(Optional<String> name)`,
  `Optional<ImageFormat> imageFormat(String)`, `Optional<DocumentFormat> documentFormat(String)`.

Mapping (spec §5), bytes via `SdkBytes.fromByteArray(media.bytes())`:

| media type | `ImageFormat` / `DocumentFormat` |
|---|---|
| `image/png`, `image/jpeg`, `image/gif`, `image/webp` | `PNG`, `JPEG`, `GIF`, `WEBP` |
| `application/pdf` | `PDF` |
| `text/csv` | `CSV` |
| `application/msword` | `DOC` |
| `application/vnd.openxmlformats-officedocument.wordprocessingml.document` | `DOCX` |
| `application/vnd.ms-excel` | `XLS` |
| `application/vnd.openxmlformats-officedocument.spreadsheetml.sheet` | `XLSX` |
| `text/html` | `HTML` |
| `text/plain` | `TXT` |
| `text/markdown` | `MD` |
| anything else | the note |

Ceilings on decoded bytes: image over `3_750_000`, document over `4_500_000` → the "larger" note.
Document name: replace each character outside `[A-Za-z0-9 \-()\[\]]` with `-`, collapse runs of
spaces to one, trim, cut to 200; empty or absent → `document`. A user message containing a
`DocumentBlock` and no text block gets `ContentBlock.fromText("[document attached]")` appended.
Tool results use `ToolResultContentBlock.fromImage` / `fromDocument` / `fromText`, in order.

- [ ] **Step 1: Write the failing tests** (nested class `Media`):
  - `an_input_with_text_an_image_and_a_pdf_is_sent_in_order` — formats `PNG` and `PDF`, bytes
    equal to the input's.
  - `each_document_media_type_maps_to_its_format` — parameterized over the table.
  - `a_media_type_this_wire_does_not_take_is_the_note` — `image/heic`, `application/zip`.
  - `over_the_ceiling_is_the_note` — image of `3_750_001` bytes and document of `4_500_001` bytes
    give the "larger" note; exactly at the ceiling they are sent.
  - `document_names_are_made_legal` — `"q3 report.pdf"` → `"q3 report-pdf"`;
    `"a   b"` → `"a b"`; `"..."` → `"---"`; absent → `"document"`;
    300 legal characters → first 200.
  - `a_message_that_is_only_a_document_gains_a_text_block` — content is
    `[document, text "[document attached]"]`; a message with text and a document gains nothing.
  - `a_tool_result_carries_text_and_an_image`.

- [ ] **Step 2: Run to verify they fail** — `./mvnw -q -pl :nessy-inference-bedrock -am test -Dtest=BedrockRequestsTest`.

- [ ] **Step 3: Implement** in `toContent`'s `Media` arm, `message()` (the appended text block),
  and `answering`/`result` taking a `List<ToolResultContentBlock>`.

- [ ] **Step 4: Run to verify they pass**, then `./mvnw -q clean verify`.

- [ ] **Step 5: Commit** — `feat: the Bedrock adapter sends images and documents`.

---

### Task 4: MCP tools return `Media`

**Files:**
- Modify: `nessy-tool-mcp/src/main/java/org/jwcarman/nessy/tool/mcp/McpTool.java`
- Modify: `nessy-tool-mcp/README.md` (replace the "v1 degrades honestly" paragraph)
- Test: `nessy-tool-mcp/src/test/java/org/jwcarman/nessy/tool/mcp/McpToolboxTest.java`

**Interfaces:**
- Consumes: `Block.Media` (Task 1).
- Produces: nothing public. Private `List<Block.ToolResultContent> blocks(List<McpSchema.Content>)`.

Mapping (spec §6), item by item, in order:

| MCP content | block |
|---|---|
| `TextContent` | `Text`; empty text skipped |
| `ImageContent`, `AudioContent` | `new Block.Media(mimeType, data, Optional.empty())` |
| `EmbeddedResource` with `BlobResourceContents` | `Media(mimeType, blob, name)` — name is the URI's last `/` segment, or empty when that is blank or over 200 characters |
| `EmbeddedResource` with `TextResourceContents` | `Text(text)`; skipped when empty |
| `ResourceLink` | `Text("[resource: <uri>]")` |
| any media item `Media` refuses (missing, parameterised or malformed type; bad base64) | `Text("[<type or 'unknown'> content returned, not readable]")` |

A result with no blocks left becomes `Text("[no content]")`, because `Succeeded` must be
non-empty. When `isError` is set, the `Failure` message is the text items joined with `\n`, and
`[no content]` when there are none — never base64.

- [ ] **Step 1: Write the failing tests** in `Execution`, replacing
  `non_text_content_degrades_to_json_encoded_text_instead_of_being_dropped`:
  - `an_image_comes_back_as_media` — `ImageContent("YWJj", "image/png")` → `Media("image/png",
    "YWJj", empty)`.
  - `text_and_an_image_keep_their_order`.
  - `a_blob_resource_is_media_named_from_its_uri` — `file:///reports/q3.pdf` → name `q3.pdf`.
  - `a_text_resource_is_text` and `a_resource_link_names_its_uri`.
  - `empty_text_items_are_skipped`, and an all-empty result is `[no content]`.
  - `media_the_block_refuses_becomes_a_text_note` — `mimeType` null, `"text/plain; charset=utf-8"`,
    and base64 containing `\n`, each a `Text` note and no exception.
  - `an_error_with_an_image_keeps_the_base64_out_of_the_failure`.

- [ ] **Step 2: Run to verify they fail** — `./mvnw -q -pl :nessy-tool-mcp -am test`.

- [ ] **Step 3: Implement**; catch only `IllegalArgumentException` from the `Media` constructor.

- [ ] **Step 4: Run to verify they pass**, then `./mvnw -q clean verify`.

- [ ] **Step 5: Commit** — `feat: MCP tools return images and documents as media`.

---

### Task 5: chat-web uploads

**Files:**
- Create: `nessy-examples/chat-web/src/main/java/org/jwcarman/nessy/examples/chatweb/ChatInput.java`
- Modify: `ChatConfiguration.java` (harness type, renderer, `together()`), `ChatController.java`
  (request body, validation, line rendering), `src/main/resources/static/app.js`, `index.html`,
  `style.css`, `README.md`
- Test: `ChatClient.java`, a new `ChatUploadIntegrationTest.java`, `ContentColumnsTest` unchanged

**Interfaces:**
- Consumes: `Block.Media` (Task 1).
- Produces (example-module types, not library API):
  ```java
  record ChatInput(String text, List<Attachment> attachments)
  record Attachment(String name, String mediaType, String data)   // nested in ChatInput
  ChatController.MessageRequest(String text, List<Attachment> attachments)  // attachments may be null
  ```

Behaviour:
- `QueuedHarness<ChatInput>`; the renderer emits `Text(text)` then one `Media` per attachment
  (blank `name` → `Optional.empty()`).
- `together()` merges texts with `"\n\n"` and concatenates attachments.
- `say(...)`: text required as today; constructing the `Media` blocks up front, any
  `IllegalArgumentException` answers 400 `{"error": "<message>"}`.
- Page: a file picker beside the message box; files are read with `FileReader.readAsDataURL`,
  split into media type and base64, and sent with the text. The page refuses a file over 10 MB
  before sending and says so.
- Transcript lines render `Media` as `[<mediaType> "<name>"]` (Task 1's arm).

- [ ] **Step 1: Write the failing tests** in `ChatUploadIntegrationTest` (scripted provider, as
  `ChatTurnsIntegrationTest` does):
  - `an_upload_reaches_the_story_as_media` — say `"what is this?"` with attachment
    `("pixel.png", "image/png", <base64 of a 1×1 PNG>)`; the transcript's user line reads
    `what is this?[image/png "pixel.png"]`.
  - `an_attachment_media_refuses_is_a_bad_request` — media type `"png"` → 400, nothing queued.
  - `a_blank_file_name_is_no_name` — name `"  "` → line `[image/png]`.

- [ ] **Step 2: Run to verify they fail** — `./mvnw -q -pl :nessy-example-chat-web -am test -Dtest=ChatUploadIntegrationTest -Dnessy.excludedGroups=live`.

- [ ] **Step 3: Implement** the server side, then the page.

- [ ] **Step 4: Run** the new test and the existing chat-web suite, then
  `./mvnw -q clean verify -Dnessy.excludedGroups=live`.

- [ ] **Step 5: Try it by hand** — run chat-web against Anthropic (README's command), attach a PNG
  and a PDF, and ask what they show. Note the result in the PR.

- [ ] **Step 6: Commit** — `feat: chat-web takes image and document uploads`.

---

### Task 6: Live tests and the changelog

**Files:**
- Test: `nessy-inference/anthropic/.../AnthropicLiveTest.java` and the Bedrock live test (whichever
  files hold today's `@Tag("live")` tests)
- Modify: `CHANGELOG.md`

- [ ] **Step 1:** Add `@Tag("live")` tests: an image (a PNG of the word `NESSY`, generated in the
  test with `java.awt.image.BufferedImage`) and a one-page PDF (a checked-in fixture under
  `src/test/resources`, under 2 KB, containing the word `LOCH`) in input and in a tool result; each
  asserts the answer contains the word.
- [ ] **Step 2:** Run them once, `./mvnw test -Dnessy.excludedGroups= -pl :nessy-inference-anthropic`,
  and record the outcome in the PR. Bedrock only if credentials are at hand; say so if not.
- [ ] **Step 3:** `CHANGELOG.md` under the unreleased version: `Block.Media` added; adapters send it
  or a note; MCP tools return media; any switch over `Block` outside Nessy needs a `Media` arm
  (breaking for exhaustive switches).
- [ ] **Step 4:** `./mvnw -q clean verify`, then commit — `test: live media round trips; changelog`.

---

## Phase 2 (separate plan, after #105 and #107 merge)

OpenAI Responses (`input_image`, `input_file`, function-call output items), OpenAI Chat (image and
PDF parts in input; the note in tool results), and Gemini (`inlineData` parts and
`FunctionResponsePart`), each with its own task in this plan's shape.
