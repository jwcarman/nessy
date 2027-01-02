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
import org.jwcarman.nessy.api.Seq;
import org.jwcarman.nessy.api.Trajectory;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.TurnOutcome;
import org.jwcarman.nessy.api.TurnStats;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.nessy.engine.core.TurnTally;
import org.jwcarman.nessy.engine.core.TurnTrajectory;
import org.jwcarman.pawl.Recorded;

/**
 * What a turn that is over did, worked out from its saved events.
 *
 * @param turn the turn
 * @param endingSeq where the event that ended it sits
 * @param arrivedAt when its input arrived
 * @param startedAt when it started
 * @param endedAt when it ended
 * @param label the label its start holds
 * @param trajectory the path it took
 * @param json the path as JSON
 * @param modelCalls how often it called the model, a call that was made again counted each time
 * @param modelRetries how many of those calls failed and were made again
 */
record EndedTurn(
    TurnId turn,
    Seq endingSeq,
    Instant arrivedAt,
    Instant startedAt,
    Instant endedAt,
    String label,
    Trajectory trajectory,
    String json,
    int modelCalls,
    int modelRetries) {

  /**
   * Folds a turn's events as its agent did, up to the one that ends it.
   *
   * @throws IllegalStateException if the history holds no such turn, or it is not over
   */
  static EndedTurn of(List<Recorded<AgentEvent>> history, TurnId turn) {
    AgentState state = AgentState.idle(Seq.NONE);
    var started = false;
    for (Recorded<AgentEvent> recorded : history) {
      var event = recorded.event();
      started =
          started || (event instanceof AgentEvent.TurnStarted start && start.turn().equals(turn));
      if (started) {
        var ending = TurnTrajectory.endingOf(event);
        if (ending.isPresent()) {
          // Only a turn whose model is being asked can end.
          return ended((AgentState.Inferring) state, recorded, ending.get());
        }
        state = state.apply(event);
      }
    }
    throw new IllegalStateException(
        "the history holds no end of turn " + turn.value() + (started ? "" : ", nor its start"));
  }

  /** The path of a turn that made no calls. */
  static Trajectory withoutCalls(TurnOutcome outcome) {
    // Neither the time nor the label is part of a path.
    return path(TurnTrajectory.State.opened(Instant.EPOCH, ""), outcome);
  }

  private static EndedTurn ended(
      AgentState.Inferring state, Recorded<AgentEvent> ending, TurnOutcome outcome) {
    var path = state.trajectory();
    TurnStats stats = TurnTally.after(state.stats(), ending.event());
    return new EndedTurn(
        state.turn(),
        ending.event().seq(),
        path.arrivedAt(),
        stats.startedAt(),
        ending.at(),
        path.label(),
        path(path, outcome),
        TurnTrajectory.json(path, outcome),
        stats.modelCalls(),
        path.retries());
  }

  private static Trajectory path(TurnTrajectory.State state, TurnOutcome outcome) {
    return new Trajectory(
        state.completed().stream().map(EndedTurn::round).toList(),
        outcome,
        TurnTrajectory.fingerprint(state, outcome));
  }

  private static Trajectory.Round round(TurnTrajectory.Round round) {
    return new Trajectory.Round(
        round.entries().stream()
            .map(entry -> new Trajectory.Call(entry.tool(), outcome(entry.outcome())))
            .toList());
  }

  private static Trajectory.CallOutcome outcome(TurnTrajectory.CallOutcome outcome) {
    return switch (outcome) {
      case SUCCESS -> Trajectory.CallOutcome.SUCCESS;
      case FAILED -> Trajectory.CallOutcome.FAILED;
      case DENIED -> Trajectory.CallOutcome.DENIED;
    };
  }
}
