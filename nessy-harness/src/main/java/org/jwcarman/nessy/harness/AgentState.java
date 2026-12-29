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

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import java.util.List;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Turn;

/** Where an agent is. */
@JsonTypeInfo(use = JsonTypeInfo.Id.SIMPLE_NAME)
sealed interface AgentState {

  /** The turns that are over, oldest first. */
  List<Turn> history();

  /**
   * Numbers the model calls, so that an answer to an earlier one can be told apart. It only goes
   * up. While waiting for the model it is the number of the call that is due. After a failed call
   * it is ahead of every call made, until the next one.
   */
  int step();

  /** How many model calls in a row were refused. */
  int refusals();

  record Idle(List<Turn> history, int step, int refusals) implements AgentState {
    public Idle {
      history = List.copyOf(history);
    }
  }

  /**
   * Waiting for the model.
   *
   * @param tries how many have already failed in this round
   */
  record Thinking(List<Turn> history, int step, int refusals, Turn active, int tries)
      implements AgentState {
    public Thinking {
      history = List.copyOf(history);
    }
  }

  /**
   * Waiting for tool calls.
   *
   * @param request everything the model said while asking, in order
   * @param actions one for each call in the request, in order
   */
  record Acting(
      List<Turn> history,
      int step,
      int refusals,
      Turn active,
      List<Block.ToolCallContent> request,
      List<Action> actions)
      implements AgentState {
    public Acting {
      history = List.copyOf(history);
      request = List.copyOf(request);
      actions = List.copyOf(actions);
    }
  }
}
