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
 * Agents that only other agents ask. A parent adds one with {@code tools(subagent, approver)}, and
 * each of its calls is put to a new agent, with an empty history and no facts. What that agent is
 * asked is the tool's input, and what it answers is the tool's result.
 *
 * <p>It has no method of its own: only another agent can start it.
 *
 * @param <I> what they are asked
 * @param <O> what they answer
 */
public interface SubagentHarness<I, O> {}
