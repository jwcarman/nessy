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

import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;
import org.jwcarman.codec.CodecException;
import org.jwcarman.codec.TransientCodecException;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;

/** What kind of failure something that was read or run met. */
final class Failures {

  private static final int CAUSES = 32;

  private Failures() {}

  /**
   * Whether a failure may not happen next time: it is the database's, or of what is stored and may
   * be readable later, and it says nothing of the data being handled.
   */
  static boolean mayPass(Throwable failure) {
    return Stream.of(
            DataAccessException.class,
            TransactionException.class,
            SQLException.class,
            TransientCodecException.class,
            RecordFamily.UnreadableRecord.class,
            InterruptedException.class)
        .anyMatch(kind -> isA(failure, kind));
  }

  /**
   * The failure of a codec among the failure and its causes. The causes below it can quote what was
   * stored, so where there is one, only what it says itself is reported.
   */
  static Optional<CodecException> codec(Throwable failure) {
    return Stream.iterate(failure, Objects::nonNull, Throwable::getCause)
        .limit(CAUSES)
        .filter(CodecException.class::isInstance)
        .map(CodecException.class::cast)
        .findFirst();
  }

  /** Whether the failure, or one of its causes, is of this kind. */
  static boolean isA(Throwable failure, Class<? extends Throwable> kind) {
    return Stream.iterate(failure, Objects::nonNull, Throwable::getCause)
        .limit(CAUSES)
        .anyMatch(kind::isInstance);
  }
}
