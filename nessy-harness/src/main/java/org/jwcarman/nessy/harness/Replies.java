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

/** Where the answers that come later are given. */
public interface Replies {

  /**
   * Answers an approval request. It joins the caller's transaction if there is one.
   *
   * @throws IllegalArgumentException if no harness was made for the agent type
   */
  ReplyOutcome approve(AgentType type, AgentId id, IdempotencyKey key, ApprovalResult result);
}
