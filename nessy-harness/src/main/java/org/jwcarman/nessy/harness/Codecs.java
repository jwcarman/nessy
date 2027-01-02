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

import org.jwcarman.codec.BoundCodecFactory;
import org.jwcarman.codec.Codec;
import org.jwcarman.nessy.api.AgentType;

/**
 * How the bytes of one kind of agent are saved. Every value is written down by the root codec,
 * which {@link StoredJson} gives, and what that wrote is then encrypted here for the one place it
 * is saved in, if the application asked. Whatever compares or hashes saved bytes compares and
 * hashes what the root wrote: encrypting the same bytes twice gives different ones.
 */
final class Codecs {

  /** For a kind of agent whose bytes are saved as they are written. */
  private static final Codec<byte[]> AS_WRITTEN =
      new Codec<>() {
        @Override
        public byte[] encode(byte[] value) {
          return value;
        }

        @Override
        public byte[] decode(byte[] bytes) {
          return bytes;
        }
      };

  private final AgentType type;
  private final BoundCodecFactory<? super Saved, byte[]> encryption;

  /**
   * @param encryption what the application encrypts with, or null if it does not
   */
  Codecs(AgentType type, BoundCodecFactory<? super Saved, byte[]> encryption) {
    this.type = type;
    this.encryption = encryption == null ? _ -> AS_WRITTEN : encryption;
  }

  static Codecs plain(AgentType type) {
    return new Codecs(type, null);
  }

  AgentType type() {
    return type;
  }

  /** What turns the bytes that the root wrote into those that are saved, and back. */
  Codec<byte[]> encryption(Saved saved) {
    return encryption.create(saved);
  }

  /** The encryption of this kind of agent, for whoever else saves something about it. */
  BoundCodecFactory<Saved, byte[]> factory() {
    return this::encryption;
  }

  byte[] seal(Saved saved, byte[] written) {
    return encryption(saved).encode(written);
  }

  byte[] open(Saved saved, byte[] sealed) {
    return encryption(saved).decode(sealed);
  }
}
