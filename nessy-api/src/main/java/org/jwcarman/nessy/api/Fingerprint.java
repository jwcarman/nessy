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
package org.jwcarman.nessy.api;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * The digest of a {@link Trajectory}: a versioned SHA-256 of the path a turn took, so that two
 * turns that followed the same path carry the same hash.
 *
 * <p>The digest is meaningful only under its version: another version may count or encode
 * differently, and a comparison across versions says nothing.
 *
 * @param version the canonicalization version the hash was computed under
 * @param hash the digest as 64 lowercase hexadecimal characters
 */
public record Fingerprint(short version, String hash) {

  private static final Pattern HEX_64 = Pattern.compile("[0-9a-f]{64}");

  public Fingerprint {
    Objects.requireNonNull(hash, "hash must not be null");
    if (!HEX_64.matcher(hash).matches()) {
      throw new IllegalArgumentException(
          "a fingerprint hash is 64 lowercase hex characters, not '" + hash + "'");
    }
  }
}
