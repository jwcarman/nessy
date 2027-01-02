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

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import org.jwcarman.codec.BoundCodecFactory;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.varve.Turn;

/** An agent's past, out of its events. What was said is read only when a turn is asked for. */
final class StoredPastTurns implements PastTurns {

  /** Ours or not, and whether it is shown differently. */
  record StoredPastTurn(
      StoredPastTurns past, TurnEvents events, OptionalInt tokens, Optional<Turn> instead)
      implements PastTurn {

    @Override
    public TurnId id() {
      return events.id();
    }

    @Override
    public Turn turn() {
      return instead.orElseGet(
          () -> past.transcript.read(past.agentId, List.of(events)).get(events.id()));
    }

    @Override
    public PastTurn showing(Turn other) {
      Objects.requireNonNull(other, "instead must not be null");
      var result =
          other
              .result()
              .orElseThrow(
                  () -> new IllegalArgumentException("a turn of the past must be over: " + id()));
      if (result instanceof Turn.Result.Refused) {
        throw new IllegalArgumentException("a refused turn is never shown: " + id());
      }
      return new StoredPastTurn(past, events, tokens, Optional.of(other));
    }

    /** Which turn it is, and nothing of what was said in it. */
    @Override
    public String toString() {
      return "turn " + id();
    }
  }

  private final AgentType type;
  private final AgentId agentId;
  private final Transcript transcript;
  private final TurnSizes sizes;
  private final List<PastTurn> turns;

  StoredPastTurns(AgentType type, AgentId agentId, List<TurnEvents> turns, Transcript transcript) {
    this.type = type;
    this.agentId = agentId;
    this.transcript = transcript;
    this.sizes = TurnSizes.of(turns);
    this.turns =
        turns.stream()
            .filter(TurnEvents::mayBeShown)
            .<PastTurn>map(turn ->
                new StoredPastTurn(this, turn, sizes.added().get(turn.id()), Optional.empty()))
            .toList();
  }

  @Override
  public AgentType agentType() {
    return type;
  }

  @Override
  public AgentId agentId() {
    return agentId;
  }

  @Override
  public List<PastTurn> turns() {
    return turns;
  }

  @Override
  public List<PastTurn> last(int count) {
    return turns.subList(Math.max(0, turns.size() - count), turns.size());
  }

  @Override
  public Optional<TurnId> shownFrom() {
    return sizes.shownFrom();
  }

  @Override
  public OptionalInt lastInput() {
    return sizes.lastInput();
  }

  @Override
  public BoundCodecFactory<Saved, byte[]> encryption() {
    return transcript.encryption();
  }
}
