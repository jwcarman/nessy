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

import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.pawl.TaskPolicy;
import org.jwcarman.varve.ToolDescriptor;
import tools.jackson.databind.JsonNode;

/**
 * How one tool is used: who approves its calls, on what evidence, how hard to try them, and when
 * the model is offered it, which is always if nothing says; and what says what a call would do.
 */
record Binding<F>(
    Approver approver,
    List<KnowledgeEnricher<F>> enrichers,
    Optional<TaskPolicy> policy,
    Optional<BiPredicate<ToolDescriptor, AgentContext<F>>> offered,
    Optional<BiFunction<ToolDescriptor, JsonNode, String>> description) {}
