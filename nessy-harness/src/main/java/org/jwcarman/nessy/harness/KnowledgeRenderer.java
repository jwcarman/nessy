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
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Says what is known in the words the model is shown.
 *
 * @param <F> the sealed family of the agent's facts
 */
@FunctionalInterface
public interface KnowledgeRenderer<F> {

  /**
   * @param known what is established now
   * @param refuted what is no longer so
   * @return the text the model is shown, never null. An empty text shows nothing, and partway
   *     through a turn it takes back nothing that an earlier text of the turn said, so say what was
   *     refuted.
   */
  String render(Knowledge<F> known, List<F> refuted);

  /**
   * A line for each fact, in order, with the refuted ones under "No longer true:". A fact whose
   * line is null or blank is left out.
   */
  static <F> KnowledgeRenderer<F> eachFact(Function<? super F, String> line) {
    Objects.requireNonNull(line, "line");
    return (known, refuted) -> {
      List<String> lines = new ArrayList<>(linesOf(known.all(), line));
      List<String> noLonger = linesOf(refuted, line);
      if (!noLonger.isEmpty()) {
        lines.add("No longer true:");
        lines.addAll(noLonger);
      }
      return String.join("\n", lines);
    };
  }

  private static <F> List<String> linesOf(List<F> facts, Function<? super F, String> line) {
    return facts.stream()
        .<String>map(line)
        .filter(text -> text != null && !text.isBlank())
        .toList();
  }
}
