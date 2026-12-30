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

import java.util.HashMap;
import java.util.Map;
import org.jwcarman.codec.Codec;

/** The records of one sealed family of facts, and how each is written down. */
final class FactFamily<F> {

  /** A stored fact that cannot be read. It says which type, and nothing of what was stored. */
  static final class UnreadableFact extends RuntimeException {

    private UnreadableFact(String message) {
      super(message);
    }
  }

  private record Member<R>(Class<R> type, Codec<R> codec) {

    static <R> Member<R> of(Class<R> type) {
      return new Member<>(type, StoredJson.FACTS.create(type));
    }

    /** The body, or an exception if it does not read back equal. */
    byte[] write(Object fact) {
      R record = type.cast(fact);
      String refusal =
          "a " + type.getSimpleName() + " does not read back equal to what was written";
      byte[] body;
      R read;
      try {
        body = codec.encode(record);
        read = codec.decode(body);
      } catch (RuntimeException e) {
        // The cause is left off: its message may quote the fact.
        throw new IllegalArgumentException(refusal + ": " + e.getClass().getSimpleName());
      }
      if (!record.equals(read)) {
        throw new IllegalArgumentException(refusal);
      }
      return body;
    }
  }

  private final Class<F> type;
  private final Map<String, Member<? extends F>> byName;

  private FactFamily(Class<F> type, Map<String, Member<? extends F>> byName) {
    this.type = type;
    this.byName = Map.copyOf(byName);
  }

  /**
   * @throws IllegalArgumentException if the type is not sealed, permits anything but records, or
   *     has two records of one name
   */
  static <F> FactFamily<F> of(Class<F> type) {
    if (!type.isSealed()) {
      throw new IllegalArgumentException(type.getName() + " is not sealed");
    }
    Map<String, Member<? extends F>> byName = new HashMap<>();
    for (Class<?> permitted : type.getPermittedSubclasses()) {
      if (!permitted.isRecord()) {
        throw new IllegalArgumentException(permitted.getName() + " is not a record");
      }
      Member<? extends F> member = Member.of(permitted.asSubclass(type));
      if (byName.put(permitted.getSimpleName(), member) != null) {
        throw new IllegalArgumentException(
            type.getName() + " has two records named " + permitted.getSimpleName());
      }
    }
    return new FactFamily<>(type, byName);
  }

  Class<F> type() {
    return type;
  }

  String nameOf(F fact) {
    return fact.getClass().getSimpleName();
  }

  /**
   * @throws IllegalArgumentException unless what is read back is equal to the fact
   */
  byte[] write(F fact) {
    return byName.get(nameOf(fact)).write(fact);
  }

  /**
   * The fact as it is now, read back from what would be written, so that nothing done to the one
   * given changes it.
   *
   * @throws IllegalArgumentException unless what is read back is equal to the fact
   */
  F copy(F fact) {
    return read(nameOf(fact), write(fact));
  }

  /**
   * @throws UnreadableFact if there is no record of that name, or the body is not one
   */
  F read(String name, byte[] body) {
    Member<? extends F> member = byName.get(name);
    if (member == null) {
      throw new UnreadableFact(type.getSimpleName() + " has no fact named " + name);
    }
    F fact;
    try {
      fact = member.codec().decode(body);
    } catch (RuntimeException e) {
      // The cause is left off: its message may quote what was stored.
      throw new UnreadableFact(
          "a stored " + name + " could not be read: " + e.getClass().getSimpleName());
    }
    if (fact == null) {
      throw new UnreadableFact("a stored " + name + " holds null");
    }
    return fact;
  }
}
