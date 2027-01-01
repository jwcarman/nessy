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

import java.util.Optional;
import java.util.function.Function;
import org.jwcarman.varve.Schema;

/**
 * How the answer of an agent that answers a type is made from what its model wrote.
 *
 * @param schema the shape the model is given, if the answer is not plain text
 * @param reading makes the answer, and throws {@link IllegalArgumentException} if what was written
 *     does not fit, saying why
 */
record AnswerReading<O>(Optional<Schema> schema, Function<String, O> reading) {

  /**
   * @throws IllegalArgumentException if the type cannot be described
   */
  static <O> AnswerReading<O> of(Class<O> type) {
    if (type == String.class) {
      return new AnswerReading<>(Optional.empty(), type::cast);
    }
    var shape = JsonShape.of(type);
    return new AnswerReading<>(Optional.of(shape.schema()), shape::read);
  }

  AskOutcome<O> outcome(StoredAnswer stored) {
    return switch (stored.kind()) {
      case ANSWERED -> answered(stored);
      case REFUSED -> new AskOutcome.Refused<>(stored.body(), stored.stats());
      case FAILED -> new AskOutcome.Failed<>(stored.body(), stored.stats());
    };
  }

  /** The answer is read each time it is looked at, from what the model wrote. */
  private AskOutcome<O> answered(StoredAnswer stored) {
    try {
      return new AskOutcome.Answered<>(reading.apply(stored.body()), stored.stats());
    } catch (IllegalArgumentException e) {
      return new AskOutcome.Failed<>("the answer did not fit: " + e.getMessage(), stored.stats());
    }
  }
}
