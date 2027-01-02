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
import java.util.Optional;
import java.util.OptionalInt;
import org.jwcarman.codec.BoundCodecFactory;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;

/**
 * The past of one agent, as a contributor reads it. It holds the finished turns, but for those that
 * the model refused or that failed for good.
 */
public interface PastTurns {

  AgentType agentType();

  AgentId agentId();

  /** Every finished turn, oldest first. */
  List<PastTurn> turns();

  /**
   * @param count how many, which is not negative
   * @return the newest {@code count} finished turns, oldest first, or all of them when there are
   *     fewer
   */
  List<PastTurn> last(int count);

  /**
   * The oldest turn of the last unbroken stretch of turns shown in the model call that {@link
   * #lastInput} is the size of, or in the last call of all where that is empty. A turn that was
   * left out breaks a stretch. One that was refused, failed for good or is not over does not. A
   * call that showed no past began with its own turn. Empty before the agent's first call.
   */
  Optional<TurnId> shownFrom();

  /**
   * How big the vendor said the last call was that the model answered or asked for actions in, or
   * that had its size reported. A call that failed with no size is passed over, and so is every
   * call of a turn that was refused or failed for good. Empty when that call has no reported size,
   * or there is no such call: turns are then to be counted.
   */
  OptionalInt lastInput();

  /**
   * What encrypts what is saved about this agent, as {@link HarnessConfig#encryption} set it for
   * its type, and one that changes nothing where none is set. What a contributor saves about the
   * agent is written with it, each value under the {@link Saved} that it belongs to, so that it is
   * no use anywhere else.
   */
  BoundCodecFactory<Saved, byte[]> encryption();
}
