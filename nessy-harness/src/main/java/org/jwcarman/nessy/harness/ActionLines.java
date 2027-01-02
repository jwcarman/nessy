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
package org.jwcarman.nessy.harness;

import java.util.List;
import java.util.function.BiFunction;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Stringifier;
import org.jwcarman.nessy.api.tool.ToolConfig;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolDescriptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.MissingNode;

/**
 * Writes the line that says what each call would do, once, when the model asks for the calls.
 *
 * <p>A tool's own description is application code, run after the model has answered, so nothing it
 * throws may fail the attempt: that would ask the model again. A call whose line could not be made
 * is saved with {@link #UNSAID} and refused.
 */
final class ActionLines {

  /**
   * The line of a call whose description failed. Nothing else can be this: a description's line and
   * a tool's name are made one line, and the line of a tool without a description ends in a
   * parenthesis.
   */
  static final String UNSAID = "\nwhat this call would do could not be said";

  private static final Logger LOG = LoggerFactory.getLogger(ActionLines.class);

  private static final Stringifier<String> ONE_LINE =
      Stringifier.<String>byToString().dropTail(ToolConfig.LINE_CAP);

  /** For a tool without a description, whose end says as much as its start. */
  private static final Stringifier<String> UNDESCRIBED =
      Stringifier.<String>byToString().dropMiddle(ToolConfig.DEFAULT_LINE_LIMIT);

  private final AgentType type;
  private final Bindings<?> bindings;

  ActionLines(AgentType type, Bindings<?> bindings) {
    this.type = type;
    this.bindings = bindings;
  }

  /** The lines of these calls, in their order. */
  List<String> of(AgentId agentId, List<Block.ToolCall> calls) {
    return calls.stream().map(call -> line(agentId, call)).toList();
  }

  private String line(AgentId agentId, Block.ToolCall call) {
    var description = bindings.find(call.tool()).flatMap(Binding::description);
    if (description.isEmpty()) {
      return UNDESCRIBED.stringify(call.tool() + "(" + call.arguments() + ")");
    }
    var descriptor =
        bindings.descriptors().stream()
            .filter(each -> each.name().equals(call.tool()))
            .findFirst()
            .orElseThrow();
    try {
      return described(description.get(), descriptor, call);
    } catch (Throwable e) {
      // An Error too.
      LOG.warn(
          "{}/{}: a call to {} could not be described, and is refused",
          type.value(),
          agentId.value(),
          call.tool(),
          e);
      return UNSAID;
    }
  }

  private static String described(
      BiFunction<ToolDescriptor, JsonNode, String> description,
      ToolDescriptor descriptor,
      Block.ToolCall call) {
    var arguments = read(call.arguments());
    if (arguments.isMissingNode()) {
      throw new IllegalArgumentException("the arguments are not JSON");
    }
    var said = description.apply(descriptor, arguments);
    var line = said == null ? "" : ONE_LINE.stringify(said);
    return line.isBlank() ? ONE_LINE.stringify(call.tool()) : line;
  }

  /**
   * The arguments, or a missing node if they are not JSON, which is also what nothing at all, or
   * only space, reads as. What the reader says of them quotes them, so it is not kept.
   */
  private static JsonNode read(String arguments) {
    try {
      return StoredJson.MAPPER.readTree(arguments);
    } catch (JacksonException _) {
      return MissingNode.getInstance();
    }
  }
}
