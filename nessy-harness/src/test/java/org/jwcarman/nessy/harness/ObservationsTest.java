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
import static org.awaitility.Awaitility.await;
import static org.jwcarman.nessy.harness.Harnesses.LIMIT;
import static org.jwcarman.nessy.harness.Harnesses.OPTIONS;
import static org.jwcarman.nessy.harness.Harnesses.call;
import static org.jwcarman.nessy.harness.Harnesses.callingThenAnswering;

import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.tool.Tool;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class ObservationsTest {

  private static final String TOOL_CALL = "gen_ai.execute_tool.duration";

  /** Keeps every observation once it has stopped. */
  private static final class Reported implements ObservationHandler<Observation.Context> {

    private final List<Observation.Context> stopped = new CopyOnWriteArrayList<>();

    @Override
    public boolean supportsContext(Observation.Context context) {
      return true;
    }

    @Override
    public void onStop(Observation.Context context) {
      stopped.add(context);
    }

    List<Observation.Context> named(String name) {
      return stopped.stream().filter(one -> name.equals(one.getName())).toList();
    }
  }

  private final HarnessFactory factory = Harnesses.factory();
  private final Harnesses.Turns turns = new Harnesses.Turns();
  private final Reported reported = new Reported();
  private final AgentId agent = AgentId.random();
  private final AgentType type = Harnesses.freshType();

  @AfterEach
  void close() {
    factory.close();
  }

  private ObservationRegistry registry() {
    var registry = ObservationRegistry.create();
    registry.observationConfig().observationHandler(reported);
    return registry;
  }

  private void takeATurnCalling(Tool tool) {
    var harness =
        factory
            .harness(type.value())
            .input(String.class)
            .instructions("You help.")
            .inference(
                new ScriptedModel(callingThenAnswering(call("1", tool.descriptor().name()))),
                OPTIONS)
            .tool(tool, Approver.allow())
            .listener(turns.of(factory, type))
            .build();
    harness.tell(agent, "go");
    turns.atLeast(1);
  }

  private static String tag(Observation.Context context, String key) {
    KeyValue value = context.getLowCardinalityKeyValue(key);
    return Objects.requireNonNull(value, key).getValue();
  }

  private List<String> stateMachines(String name) {
    return reported.named(name).stream().map(one -> tag(one, "pawl.state.machine")).toList();
  }

  @Nested
  class With_a_registry {

    @Test
    void a_turn_reports_the_agents_commands_and_tasks() {
      factory.observations(registry());

      takeATurnCalling(Harnesses.echo("lookup"));

      // An observation stops after what its task did is saved, which is after the turn ends.
      await()
          .atMost(LIMIT)
          .untilAsserted(() -> {
            assertThat(stateMachines("pawl.tell")).contains(type.value());
            assertThat(stateMachines("pawl.task")).contains(type.value());
          });
    }

    @Test
    void a_tool_call_is_reported_with_the_name_of_the_tool() {
      factory.observations(registry());

      takeATurnCalling(Harnesses.echo("lookup"));

      assertThat(reported.named(TOOL_CALL))
          .singleElement()
          .satisfies(one -> {
            assertThat(tag(one, "gen_ai.tool.name")).isEqualTo("lookup");
            assertThat(one.getLowCardinalityKeyValue("error.type")).isNull();
          });
    }

    @Test
    void a_tool_that_fails_has_an_error_type() {
      factory.observations(registry());

      takeATurnCalling(Harnesses.tool("lookup", asked -> ToolResult.failed(asked, "no")));

      assertThat(reported.named(TOOL_CALL))
          .singleElement()
          .satisfies(one -> assertThat(tag(one, "error.type")).isEqualTo("_OTHER"));
    }
  }

  @Nested
  class Without_a_registry {

    @Test
    void the_same_turn_ends_with_its_answer() {
      takeATurnCalling(Harnesses.echo("lookup"));

      assertThat(turns.atLeast(1).getFirst().exchanges()).hasSize(1);
      assertThat(reported.stopped).isEmpty();
    }
  }

  @Nested
  class Setting_the_registry {

    @Test
    void gives_back_the_factory() {
      assertThat(factory.observations(registry())).isSameAs(factory);
    }

    @Test
    void is_refused_once_a_harness_has_been_begun() {
      factory.harness(type.value());
      var registry = registry();

      assertThatThrownBy(() -> factory.observations(registry))
          .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void is_refused_with_no_registry() {
      assertThatThrownBy(() -> factory.observations(null)).isInstanceOf(NullPointerException.class);
    }
  }
}
