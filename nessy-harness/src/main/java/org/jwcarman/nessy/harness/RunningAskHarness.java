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

import java.util.Objects;
import org.jwcarman.nessy.api.AgentId;

/** One kind of agent that is asked. */
final class RunningAskHarness<I, O, R> implements AskHarness<I, O, R> {

  private final RunningTellHarness<I> agents;
  private final RecordFamily<R> recipients;

  RunningAskHarness(RunningTellHarness<I> agents, RecordFamily<R> recipients) {
    this.agents = agents;
    this.recipients = recipients;
  }

  @Override
  public void ask(AgentId agentId, I input, R recipient) {
    Objects.requireNonNull(recipient, "recipient");
    // Written first, so that one that cannot be read back is refused before anything is saved.
    var stored = new StoredRecipient(recipients.nameOf(recipient), recipients.write(recipient));
    agents.saveOwed(agentId, input, stored);
  }

  RunningTellHarness<I> agents() {
    return agents;
  }
}
