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
package org.jwcarman.nessy.summaries;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import org.jwcarman.codec.BoundCodecFactory;
import org.jwcarman.codec.Codec;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.harness.PastTurn;
import org.jwcarman.nessy.harness.PastTurns;
import org.jwcarman.nessy.harness.Saved;
import org.jwcarman.varve.Turn;

/** A past made up by a test: turns numbered from 1, and what the last call was told. */
record Pasts(
    AgentType agentType,
    AgentId agentId,
    List<PastTurn> turns,
    Optional<TurnId> shownFrom,
    OptionalInt lastInput)
    implements PastTurns {

  /** A turn whose words say which it is. */
  record Numbered(TurnId id, OptionalInt tokens) implements PastTurn {

    @Override
    public Turn turn() {
      return Turn.of("turn " + id.value()).ended(new Turn.Result.Failed());
    }

    @Override
    public PastTurn showing(Turn instead) {
      throw new UnsupportedOperationException("no test shows a turn differently");
    }
  }

  /** A turn with these words, which the vendor counted at this many tokens, if it counted. */
  record Worded(TurnId id, OptionalInt tokens, Turn turn) implements PastTurn {

    @Override
    public PastTurn showing(Turn instead) {
      throw new UnsupportedOperationException("no test shows a turn differently");
    }
  }

  /** A turn that says when it is read. */
  record Watched(PastTurn watched, Runnable reading) implements PastTurn {

    @Override
    public TurnId id() {
      return watched.id();
    }

    @Override
    public OptionalInt tokens() {
      return watched.tokens();
    }

    @Override
    public Turn turn() {
      reading.run();
      return watched.turn();
    }

    @Override
    public PastTurn showing(Turn instead) {
      throw new UnsupportedOperationException("no test shows a turn differently");
    }
  }

  static PastTurn turn(long number, int tokens) {
    return new Numbered(TurnId.of(number), OptionalInt.of(tokens));
  }

  static PastTurn unsized(long number) {
    return new Numbered(TurnId.of(number), OptionalInt.empty());
  }

  /** Turns of these sizes, of an agent of its own, before its first call. */
  static Pasts of(int... sizes) {
    return new Pasts(
        new AgentType("agent-" + UUID.randomUUID()),
        AgentId.random(),
        IntStream.range(0, sizes.length).mapToObj(i -> turn(i + 1L, sizes[i])).toList(),
        Optional.empty(),
        OptionalInt.empty());
  }

  static Pasts of(int count, int size) {
    var sizes = new int[count];
    Arrays.fill(sizes, size);
    return of(sizes);
  }

  Pasts with(List<PastTurn> others) {
    return new Pasts(agentType, agentId, others, shownFrom, lastInput);
  }

  /** The last call showed the past from this turn on, and was this big. */
  Pasts called(long from, int size) {
    return new Pasts(agentType, agentId, turns, Optional.of(TurnId.of(from)), OptionalInt.of(size));
  }

  /** The last call showed the past from this turn on, and no size was ever reported. */
  Pasts calledUnsized(long from) {
    return new Pasts(agentType, agentId, turns, Optional.of(TurnId.of(from)), OptionalInt.empty());
  }

  static List<Long> numbers(List<PastTurn> turns) {
    return turns.stream().map(turn -> turn.id().value()).toList();
  }

  static List<Long> range(long from, long through) {
    return LongStream.rangeClosed(from, through).boxed().toList();
  }

  /** No encryption: what is saved is what was written down. */
  static final BoundCodecFactory<Saved, byte[]> AS_WRITTEN =
      saved ->
          new Codec<>() {
            @Override
            public byte[] encode(byte[] value) {
              return value;
            }

            @Override
            public byte[] decode(byte[] bytes) {
              return bytes;
            }
          };

  @Override
  public BoundCodecFactory<Saved, byte[]> encryption() {
    return AS_WRITTEN;
  }

  @Override
  public List<PastTurn> last(int count) {
    return turns.subList(Math.max(0, turns.size() - count), turns.size());
  }
}
