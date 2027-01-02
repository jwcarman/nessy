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
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import org.jwcarman.nessy.api.tool.ApprovalEnricher;
import org.jwcarman.pawl.TaskPolicy;
import org.jwcarman.varve.ToolDescriptor;
import tools.jackson.databind.JsonNode;

/**
 * How the tools of one call to {@code tool}, {@code toolSource} or {@code toolMethods} are used,
 * besides who approves their calls.
 *
 * @param <F> the agent's family of facts
 */
public final class ToolsConfig<F> {

  final List<KnowledgeEnricher<F>> enrichers = new ArrayList<>();
  Optional<BiPredicate<ToolDescriptor, AgentContext<F>>> offered = Optional.empty();
  Optional<TaskPolicy> taskPolicy = Optional.empty();
  Optional<BiFunction<ToolDescriptor, JsonNode, String>> description = Optional.empty();

  ToolsConfig() {}

  /**
   * Hides one of these tools from the model when it answers no. It is asked before each model call,
   * and sees the knowledge as it is now.
   *
   * <p>It says what is useful, not what is allowed: a call to a hidden tool is approved and made
   * like any other, so what must not happen has to be denied by the tool's approver. A tool the
   * model has called in a turn it is still shown is offered whatever this says. If this throws,
   * that attempt of the model call fails. The call is made three times at most before the turn
   * fails. The last one given is used.
   *
   * <p>A list of tools that changes has a cost. Anthropic drops the reasoning that the model wrote
   * earlier in the turn, without an error, and the next call reads nothing from the prompt cache.
   * So this suits a tool that appears once, and not one that comes and goes.
   */
  public ToolsConfig<F> offerWhen(BiPredicate<ToolDescriptor, AgentContext<F>> offered) {
    this.offered = Optional.of(Objects.requireNonNull(offered, "offered"));
    return this;
  }

  /**
   * Writes the line that a person reads before approving a call of these tools, {@code
   * ApprovalRequest.action()}. It is given the tool's descriptor and the call's arguments:
   *
   * <pre>{@code
   * .describeAction((tool, arguments) -> "Send an email to " + arguments.get("to").asString())
   * }</pre>
   *
   * <p>The line is made once, when the model asks for the call, and saved with it. It is made one
   * line and cut to {@code ToolConfig.LINE_CAP} characters. If nothing is given, or only space, the
   * line is the tool's name. Without a description the line is the tool's name and its arguments.
   *
   * <p>If this throws, or the arguments are not a JSON object, the call is refused and its approver
   * is not asked, because there is nothing to consent to. So too if it takes more than 10 seconds,
   * as the model's answer is not saved until it is done. The calls of one answer are described at
   * the same time, each on a thread of its own. The last one given is used.
   */
  public ToolsConfig<F> describeAction(BiFunction<ToolDescriptor, JsonNode, String> description) {
    this.description = Optional.of(Objects.requireNonNull(description, "description"));
    return this;
  }

  /**
   * Adds evidence to the approval requests of these tools alone, before the approver is asked. Each
   * one given runs, in order, after every enricher of the harness, so it can read what they added.
   * If it throws, the request is tried three times and then the call is not approved.
   *
   * <p>An approver that needs something worked out first, such as the verdict of a policy, can be
   * an enricher too and be given here as well. It cannot add evidence once it is asked.
   */
  public ToolsConfig<F> enricher(KnowledgeEnricher<F> enricher) {
    enrichers.add(Objects.requireNonNull(enricher, "enricher"));
    return this;
  }

  /** An enricher that uses no facts, in its place among the others. */
  public ToolsConfig<F> enricher(ApprovalEnricher enricher) {
    Objects.requireNonNull(enricher, "enricher");
    return enricher((request, _) -> enricher.enrich(request));
  }

  /**
   * How hard to try each call. {@code TaskPolicy.retrying(n)} is for tools that are safe to repeat.
   *
   * <p>The policy replaces the harness's own, attempt timeout included: an attempt has 10 minutes
   * without a policy, and 1 minute with {@code TaskPolicy.retrying(n)} unless {@code
   * attemptTimeout} says otherwise. An attempt that outlives it is presumed lost and nothing stops
   * it, so a tool that takes longer may be running several times at once.
   *
   * <p>For a {@link Subagent} the policy says how hard to try to ask it. The parent waits for the
   * answer as long as an approval may wait, whatever {@code totalTimeout} says. A subagent without
   * a policy is asked up to three times.
   */
  public ToolsConfig<F> taskPolicy(TaskPolicy policy) {
    this.taskPolicy = Optional.of(Objects.requireNonNull(policy, "taskPolicy"));
    return this;
  }
}
