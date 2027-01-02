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

import java.lang.reflect.Executable;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.varve.tool.Tool;
import org.jwcarman.varve.tool.ToolSource;
import org.jwcarman.varve.tool.annotation.AnnotatedTools;

/**
 * The tools made of one object's {@code @ToolMethod} methods, and what facts each of those methods
 * wants of the agent that uses it.
 */
final class ToolMethods implements ToolSource {

  /** A method that takes a {@link ToolContext} of one family of facts. */
  record Wanted(Executable method, Class<?> family) {}

  private final List<Tool> tools;
  private final List<Wanted> wanted;

  private ToolMethods(List<Tool> tools, List<Wanted> wanted) {
    this.tools = tools;
    this.wanted = wanted;
  }

  /**
   * @throws IllegalArgumentException if the object has no such method, or one cannot be a tool
   */
  static ToolMethods of(Object annotated) {
    Objects.requireNonNull(annotated, "annotated");
    Set<Wanted> wanted = new LinkedHashSet<>();
    var contexts =
        ToolContexts.resolver((method, family) -> wanted.add(new Wanted(method, family)));
    var source = AnnotatedTools.of(annotated, config -> config.resolver(contexts));
    return new ToolMethods(source.tools(), List.copyOf(wanted));
  }

  @Override
  public List<Tool> tools() {
    return tools;
  }

  /**
   * @param facts the family of the agent's facts, or null if it has none
   * @throws IllegalArgumentException if a method wants other facts than these
   */
  void requireFacts(AgentType agent, Class<?> facts) {
    for (Wanted one : wanted) {
      if (one.family() != facts) {
        throw new IllegalArgumentException(
            one.method().getDeclaringClass().getSimpleName()
                + "."
                + one.method().getName()
                + " takes a ToolContext<"
                + one.family().getSimpleName()
                + ">, but "
                + had(agent, one.family(), facts));
      }
    }
  }

  private static String had(AgentType agent, Class<?> asked, Class<?> facts) {
    var name = "\"" + agent.value() + "\"";
    if (facts == null) {
      return name + " has no facts";
    }
    // Two families of one simple name are told apart by their whole names.
    var family =
        facts.getSimpleName().equals(asked.getSimpleName())
            ? facts.getCanonicalName()
            : facts.getSimpleName();
    return "the facts of " + name + " are " + family;
  }
}
