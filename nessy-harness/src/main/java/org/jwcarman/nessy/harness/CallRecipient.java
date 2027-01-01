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

import java.util.UUID;
import org.jwcarman.codec.Codec;

/**
 * The recipient of a subagent's outcome: the parent's call, named by the parent's agent type and
 * the call's idempotency key.
 */
record CallRecipient(String agentType, UUID key) {

  /** No application's recipient is stored under this, as it is not the name of a class. */
  static final String TYPE = "(call)";

  private static final Codec<CallRecipient> CODEC = StoredJson.CODECS.create(CallRecipient.class);

  StoredRecipient stored() {
    return new StoredRecipient(TYPE, CODEC.encode(this));
  }

  /**
   * @throws IllegalStateException if what is stored is not a call
   */
  static CallRecipient read(StoredRecipient stored) {
    if (!TYPE.equals(stored.type())) {
      throw new IllegalStateException("the recipient is not a call");
    }
    return CODEC.decode(stored.body());
  }
}
