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

import java.time.Instant;
import java.util.List;
import org.jwcarman.nessy.api.Trajectory;
import org.jwcarman.nessy.api.TurnOutcome;
import org.jwcarman.nessy.api.tool.ToolName;
import org.jwcarman.nessy.engine.core.TurnTrajectory;

/** The paths that tests expect to hear. */
final class Paths {

  private Paths() {}

  static Trajectory.Call ok(String tool) {
    return new Trajectory.Call(ToolName.of(tool), Trajectory.CallOutcome.SUCCESS);
  }

  static Trajectory.Call failedCall(String tool) {
    return new Trajectory.Call(ToolName.of(tool), Trajectory.CallOutcome.FAILED);
  }

  static Trajectory.Call deniedCall(String tool) {
    return new Trajectory.Call(ToolName.of(tool), Trajectory.CallOutcome.DENIED);
  }

  /** An answered turn of one round, its calls given in the order a path keeps them. */
  static Trajectory answeredAfter(Trajectory.Call... calls) {
    var state = TurnTrajectory.State.opened(Instant.EPOCH, "");
    for (Trajectory.Call call : calls) {
      state = state.settled(call.tool(), TurnTrajectory.CallOutcome.valueOf(call.outcome().name()));
    }
    return new Trajectory(
        List.of(new Trajectory.Round(List.of(calls))),
        TurnOutcome.ANSWERED,
        TurnTrajectory.fingerprint(state.roundClosed(), TurnOutcome.ANSWERED));
  }

  /** An answered turn that made no call. */
  static Trajectory answered() {
    return EndedTurn.withoutCalls(TurnOutcome.ANSWERED);
  }
}
