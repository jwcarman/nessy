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
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.util.Optional;
import java.util.function.BiConsumer;
import org.jwcarman.methodical.ParameterInfo;
import org.jwcarman.methodical.ParameterResolver;

/** Gives an annotated tool method the {@link ToolContext} of the call it is running for. */
final class ToolContexts {

  /** The call that this thread is running a tool for. */
  static final ScopedValue<ToolRun<?>> RUNNING = ScopedValue.newInstance();

  private ToolContexts() {}

  /**
   * Binds a parameter that is a {@code ToolContext<F>}, where {@code F} is the harness's family of
   * facts, or a {@code ToolContext<?>} or a raw {@code ToolContext}, which take any harness.
   *
   * <p>Making a tool with a parameter of another kind of {@code ToolContext} throws {@link
   * IllegalArgumentException}. Asking for a context outside a call, or for another family than the
   * harness has, throws {@link IllegalStateException}.
   */
  static ParameterResolver<Object> resolver() {
    return resolver((method, family) -> {});
  }

  /**
   * @param named told of each method that names a family of facts, and the family, as its tool is
   *     made
   */
  static ParameterResolver<Object> resolver(BiConsumer<Executable, Class<?>> named) {
    return parameter -> {
      if (parameter.resolvedType() != ToolContext.class) {
        return Optional.empty();
      }
      Optional<Class<?>> family = familyAskedBy(parameter);
      family.ifPresent(
          asked -> named.accept(parameter.parameter().getDeclaringExecutable(), asked));
      return Optional.of(resolving -> running(family, resolving));
    };
  }

  /** The family that the parameter names, or empty if it names none. */
  private static Optional<Class<?>> familyAskedBy(ParameterInfo parameter) {
    Type declared = parameter.type().type();
    if (declared == ToolContext.class) {
      return Optional.empty();
    }
    if (declared instanceof ParameterizedType context) {
      Type argument = context.getActualTypeArguments()[0];
      if (argument instanceof Class<?> family) {
        return Optional.of(family);
      }
      if (argument instanceof WildcardType wildcard
          && wildcard.getLowerBounds().length == 0
          && wildcard.getUpperBounds()[0] == Object.class) {
        return Optional.empty();
      }
    }
    throw new IllegalArgumentException(
        "a ToolContext parameter must name a family of facts, or ?, and not " + declared);
  }

  private static ToolRun<?> running(Optional<Class<?>> family, Object resolving) {
    if (!RUNNING.isBound()) {
      throw new IllegalStateException("there is a ToolContext only while a tool is being called");
    }
    ToolRun<?> run = RUNNING.get();
    family.ifPresent(wanted -> run.requireFamily(wanted, resolving));
    return run;
  }
}
