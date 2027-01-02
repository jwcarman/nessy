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

import java.util.List;
import java.util.Objects;
import org.jwcarman.nessy.api.tool.ToolName;

/**
 * The path a completed turn took: the rounds of tool calls it made, what each call came to, and how
 * the turn ended.
 *
 * <p>Every value that belongs to one execution is left out: the arguments and results of the calls,
 * the answer, which customer was looked up, how long it took and what it cost. So are retries of
 * the model. It does name the tools.
 *
 * <p>The order of the calls within a round says nothing, because the model asks for them together.
 * The order of the rounds does. Two turns whose rounds hold the same calls in another order have
 * the same {@link Fingerprint}.
 *
 * @param rounds the rounds of tool calls in the order they ran; empty for a turn that made no call
 * @param outcome how the turn ended
 * @param fingerprint the digest of the path
 */
public record Trajectory(List<Round> rounds, TurnOutcome outcome, Fingerprint fingerprint) {

  public Trajectory {
    rounds = List.copyOf(rounds);
    Objects.requireNonNull(outcome, "outcome must not be null");
    Objects.requireNonNull(fingerprint, "fingerprint must not be null");
  }

  /**
   * The calls the model asked for together. Their order says nothing.
   *
   * @param calls the calls of the round, never empty; a tool called twice is there twice
   */
  public record Round(List<Call> calls) {

    public Round {
      calls = List.copyOf(calls);
      if (calls.isEmpty()) {
        throw new IllegalArgumentException("a round has at least one call");
      }
    }
  }

  /**
   * One call of a tool and what it came to.
   *
   * @param tool the name the model called
   * @param outcome what the call came to
   */
  public record Call(ToolName tool, CallOutcome outcome) {

    public Call {
      Objects.requireNonNull(tool, "tool must not be null");
      Objects.requireNonNull(outcome, "outcome must not be null");
    }
  }

  /** What a settled call came to, as far as the model can tell. */
  public enum CallOutcome {
    /** The tool ran and gave a result. */
    SUCCESS,
    /** The tool did not give a result: it threw, took too long, or could not be run. */
    FAILED,
    /** The call was not allowed. */
    DENIED
  }
}
