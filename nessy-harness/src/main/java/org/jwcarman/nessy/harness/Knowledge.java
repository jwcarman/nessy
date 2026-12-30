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

/**
 * What is established about an agent now, oldest first. It can only be read.
 *
 * @param <F> the sealed family of the agent's facts
 */
public interface Knowledge<F> {

  /** Every fact, oldest first. */
  List<F> all();

  /** Every fact of one type, oldest first. */
  <T extends F> List<T> all(Class<T> type);

  /** The newest fact of one type, if there is one. */
  <T extends F> Optional<T> latest(Class<T> type);

  /** Whether there is a fact of this type. */
  boolean has(Class<? extends F> type);
}
