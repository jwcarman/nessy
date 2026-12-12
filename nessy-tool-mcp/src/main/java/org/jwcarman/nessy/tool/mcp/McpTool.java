/*
 * Copyright © 2026 James Carman
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jwcarman.nessy.tool.mcp;

import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.JsonSchema;
import org.jwcarman.nessy.api.JsonSchemaGenerator;
import org.jwcarman.nessy.api.block.Block;
import org.jwcarman.nessy.api.tool.Tool;
import org.jwcarman.nessy.api.tool.ToolCallRequest;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.nessy.api.tool.ToolResult;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * One tool a remote MCP server advertised, as this engine sees a tool.
 *
 * <p><b>The schema is the server's, verbatim.</b> A generated schema would describe a Java type
 * this module does not have; the server already said exactly what it accepts, so {@link
 * #inputSchema(JsonSchemaGenerator)} ignores the generator and hands the server's document through
 * as text. Arguments arrive bound to a {@link JsonNode} for the same reason -- there is no type to
 * bind to that the server did not define -- and go back out as the plain map the SDK wants.
 */
final class McpTool implements Tool<JsonNode> {

  private static final String NO_CONTENT = "[no content]";
  private static final int MAX_NAME = 200;
  private static final TypeReference<Map<String, Object>> ARGUMENTS = new TypeReference<>() {};

  private final McpSchema.Tool tool;
  private final McpSyncClient client;
  private final JsonMapper mapper;

  McpTool(McpSchema.Tool tool, McpSyncClient client, JsonMapper mapper) {
    this.tool = tool;
    this.client = client;
    this.mapper = mapper;
  }

  @Override
  public ToolName name() {
    return new ToolName(tool.name());
  }

  /** A server may omit the description; a tool may not, so absent becomes empty here. */
  @Override
  public String description() {
    return tool.description() == null ? "" : tool.description();
  }

  @Override
  public Class<JsonNode> inputType() {
    return JsonNode.class;
  }

  @Override
  public JsonSchema inputSchema(JsonSchemaGenerator generator) {
    return new JsonSchema(mapper.writeValueAsString(tool.inputSchema()));
  }

  /**
   * A transport or protocol failure that keeps the call from completing at all propagates uncaught:
   * it is not the server saying "that failed", it is the call never having been made, and the
   * engine's own handling of a throwing tool is what turns that into an outcome.
   */
  @Override
  public Awaited<ToolResult> call(ToolCallRequest<JsonNode> request) {
    Map<String, Object> arguments = mapper.convertValue(request.input(), ARGUMENTS);
    McpSchema.CallToolResult result =
        client.callTool(new McpSchema.CallToolRequest(tool.name(), arguments));
    return Awaited.ready(toToolResult(result));
  }

  /**
   * The server's own error flag decides which shape this is. A failure is a message, so it carries
   * only the text items; an image's base64 has no business in one.
   */
  private ToolResult toToolResult(McpSchema.CallToolResult result) {
    List<Block.ToolResultContent> blocks = blocks(result.content());
    if (Boolean.TRUE.equals(result.isError())) {
      String message =
          blocks.stream()
              .filter(Block.Text.class::isInstance)
              .map(block -> ((Block.Text) block).text())
              .collect(Collectors.joining("\n"));
      return new ToolResult.Failure(message.isEmpty() ? NO_CONTENT : message);
    }
    return ToolResult.ok(blocks);
  }

  /**
   * One block per content item, in order. Media the block refuses -- a missing, parameterised or
   * malformed type, or base64 that is not strict -- becomes a text note instead of failing a tool
   * that ran. A result with nothing left becomes {@value #NO_CONTENT}, since a success may not be
   * empty. Package-private only so a test can hand it a content type the SDK never sends.
   */
  static List<Block.ToolResultContent> blocks(List<McpSchema.Content> content) {
    List<Block.ToolResultContent> blocks = new ArrayList<>();
    for (McpSchema.Content item : content) {
      switch (item) {
        case McpSchema.TextContent text -> addText(blocks, text.text());
        case McpSchema.ImageContent image ->
            blocks.add(media(image.mimeType(), image.data(), Optional.empty()));
        case McpSchema.AudioContent audio ->
            blocks.add(media(audio.mimeType(), audio.data(), Optional.empty()));
        case McpSchema.EmbeddedResource embedded -> addResource(blocks, embedded.resource());
        case McpSchema.ResourceLink link ->
            blocks.add(new Block.Text("[resource: " + link.uri() + "]"));
        default -> blocks.add(unreadable(item.type()));
      }
    }
    if (blocks.isEmpty()) {
      blocks.add(new Block.Text(NO_CONTENT));
    }
    return blocks;
  }

  private static void addResource(
      List<Block.ToolResultContent> blocks, McpSchema.ResourceContents resource) {
    switch (resource) {
      case McpSchema.BlobResourceContents blob ->
          blocks.add(media(blob.mimeType(), blob.blob(), nameFrom(blob.uri())));
      case McpSchema.TextResourceContents text -> addText(blocks, text.text());
      default -> blocks.add(unreadable("unknown"));
    }
  }

  private static void addText(List<Block.ToolResultContent> blocks, String text) {
    if (!text.isEmpty()) {
      blocks.add(new Block.Text(text));
    }
  }

  private static Block.ToolResultContent media(
      String mimeType, String data, Optional<String> name) {
    if (mimeType == null) {
      return unreadable("unknown");
    }
    try {
      return new Block.Media(mimeType, data, name);
    } catch (IllegalArgumentException refused) {
      return unreadable(mimeType.toLowerCase(Locale.ROOT));
    }
  }

  private static Block.Text unreadable(String type) {
    return new Block.Text("[" + type + " content returned, not readable]");
  }

  /** The last path segment of the URI, unless that is blank or longer than a name may be. */
  private static Optional<String> nameFrom(String uri) {
    String segment = uri.substring(uri.lastIndexOf('/') + 1);
    return segment.isBlank() || segment.length() > MAX_NAME
        ? Optional.empty()
        : Optional.of(segment);
  }
}
