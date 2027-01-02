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
import java.util.Objects;
import org.jwcarman.codec.Codec;

/**
 * The records of one kind that are saved and read back: an agent's family of facts, or what its
 * asks may name as a recipient. Each is saved under its simple name and read strictly, and one that
 * does not read back equal is refused.
 *
 * @param <F> what they all are
 */
final class RecordFamily<F> {

  /** A stored record that cannot be read. It says which type, and nothing of what was stored. */
  static final class UnreadableRecord extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** What the records of its family are called. */
    private final String noun;

    private UnreadableRecord(String noun, String message) {
      super(message);
      this.noun = noun;
    }

    String noun() {
      return noun;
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
  private final String noun;
  private final Map<String, Member<? extends F>> byName;

  private RecordFamily(Class<F> type, String noun, Map<String, Member<? extends F>> byName) {
    this.type = type;
    this.noun = noun;
    this.byName = Map.copyOf(byName);
  }

  /**
   * A family of facts.
   *
   * @throws IllegalArgumentException if the type is not sealed, permits anything but records, or
   *     has two records of one name
   */
  static <F> RecordFamily<F> facts(Class<F> type) {
    if (!type.isSealed()) {
      throw new IllegalArgumentException(type.getName() + " is not sealed");
    }
    return permitted(type, "fact");
  }

  /**
   * What an ask may name as who hears how it turned out: one record, or a sealed interface of
   * records.
   *
   * @throws IllegalArgumentException if the type is neither, or two of its records have one name
   */
  static <F> RecordFamily<F> recipients(Class<F> type) {
    Objects.requireNonNull(type, "type");
    if (type.isRecord()) {
      return new RecordFamily<>(type, "recipient", Map.of(type.getSimpleName(), Member.of(type)));
    }
    if (!type.isInterface() || !type.isSealed()) {
      throw new IllegalArgumentException(
          type.getName() + " is neither a record nor a sealed interface of records");
    }
    return permitted(type, "recipient");
  }

  private static <F> RecordFamily<F> permitted(Class<F> type, String noun) {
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
    return new RecordFamily<>(type, noun, byName);
  }

  Class<F> type() {
    return type;
  }

  String nameOf(F record) {
    return record.getClass().getSimpleName();
  }

  /**
   * @throws IllegalArgumentException unless what is read back is equal to the record
   */
  byte[] write(F record) {
    return byName.get(nameOf(record)).write(record);
  }

  /**
   * @throws UnreadableRecord if there is no record of that name, or the body is not one
   */
  F read(String name, byte[] body) {
    Member<? extends F> member = byName.get(name);
    if (member == null) {
      throw new UnreadableRecord(noun, type.getSimpleName() + " has no " + noun + " named " + name);
    }
    F read;
    try {
      read = member.codec().decode(body);
    } catch (RuntimeException e) {
      // The cause is left off: its message may quote what was stored.
      throw new UnreadableRecord(
          noun, "a stored " + name + " could not be read: " + e.getClass().getSimpleName());
    }
    if (read == null) {
      throw new UnreadableRecord(noun, "a stored " + name + " holds null");
    }
    return read;
  }
}
