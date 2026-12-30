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

/** Knowledge as a list of facts, oldest first. */
record Known<F>(List<F> all) implements Knowledge<F> {

  Known {
    all = List.copyOf(all);
  }

  @Override
  public <T extends F> List<T> all(Class<T> type) {
    return all.stream().filter(type::isInstance).map(type::cast).toList();
  }

  @Override
  public <T extends F> Optional<T> latest(Class<T> type) {
    List<T> ofType = all(type);
    return ofType.isEmpty() ? Optional.empty() : Optional.of(ofType.getLast());
  }

  @Override
  public boolean has(Class<? extends F> type) {
    return all.stream().anyMatch(type::isInstance);
  }
}
