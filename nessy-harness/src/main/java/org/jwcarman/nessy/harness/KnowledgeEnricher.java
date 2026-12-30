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

import org.jwcarman.nessy.api.tool.ApprovalRequest;

/**
 * Adds evidence to an approval request from what is known, before the approver is asked. It adds
 * and never decides. If it throws, the request is tried three times and then the call is not
 * approved.
 *
 * @param <F> the sealed family of the agent's facts
 */
@FunctionalInterface
public interface KnowledgeEnricher<F> {

  /**
   * @param request the request that the approver will be given
   * @param context the agent that is asking, its turn, and what is known
   */
  void enrich(ApprovalRequest request, AgentContext<F> context);
}
