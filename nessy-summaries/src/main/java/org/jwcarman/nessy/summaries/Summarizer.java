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

import java.util.List;
import org.jwcarman.nessy.harness.PastTurn;

/**
 * Writes the summaries.
 *
 * <p>One that cannot write a summary throws, and a blank or null return counts as a failure too.
 * After a failure the turns stay whole, and the end of a later turn tries again.
 *
 * <p>It is called after a turn, outside any transaction, within the time of one attempt at a model
 * call. It may be called for several agents at once, so it must be thread-safe.
 */
public interface Summarizer {

  /**
   * @param turns a run of finished turns, oldest first
   * @return the record that is shown in place of them
   */
  String summarize(List<PastTurn> turns);

  /**
   * What is returned must be short: at most 2,000 tokens, counted as four characters each. A longer
   * one counts as a failure.
   *
   * @param older earlier summaries, oldest first. The first of them may itself be an earlier fold.
   * @return one shorter record that is shown in place of them
   */
  String fold(List<String> older);
}
