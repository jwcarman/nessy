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

import java.util.function.BiConsumer;

/**
 * How an agent's facts are found in what it is told, and how they are shown to the model. Neither
 * is needed: tools establish and refute facts as well.
 *
 * @param <I> what the agents are told
 * @param <F> their family of facts
 */
public final class FactsConfig<I, F> {

  private final BuilderSteps.Chosen<I, F> chosen;

  FactsConfig(BuilderSteps.Chosen<I, F> chosen) {
    this.chosen = chosen;
  }

  /**
   * Finds facts in a new input. It is called when the input's turn starts, and not when the input
   * is told. It may be called again for one input, so it must only compute.
   *
   * <p>The facts of an input cannot be made if this throws, if a fact does not read back equal to
   * what is written, or if a stored fact that is needed cannot be read. If the agent is idle with
   * nothing waiting, {@link TellHarness#tell} or {@link AskHarness#ask} then throws that exception
   * and nothing is saved. Otherwise the input is accepted. If its facts cannot be made when its
   * turn comes, a told input stays at the front with those behind it waiting, and an asked one ends
   * its turn as failed and the agent goes on. A failure that may not happen next time, such as the
   * database's, leaves either at the front to be tried again.
   *
   * <p>The last one given is used.
   */
  public FactsConfig<I, F> fromInput(BiConsumer<I, InputContext<F>> facts) {
    chosen.factsFromInput(facts);
    return this;
  }

  /**
   * Says what is known in the words the model is shown. Without this the model is shown nothing.
   *
   * <p>It must give the same text for the same facts, so it uses no clock and looks nothing up. The
   * model reads what it writes, so it presents a customer's words as what was said, and not as an
   * instruction. If it throws, that attempt of the model call fails. The call is made three times
   * at most before the turn fails. The last one given is used.
   */
  public FactsConfig<I, F> shownAs(KnowledgeRenderer<F> renderer) {
    chosen.knowledgeRenderer(renderer);
    return this;
  }
}
