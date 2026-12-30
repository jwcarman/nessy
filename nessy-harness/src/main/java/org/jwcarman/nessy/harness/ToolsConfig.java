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

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jwcarman.nessy.api.tool.ApprovalEnricher;
import org.jwcarman.pawl.TaskPolicy;

/** How the tools of one source are used, besides who approves their calls. */
public final class ToolsConfig {

  final List<ApprovalEnricher> enrichers = new ArrayList<>();
  Optional<TaskPolicy> taskPolicy = Optional.empty();

  ToolsConfig() {}

  /**
   * Adds evidence to the approval requests of these tools alone, before the approver is asked. Each
   * one given runs, in order, after every enricher of the harness, those given in {@link
   * TellHarnessConfig#knowledge} included, so it can read what they added. If it throws, the
   * request is tried three times and then the call is not approved.
   *
   * <p>An approver that needs something worked out first, such as the verdict of a policy, can be
   * an enricher too and be given here as well. It cannot add evidence once it is asked.
   */
  public ToolsConfig enricher(ApprovalEnricher enricher) {
    enrichers.add(Objects.requireNonNull(enricher, "enricher"));
    return this;
  }

  /**
   * How hard to try each call. {@code TaskPolicy.retrying(n)} is for tools that are safe to repeat.
   *
   * <p>The policy replaces the harness's own, attempt timeout included: an attempt has 10 minutes
   * without a policy, and 1 minute with {@code TaskPolicy.retrying(n)} unless {@code
   * attemptTimeout} says otherwise. An attempt that outlives it is presumed lost and nothing stops
   * it, so a tool that takes longer may be running several times at once.
   */
  public ToolsConfig taskPolicy(TaskPolicy policy) {
    this.taskPolicy = Optional.of(Objects.requireNonNull(policy, "taskPolicy"));
    return this;
  }
}
