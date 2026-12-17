# Nessy Tool MCP

## The grant principle as import security

Every tool an MCP server advertises still needs its own grant before an
agent may call it — importing a whole server's toolbox does not import
authority along with it. `McpToolbox` opens a server's tools as plain
nessy `Tool<JsonNode>` instances; nothing about that act pre-authorizes
anything. Each one is wired into an agent the same way a hand-written
`Tool` is — named individually, ungated unless you give it an `Approver` — so a
server offering ten tools yields ten separate grant decisions, not one
blanket "trust this server":

```java
McpToolbox toolbox = McpToolbox.connect(transport, mapper);

DirectHarness<String, String> harness = factory.create(
        new AgentType("traveller"),
        config -> config
                .systemPrompt(prompt)
                .inference(in -> in.model("claude-opus-5"))
                .tool(toolbox.tool("search"))
                .tool(toolbox.tool("purchase"), binding -> binding.approver(desk)));
```

`toolbox.tool(name)` fails noisy — `NoSuchElementException` naming every
tool the server actually advertised — rather than handing back `null` for
a typo. `toolbox.tools()` returns every tool the server advertised, in
`tools/list` order, for callers that want to grant the whole set (still
one binding per tool — `HarnessConfig#tool` has no bulk-grant form,
because a tool carries zero authority content on its own; an attachment
with no binding runs ungated, as `Approver.allow()` is the default). Two servers make two
toolboxes and two namespaces: a name collision between them is the
application's business, made visible in the grant list itself — you
still grant what you name.

`McpToolbox` is `AutoCloseable`; closing it closes the underlying MCP
session. A `Tool` obtained before that point keeps working as a plain
Java reference, but calling it afterward fails loud rather than
swallowing the closed session.

## Transports arrive from the SDK

`McpToolbox.connect(McpClientTransport transport, JsonMapper mapper)`
takes an already-built transport — nessy adds no transport of its own.
The official MCP Java SDK (`io.modelcontextprotocol.sdk`) ships the
transports an application actually needs:

- `StdioClientTransport` (`mcp-core`) — spawn a local MCP server process
  and speak newline-delimited JSON-RPC over its stdin/stdout.
- `HttpClientStreamableHttpTransport` (`mcp-core`) — the Streamable HTTP
  transport, for a server reachable over the network.

An application builds the transport with whatever construction idiom the
SDK's own docs describe for that transport, then hands the result to
`connect(...)`. `connect` performs the MCP `initialize`/`tools/list`
handshake once, up front; from then on `tools()`/`tool(name)` are plain
in-memory lookups against that snapshot — no request goes out just to
look a tool up.

## v1 boundaries

- **Tools only.** Resources, prompts, and roots are not wrapped — an MCP
  server's tools are the only surface this module turns into a nessy
  `Tool`.
- **Content maps item by item.** Text content becomes text blocks and
  an `isError` result becomes the error-shaped `ToolResult`, whose
  message is the text items only. Images, audio and embedded binary
  resources become `Block.Media`; an embedded text resource becomes
  text, and a resource link becomes a `[resource: <uri>]` line. Media
  the block cannot hold (no media type, a parameterised one such as
  `text/plain; charset=utf-8`, or base64 with line breaks) becomes a
  `[<type> content returned, not readable]` note rather than failing
  a tool that ran. A result with nothing left reads `[no content]`.
- **No elicitation or sampling yet.** Every `McpTool#call` is a
  single request/response round trip — `Awaited.ready(...)`, never a
  park. MCP elicitation (a server asking the *caller* a question
  mid-call) would pair naturally with nessy's `Awaited.deferred()` and the
  durable HITL flow, but it is not built. Sampling (a server asking
  the caller's *model* to complete something) is not built either.
- **The SDK's 20-second request/init timeout applies as-is.** `McpToolbox.connect` builds the
  client with `McpClient.sync(transport).build()`'s own defaults; neither `connect` nor
  `McpToolbox` exposes a way to raise them yet. Real MCP tools (web search, code execution)
  routinely run longer than 20 seconds, so a slow server or a slow tool call can time out
  before it answers. Raising the binding's timeout does not raise this limit.
- **Progress notifications are not forwarded anywhere.**
  The SDK's sync client (`McpSyncClient`) exposes only a session-global
  progress consumer, registered once at client build time and applied to
  every call the session ever makes — not one scoped to a single
  `tools/call`. Wiring one here would leak another call's progress
  notifications into this tool's context, so v1 defers progress
  forwarding rather than forcing a seam the SDK's sync surface doesn't
  offer cleanly. A future async-client-based path could revisit this.

## The Jackson note

This module depends on `mcp-core` plus `mcp-json-jackson3` explicitly,
rather than the `mcp` facade artifact — which is also the facade's own
default, so nothing here fights it. This repo is on Jackson 3
(`tools.jackson`) throughout, `Tool<JsonNode>` included, so the one
`JsonMapper` an application already has serves the wire, the schema and
the arguments; nothing crosses a Jackson major anywhere in this module.
An application hands that same mapper to the transport itself, via
`JacksonMcpJsonMapper` at the transport's own construction time, instead
of leaving it to a ServiceLoader-discovered default.

## Testing

The MCP Java SDK ships the **server** side too, so this module's tests
run the whole `initialize`/`tools/list`/`tools/call` handshake against a
real, in-process MCP server — no Docker, no key, no network, default
build. Discovery, schema fidelity, a failed handshake, execution
(including the `isError` and media paths), and
closed-toolbox behavior are all proven against that real server.

There is no wrapper class under test for governance — approval, action
lines, timeouts — because there is no wrapper: an `McpTool` is bound
to a harness exactly the way a hand-written `Tool` is, and the engine's
own tool-binding tests cover what binding does. This module's job ends
at producing an ordinary `Tool<JsonNode>`.
