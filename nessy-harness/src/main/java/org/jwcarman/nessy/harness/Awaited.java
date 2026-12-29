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

/** An answer, or word that it comes later. */
public sealed interface Awaited<T> {

  record Ready<T>(T value) implements Awaited<T> {
    public Ready {
      Objects.requireNonNull(value, "value");
    }
  }

  record Deferred<T>() implements Awaited<T> {}

  static <T> Awaited<T> ready(T value) {
    return new Ready<>(value);
  }

  static <T> Awaited<T> deferred() {
    return new Deferred<>();
  }
}
