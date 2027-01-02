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

import io.micrometer.observation.ObservationRegistry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolDescriptor;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.tool.Tool;
import org.jwcarman.varve.tool.ToolSource;
import org.jwcarman.varve.tool.Toolbox;

/** The tools of one kind of agent, and how each is used. */
final class Bindings<F> {

  /** A source of tools as it was offered. */
  record Offer<F>(ToolSource source, Binding<F> binding) {}

  private final Toolbox toolbox;
  private final Map<String, Binding<F>> byName;

  private Bindings(Toolbox toolbox, Map<String, Binding<F>> byName) {
    this.toolbox = toolbox;
    this.byName = Map.copyOf(byName);
  }

  /**
   * Asks each source for its tools, once.
   *
   * @throws IllegalArgumentException if two tools have one name
   */
  static <F> Bindings<F> of(List<Offer<F>> offers) {
    List<Tool> tools = new ArrayList<>();
    List<Binding<F>> bindings = new ArrayList<>();
    for (Offer<F> offer : offers) {
      for (Tool tool : offer.source().tools()) {
        tools.add(tool);
        bindings.add(offer.binding());
      }
    }
    var toolbox = Toolbox.of(tools);
    Map<String, Binding<F>> byName = new HashMap<>();
    for (int i = 0; i < bindings.size(); i++) {
      byName.put(toolbox.descriptors().get(i).name(), bindings.get(i));
    }
    return new Bindings<>(toolbox, byName);
  }

  /** The same tools, with every call of one reported to the registry. */
  Bindings<F> observedBy(ObservationRegistry observations) {
    return new Bindings<>(toolbox.withObservations(observations), byName);
  }

  List<ToolDescriptor> descriptors() {
    return toolbox.descriptors();
  }

  Optional<Binding<F>> find(String tool) {
    return Optional.ofNullable(byName.get(tool));
  }

  /** Whether any tool is offered only at times. */
  boolean anyHidden() {
    return byName.values().stream().anyMatch(binding -> binding.offered().isPresent());
  }

  ToolResult call(Block.ToolCall call) {
    return toolbox.call(call);
  }
}
