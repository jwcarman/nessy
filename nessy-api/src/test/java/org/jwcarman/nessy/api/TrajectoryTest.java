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
package org.jwcarman.nessy.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.jwcarman.nessy.api.Trajectory.Call;
import org.jwcarman.nessy.api.Trajectory.CallOutcome;
import org.jwcarman.nessy.api.Trajectory.Round;
import org.jwcarman.nessy.api.tool.ToolName;
import tools.jackson.databind.json.JsonMapper;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class TrajectoryTest {

  private static final Fingerprint FINGERPRINT = new Fingerprint((short) 1, "a".repeat(64));
  private static final Call LOOKUP = new Call(ToolName.of("lookup"), CallOutcome.SUCCESS);
  private static final Call SEND = new Call(ToolName.of("send"), CallOutcome.DENIED);

  @Test
  void a_trajectory_keeps_its_own_copy_of_the_rounds() {
    List<Call> calls = new ArrayList<>(List.of(LOOKUP));
    List<Round> rounds = new ArrayList<>(List.of(new Round(calls)));
    Trajectory trajectory = new Trajectory(rounds, TurnOutcome.ANSWERED, FINGERPRINT);

    calls.add(SEND);
    rounds.clear();

    assertThat(trajectory.rounds()).containsExactly(new Round(List.of(LOOKUP)));
  }

  @Test
  void a_round_without_a_call_is_refused() {
    List<Call> none = List.of();

    assertThatThrownBy(() -> new Round(none)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void a_trajectory_may_have_no_rounds() {
    Trajectory trajectory = new Trajectory(List.of(), TurnOutcome.FAILED, FINGERPRINT);

    assertThat(trajectory.rounds()).isEmpty();
  }

  @Test
  void a_trajectory_is_written_to_json_and_read_back() {
    Trajectory trajectory =
        new Trajectory(
            List.of(new Round(List.of(LOOKUP, SEND)), new Round(List.of(LOOKUP))),
            TurnOutcome.ANSWERED,
            FINGERPRINT);
    JsonMapper mapper = JsonMapper.builder().build();

    String json = mapper.writeValueAsString(trajectory);

    assertThat(mapper.readValue(json, Trajectory.class)).isEqualTo(trajectory);
  }

  @Test
  void a_turn_ends_in_one_of_five_ways() {
    assertThat(TurnOutcome.values())
        .containsExactly(
            TurnOutcome.ANSWERED,
            TurnOutcome.TRUNCATED,
            TurnOutcome.REFUSED,
            TurnOutcome.FAILED,
            TurnOutcome.STOPPED);
  }
}
