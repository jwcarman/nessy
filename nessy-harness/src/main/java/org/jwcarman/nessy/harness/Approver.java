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

/**
 * Says whether a tool call may be made.
 *
 * <p>It may be asked about one call more than once. One that needs a person returns {@link
 * Awaited#deferred()}, and the answer comes through {@link Replies}. One that throws is asked
 * again.
 */
@FunctionalInterface
public interface Approver {

  Awaited<ApprovalResult> approve(ApprovalRequest request);

  /** Every call may be made. */
  static Approver allow() {
    return request -> Awaited.ready(ApprovalResult.approved());
  }
}
