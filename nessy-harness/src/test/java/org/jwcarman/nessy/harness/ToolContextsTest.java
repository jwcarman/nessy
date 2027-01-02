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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.methodical.ParameterInfo;
import org.jwcarman.methodical.ParameterResolver.Binding;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.IdempotencyKey;
import org.jwcarman.nessy.harness.ReturnFact.CustomerVerified;
import org.jwcarman.nessy.harness.ReturnFact.OrderConfirmed;
import org.jwcarman.specular.TypeRef;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.tool.annotation.AnnotatedTools;
import org.jwcarman.varve.tool.annotation.ToolMethod;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class ToolContextsTest {

  private static final ToolResult DONE = new ToolResult("a", List.of(), false);

  private static final Block.ToolCall CALL = Harnesses.call("a", "act");

  /** Parameters as a tool method might declare them. */
  static final class Parameters {
    public void returns(ToolContext<ReturnFact> context) {}

    public void any(ToolContext<?> context) {}

    public void raw(ToolContext context) {}

    public void text(String text) {}

    public void some(ToolContext<? extends ReturnFact> context) {}

    public void lists(ToolContext<List<String>> context) {}
  }

  public static final class Bounded {
    @ToolMethod("Does it")
    public String act(ToolContext<? extends ReturnFact> context) {
      return "done";
    }
  }

  private static Optional<Binding<Object>> bind(String method, Class<?> type) {
    try {
      Method found = Parameters.class.getMethod(method, type);
      var parameter = found.getParameters()[0];
      return ToolContexts.resolver((executable, family) -> {})
          .bind(ParameterInfo.of(parameter, 0, TypeRef.parameterType(parameter)));
    } catch (NoSuchMethodException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A run of a harness whose facts are those of a return, with nothing saved. */
  private static ToolRun<ReturnFact> run() {
    return new ToolRun<>(
        AgentId.random(),
        TurnId.of(1),
        CALL,
        IdempotencyKey.of(UUID.randomUUID()),
        RecordFamily.facts(ReturnFact.class),
        null,
        List.of(new CustomerVerified()));
  }

  private static ToolRun<Object> runWithoutKnowledge() {
    return new ToolRun<>(
        AgentId.random(),
        TurnId.of(1),
        CALL,
        IdempotencyKey.of(UUID.randomUUID()),
        null,
        null,
        List.of());
  }

  private static Object resolvedIn(ToolRun<?> run, Binding<Object> binding) {
    return resolvedIn(run, binding, CALL);
  }

  private static Object resolvedIn(ToolRun<?> run, Binding<Object> binding, Object resolving) {
    var resolved = new AtomicReference<>();
    run.call(() -> {
      resolved.set(binding.resolve(resolving));
      return DONE;
    });
    return resolved.get();
  }

  @Nested
  class The_resolver {

    @Test
    void binds_a_context_of_one_family() {
      var binding = bind("returns", ToolContext.class).orElseThrow();
      var run = run();

      assertThat(resolvedIn(run, binding)).isSameAs(run);
      assertThat(run.wrongFamily()).isFalse();
    }

    @Test
    void binds_a_context_of_any_family() {
      var binding = bind("any", ToolContext.class).orElseThrow();
      var run = run();

      assertThat(resolvedIn(run, binding)).isSameAs(run);
      assertThat(run.wrongFamily()).isFalse();
    }

    @Test
    void binds_a_context_that_names_nothing() {
      var binding = bind("raw", ToolContext.class).orElseThrow();
      var run = run();

      assertThat(resolvedIn(run, binding)).isSameAs(run);
      assertThat(run.wrongFamily()).isFalse();
    }

    @Test
    void leaves_other_parameters_alone() {
      assertThat(bind("text", String.class)).isEmpty();
    }

    @Test
    void refuses_a_bounded_wildcard() {
      assertThatThrownBy(() -> bind("some", ToolContext.class))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("ToolContext");
    }

    @Test
    void refuses_an_argument_that_is_not_a_class() {
      assertThatThrownBy(() -> bind("lists", ToolContext.class))
          .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refuses_when_the_tool_is_made() {
      var tool = new Bounded();

      assertThatThrownBy(() ->
              AnnotatedTools.of(
                  tool, c -> c.resolver(ToolContexts.resolver((executable, family) -> {}))))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("ToolContext");
    }

    @Test
    void has_nothing_to_give_outside_a_call() {
      var binding = bind("returns", ToolContext.class).orElseThrow();
      var argument = new Object();

      assertThatThrownBy(() -> binding.resolve(argument)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void does_not_mark_a_run_for_a_parameter_of_a_tool_that_its_tool_calls() {
      var binding = bind("returns", ToolContext.class).orElseThrow();
      var run = runWithoutKnowledge();
      var another = Harnesses.call("a", "act");

      assertThatThrownBy(() -> resolvedIn(run, binding, another))
          .isInstanceOf(IllegalStateException.class);
      assertThat(run.wrongFamily()).isFalse();
    }

    @Test
    void marks_a_run_asked_for_another_family() {
      var binding = bind("returns", ToolContext.class).orElseThrow();
      var other = runWithoutKnowledge();

      assertThatThrownBy(() -> resolvedIn(other, binding))
          .isInstanceOf(IllegalStateException.class);
      assertThat(other.wrongFamily()).isTrue();
    }
  }

  @Nested
  class A_run {

    @Test
    void knows_what_was_known_at_the_start_and_what_it_changed() {
      var run = run();
      var order = new OrderConfirmed("A-1");

      run.establish(order);
      var seen = run.knowledge();
      run.refute(new CustomerVerified());

      assertThat(seen.all()).containsExactly(new CustomerVerified(), order);
      assertThat(run.knowledge().all()).containsExactly(order);
    }

    @Test
    void takes_no_null() {
      var run = run();

      assertThatThrownBy(() -> run.establish(null)).isInstanceOf(NullPointerException.class);
      assertThatThrownBy(() -> run.refute(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void takes_no_change_once_its_tool_has_returned() {
      var run = run();
      var fact = new CustomerVerified();
      run.call(() -> DONE);

      assertThatThrownBy(() -> run.establish(fact)).isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> run.refute(fact)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void takes_no_change_once_its_tool_has_thrown() {
      var run = run();
      var fact = new CustomerVerified();
      var failure = new IllegalArgumentException("no");

      assertThatThrownBy(() ->
              run.call(() -> {
                throw failure;
              }))
          .isSameAs(failure);
      assertThatThrownBy(() -> run.establish(fact)).isInstanceOf(IllegalStateException.class);
    }
  }
}
