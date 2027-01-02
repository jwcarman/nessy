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

import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.TurnId;

/**
 * Which delivery of an outcome this is.
 *
 * @param agentId the agent that was asked
 * @param turn the turn the ask had
 * @param key the same each time this outcome is delivered, and no other outcome has it. A receiver
 *     that keeps it can tell a repeat.
 */
public record Delivery(AgentId agentId, TurnId turn, String key) {}
