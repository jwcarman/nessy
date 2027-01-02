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

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Stringifier;
import org.jwcarman.nessy.api.Truncator;
import org.jwcarman.nessy.api.tool.ToolConfig;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolDescriptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Writes the line that says what each call would do, once, when the model asks for the calls.
 *
 * <p>A tool's own description is application code, run after the model has answered, so nothing it
 * does may fail the attempt: that would ask the model again. Each runs on a thread of its own,
 * which holds whatever it throws, and all of one answer's have one limit of time. A call whose line
 * could not be made is saved with {@link #UNSAID} and refused.
 */
final class ActionLines {

  /**
   * The line of a call whose description failed. Nothing else can be this: a description's line and
   * a tool's name are made one line, and the line of a tool without a description ends in a
   * parenthesis.
   */
  static final String UNSAID = "\nwhat this call would do could not be said";

  private static final Logger LOG = LoggerFactory.getLogger(ActionLines.class);

  private static final Duration LONGEST = Duration.ofSeconds(10);

  private static final Stringifier<String> ONE_LINE =
      Stringifier.<String>byToString().dropTail(ToolConfig.LINE_CAP);

  private final AgentType type;
  private final Bindings<?> bindings;
  private final Duration limit;

  /**
   * @param attempt how long an attempt at a model call may take, of which the descriptions get a
   *     quarter at most
   */
  ActionLines(AgentType type, Bindings<?> bindings, Duration attempt) {
    this.type = type;
    this.bindings = bindings;
    var quarter = attempt.dividedBy(4);
    this.limit = quarter.compareTo(LONGEST) < 0 ? quarter : LONGEST;
  }

  /** The lines of these calls, in their order. */
  List<String> of(AgentId agentId, List<Block.ToolCall> calls) {
    // All started before any is waited for, so that each has the whole of the time.
    var started = calls.stream().map(this::start).toList();
    var deadline = System.nanoTime() + limit.toNanos();
    return started.stream().map(line -> line.await(agentId, deadline)).toList();
  }

  private Line start(Block.ToolCall call) {
    var description = bindings.find(call.tool()).flatMap(Binding::description);
    if (description.isEmpty()) {
      var plain =
          Truncator.dropMiddle()
              .truncate(call.tool() + "(" + call.arguments() + ")", ToolConfig.DEFAULT_LINE_LIMIT);
      return (_, _) -> plain;
    }
    var descriptor =
        bindings.descriptors().stream()
            .filter(each -> each.name().equals(call.tool()))
            .findFirst()
            .orElseThrow();
    var task = new FutureTask<>(() -> described(description.get(), descriptor, call));
    Thread.ofVirtual().name("nessy-description").start(task);
    return (agentId, deadline) -> await(agentId, call.tool(), task, deadline);
  }

  private static String described(
      BiFunction<ToolDescriptor, JsonNode, String> description,
      ToolDescriptor descriptor,
      Block.ToolCall call) {
    if (!(StoredJson.MAPPER.readTree(call.arguments()) instanceof ObjectNode arguments)) {
      throw new IllegalArgumentException("the arguments are not an object");
    }
    var said = description.apply(descriptor, arguments);
    var line = said == null ? "" : ONE_LINE.stringify(said);
    return line.isBlank() ? ONE_LINE.stringify(call.tool()) : line;
  }

  private String await(AgentId agentId, String tool, FutureTask<String> task, long deadline) {
    try {
      return task.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (ExecutionException e) {
      // Only the kind of failure: its message may quote the arguments.
      return unsaid(agentId, tool, e.getCause().getClass().getName());
    } catch (TimeoutException _) {
      task.cancel(true);
      return unsaid(agentId, tool, "it took longer than " + limit);
    } catch (InterruptedException e) {
      task.cancel(true);
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while a call was being described", e);
    }
  }

  private String unsaid(AgentId agentId, String tool, String why) {
    LOG.warn(
        "{}/{}: a call to {} could not be described, and is refused: {}",
        type.value(),
        agentId.value(),
        tool,
        why);
    return UNSAID;
  }

  /** One call's line, which may still be on its way. */
  private interface Line {
    String await(AgentId agentId, long deadline);
  }
}
