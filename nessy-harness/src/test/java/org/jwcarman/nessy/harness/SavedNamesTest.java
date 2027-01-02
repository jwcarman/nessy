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

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.varve.Block;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class SavedNamesTest {

  private final Set<Class<?>> seen = new HashSet<>();

  /** Every class that is one of several and is saved with a name, and whether it is given one. */
  private final Map<Class<?>, Boolean> named = new HashMap<>();

  private static <A extends java.lang.annotation.Annotation> A annotation(
      Class<?> type, Class<A> kind) {
    var mixed = StoredJson.MAPPER.serializationConfig().findMixInClassFor(type);
    var given = mixed == null ? null : mixed.getAnnotation(kind);
    return given == null ? type.getAnnotation(kind) : given;
  }

  private void visit(Type type, List<Class<?>> above) {
    if (type instanceof ParameterizedType generic) {
      visit(generic.getRawType(), List.of());
      Stream.of(generic.getActualTypeArguments()).forEach(each -> visit(each, List.of()));
      return;
    }
    if (!(type instanceof Class<?> found) || !found.getName().startsWith("org.jwcarman.")) {
      return;
    }
    if (found.isSealed()) {
      var line = new ArrayList<>(above);
      line.add(found);
      Arrays.stream(found.getPermittedSubclasses()).forEach(arm -> visit(arm, line));
      return;
    }
    if (above.stream().anyMatch(each -> annotation(each, JsonTypeInfo.class) != null)) {
      named.merge(found, isNamed(found, above), Boolean::logicalOr);
    }
    if (seen.add(found) && found.isRecord()) {
      Arrays.stream(found.getRecordComponents())
          .forEach(part -> visit(part.getGenericType(), List.of()));
    }
  }

  private static boolean isNamed(Class<?> arm, List<Class<?>> above) {
    var own = annotation(arm, JsonTypeName.class);
    return own != null && !own.value().isBlank()
        || above.stream()
            .map(each -> annotation(each, JsonSubTypes.class))
            .filter(listed -> listed != null)
            .flatMap(listed -> Arrays.stream(listed.value()))
            .anyMatch(entry -> entry.value() == arm && !entry.name().isBlank());
  }

  @Test
  void every_class_that_is_saved_with_a_name_is_given_one() {
    for (Class<?> saved :
        List.of(
            AgentState.class,
            AgentEvent.class,
            AgentTask.class,
            Deliveries.State.class,
            Deliveries.Event.class,
            Deliveries.Task.class,
            AfterTurns.State.class,
            AfterTurns.Event.class,
            AfterTurns.Task.class,
            CallRecipient.class,
            Block.class)) {
      visit(saved, List.of());
    }

    assertThat(named).hasSizeGreaterThan(30);
    assertThat(named).allSatisfy((type, given) -> assertThat(given).as(type.getName()).isTrue());
  }

  @Test
  void the_parts_of_what_is_saved_cannot_run_into_each_other() {
    var agent = UUID.randomUUID();

    assertThat(new Saved.Event("a", agent, "a", 11).toBytes())
        .isNotEqualTo(new Saved.Event("a", agent, "a1", 1).toBytes());
  }
}
