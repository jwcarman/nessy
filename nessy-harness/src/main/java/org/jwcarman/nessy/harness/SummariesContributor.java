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
import org.jwcarman.varve.Section;

/** Says what a model is told about the turns that are not shown to it. */
public interface SummariesContributor {

  /**
   * @param past every finished turn of the agent
   * @return the summaries to show, oldest first
   */
  List<Section> summaries(PastTurns past);

  /**
   * Called after a turn has ended, outside any transaction, where a summary may be written. It may
   * take as long as one attempt at a model call may, 10 minutes. It never delays the agent: the
   * next turn may start before it is done.
   *
   * <p>At most five calls run at once for an agent type on one server, and the others wait. It runs
   * one at a time for an agent, on all servers together. If turns end while it runs, it runs once
   * more afterwards, and not once for each. The one exception is a call that ran out of time and
   * does not stop: it may still be running when the next one starts.
   *
   * <p>It is tried once. If it throws, or its server dies, a warning is logged and the next turn's
   * end is the next chance. So look at everything that is due, not only at the turn that just
   * ended.
   *
   * @param past every finished turn of the agent, the one that just ended included unless it was
   *     refused
   */
  default void afterTurn(PastTurns past) {}
}
