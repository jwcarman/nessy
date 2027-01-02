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
import java.util.function.Supplier;
import org.jwcarman.codec.Codec;
import org.jwcarman.codec.TransientCodecException;

/**
 * The records of one kind that are saved and read back: an agent's family of facts, or what its
 * asks may name as a recipient. What is written is all there is: the name of a record is inside it,
 * as {@link StoredJson} says. They are read strictly, and one that does not read back equal is
 * refused.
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

  private final Class<F> type;
  private final String noun;
  private final Codec<F> codec;

  private RecordFamily(Class<F> type, String noun, Codec<F> codec) {
    this.type = type;
    this.noun = noun;
    this.codec = codec;
  }

  /**
   * A family of facts.
   *
   * @throws IllegalArgumentException if the type is not sealed or permits anything but records, or
   *     does not name them as {@link StoredJson#namedRecords} asks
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
   * @throws IllegalArgumentException if the type is neither, or is an interface that does not name
   *     its records as {@link StoredJson#namedRecords} asks
   */
  static <F> RecordFamily<F> recipients(Class<F> type) {
    Objects.requireNonNull(type, "type");
    if (type.isRecord()) {
      return new RecordFamily<>(type, "recipient", StoredJson.oneRecord(type));
    }
    if (!type.isInterface() || !type.isSealed()) {
      throw new IllegalArgumentException(
          type.getName() + " is neither a record nor a sealed interface of records");
    }
    return permitted(type, "recipient");
  }

  private static <F> RecordFamily<F> permitted(Class<F> type, String noun) {
    for (Class<?> permitted : type.getPermittedSubclasses()) {
      if (!permitted.isRecord()) {
        throw new IllegalArgumentException(permitted.getName() + " is not a record");
      }
    }
    return new RecordFamily<>(type, noun, StoredJson.namedRecords(type));
  }

  Class<F> type() {
    return type;
  }

  /**
   * @throws IllegalArgumentException unless what is read back is equal to the record
   */
  byte[] write(F record) {
    F cast = type.cast(record);
    String refusal =
        "a " + cast.getClass().getSimpleName() + " does not read back equal to what was written";
    byte[] body;
    F read;
    try {
      body = codec.encode(cast);
      read = codec.decode(body);
    } catch (RuntimeException e) {
      // The cause is left off: its message may quote the record.
      throw new IllegalArgumentException(refusal + ": " + e.getClass().getSimpleName());
    }
    if (!cast.equals(read)) {
      throw new IllegalArgumentException(refusal);
    }
    return body;
  }

  /**
   * @throws UnreadableRecord if the body is not one of these records
   */
  F read(byte[] body) {
    return read(() -> body);
  }

  /**
   * @param body gives what was written down, which may have to be decrypted first
   * @throws UnreadableRecord if it cannot be given, or is not one of these records
   * @throws TransientCodecException if it cannot be given for the moment
   */
  F read(Supplier<byte[]> body) {
    F read;
    try {
      read = codec.decode(body.get());
    } catch (RuntimeException e) {
      if (Failures.isA(e, TransientCodecException.class)) {
        throw e;
      }
      // The cause is left off: its message may quote what was stored.
      throw new UnreadableRecord(
          noun,
          "a stored "
              + type.getSimpleName()
              + " could not be read: "
              + e.getClass().getSimpleName());
    }
    if (read == null) {
      throw new UnreadableRecord(noun, "a stored " + type.getSimpleName() + " holds null");
    }
    return read;
  }
}
