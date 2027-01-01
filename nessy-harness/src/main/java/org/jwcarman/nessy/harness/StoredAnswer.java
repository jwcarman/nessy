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

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;
import org.jwcarman.codec.Codec;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.TurnStats;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.core.TurnTally;
import org.jwcarman.varve.Block;

/**
 * What a turn came to, for whoever is to hear of it. A slot holds it as a string, written and read
 * here.
 *
 * @param body the answer's text, the category of a refusal, or why there is no answer
 */
record StoredAnswer(Kind kind, String body, TurnStats stats) {

  enum Kind {
    ANSWERED,
    REFUSED,
    FAILED
  }

  private static final String CUT_OFF = "the answer was cut off";

  private static final Codec<StoredAnswer> CODEC = StoredJson.CODECS.create(StoredAnswer.class);

  /**
   * @param events everything that happened to the agent
   * @throws IllegalStateException if the turn is not over
   */
  static StoredAnswer of(AgentId agentId, TurnId turn, List<AgentEvent> events, Contents contents) {
    var stats = TurnTally.of(events, turn);
    for (AgentEvent event : events) {
      switch (event) {
        case AgentEvent.InferenceAnswered answered when answered.turn().equals(turn) -> {
          return answered.truncated()
              ? new StoredAnswer(Kind.FAILED, CUT_OFF, stats)
              : new StoredAnswer(Kind.ANSWERED, text(agentId, answered.answer(), contents), stats);
        }
        case AgentEvent.InferenceRefused refused when refused.turn().equals(turn) -> {
          return new StoredAnswer(Kind.REFUSED, refused.category(), stats);
        }
        case AgentEvent.InferenceFailed failed when failed.turn().equals(turn) -> {
          return new StoredAnswer(Kind.FAILED, failed.failure().reason(), stats);
        }
        case AgentEvent.TurnStopped stopped when stopped.turn().equals(turn) -> {
          return new StoredAnswer(Kind.FAILED, stopped.reason(), stats);
        }
        default -> {
          // Not how this turn ended.
        }
      }
    }
    throw new IllegalStateException("turn " + turn + " is not over");
  }

  static StoredAnswer read(String written) {
    return CODEC.decode(written.getBytes(StandardCharsets.UTF_8));
  }

  String written() {
    return new String(CODEC.encode(this), StandardCharsets.UTF_8);
  }

  private static String text(AgentId agentId, PayloadRef answer, Contents contents) {
    return contents.get(agentId, List.of(answer)).get(answer).stream()
        .filter(Block.Text.class::isInstance)
        .map(block -> ((Block.Text) block).text())
        .collect(Collectors.joining());
  }
}
