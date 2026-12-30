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

/**
 * The knowledge of one kind of agent.
 *
 * @param <I> what its agents are told
 * @param <F> its family of facts
 */
public final class KnowledgeConfig<I, F> {

  final FactFamily<F> family;

  KnowledgeConfig(Class<F> type) {
    this.family = FactFamily.of(type);
  }
}
