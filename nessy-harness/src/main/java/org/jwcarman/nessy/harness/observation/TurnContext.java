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
package org.jwcarman.nessy.harness.observation;

import io.micrometer.common.KeyValues;
import io.micrometer.observation.Observation;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * What the observation of a turn that is over holds beside its key values: its times, its numbers
 * and the approvals a person was waited for. The harness puts them there under these names, which
 * are its own and in no application's code.
 *
 * <p>A key value that is a number or a flag is also held here under its name, as what it is,
 * because Micrometer has only text.
 */
final class TurnContext {

  private static final String STARTED = "nessy.observation.turn.started";
  private static final String ENDED = "nessy.observation.turn.ended";
  private static final String INFERENCE_CALLS = "nessy.observation.turn.inference_calls";
  private static final String TOOL_CALLS = "nessy.observation.turn.tool_calls";
  private static final String APPROVALS = "nessy.observation.turn.approvals";

  private TurnContext() {}

  /** Whether this is the observation of one of Nessy's turns, whatever it is called. */
  static boolean isTurn(Observation.Context context) {
    return context.get(STARTED) != null;
  }

  static Instant started(Observation.Context context) {
    return context.getRequired(STARTED);
  }

  static Instant ended(Observation.Context context) {
    return context.getRequired(ENDED);
  }

  static long inferenceCalls(Observation.Context context) {
    return context.<Long>getRequired(INFERENCE_CALLS);
  }

  static long toolCalls(Observation.Context context) {
    return context.<Long>getRequired(TOOL_CALLS);
  }

  /** The tags of each approval, and how long it was waited for. */
  static List<Map.Entry<KeyValues, Duration>> approvals(Observation.Context context) {
    return context.getRequired(APPROVALS);
  }
}
