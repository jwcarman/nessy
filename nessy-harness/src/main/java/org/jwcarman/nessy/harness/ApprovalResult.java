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

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import java.util.Objects;
import java.util.Optional;

/** Whether a tool call may be made. */
@JsonTypeInfo(use = JsonTypeInfo.Id.SIMPLE_NAME)
public sealed interface ApprovalResult {

  /** Who said so, if it was somebody. */
  Optional<String> decidedBy();

  record Approved(Optional<String> decidedBy) implements ApprovalResult {
    public Approved {
      Objects.requireNonNull(decidedBy, "decidedBy");
    }
  }

  /**
   * @param reason the model reads this
   */
  record Denied(String reason, Optional<String> decidedBy) implements ApprovalResult {
    public Denied {
      Objects.requireNonNull(reason, "reason");
      Objects.requireNonNull(decidedBy, "decidedBy");
    }
  }

  static ApprovalResult approved() {
    return new Approved(Optional.empty());
  }

  static ApprovalResult approvedBy(String decidedBy) {
    return new Approved(Optional.of(decidedBy));
  }

  static ApprovalResult denied(String reason) {
    return new Denied(reason, Optional.empty());
  }

  static ApprovalResult deniedBy(String reason, String decidedBy) {
    return new Denied(reason, Optional.of(decidedBy));
  }
}
