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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.pawl.TaskPolicy;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.tool.Tool;
import org.jwcarman.varve.tool.ToolSource;
import org.jwcarman.varve.tool.Toolbox;

/** The tools of one kind of agent, and how each is used. */
final class Bindings {

  /** A source of tools as it was offered. */
  record Offer(ToolSource source, Approver approver, Optional<TaskPolicy> policy) {}

  private final Toolbox toolbox;
  private final Map<String, Binding> byName;

  private Bindings(Toolbox toolbox, Map<String, Binding> byName) {
    this.toolbox = toolbox;
    this.byName = Map.copyOf(byName);
  }

  /**
   * Asks each source for its tools, once.
   *
   * @throws IllegalArgumentException if two tools have one name
   */
  static Bindings of(List<Offer> offers) {
    List<Tool> tools = new ArrayList<>();
    List<Binding> bindings = new ArrayList<>();
    for (Offer offer : offers) {
      for (Tool tool : offer.source().tools()) {
        tools.add(tool);
        bindings.add(new Binding(offer.approver(), offer.policy()));
      }
    }
    var toolbox = Toolbox.of(tools);
    Map<String, Binding> byName = new HashMap<>();
    for (int i = 0; i < bindings.size(); i++) {
      byName.put(toolbox.descriptors().get(i).name(), bindings.get(i));
    }
    return new Bindings(toolbox, byName);
  }

  List<ToolDescriptor> descriptors() {
    return toolbox.descriptors();
  }

  Optional<Binding> find(String tool) {
    return Optional.ofNullable(byName.get(tool));
  }

  ToolResult call(Block.ToolCall call) {
    return toolbox.call(call);
  }
}
