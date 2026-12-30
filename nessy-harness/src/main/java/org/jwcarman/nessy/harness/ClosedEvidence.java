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

import java.util.AbstractMap;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Evidence as an approver is given it: a copy that nothing can be added to or taken from, because
 * what was saved is what the approver is asked with.
 */
final class ClosedEvidence extends AbstractMap<String, JsonNode> {

  private final Map<String, JsonNode> evidence;

  private ClosedEvidence(Map<String, JsonNode> evidence) {
    this.evidence = Collections.unmodifiableMap(evidence);
  }

  static ObjectNode of(ObjectNode saved) {
    Map<String, JsonNode> copy = new LinkedHashMap<>();
    saved.properties().forEach(entry -> copy.put(entry.getKey(), entry.getValue().deepCopy()));
    return new ObjectNode(JsonNodeFactory.instance, new ClosedEvidence(copy));
  }

  @Override
  public Set<Entry<String, JsonNode>> entrySet() {
    return evidence.entrySet();
  }

  @Override
  public JsonNode put(String name, JsonNode value) {
    throw new UnsupportedOperationException(
        "evidence is saved before the approver is asked, so an approver cannot add '"
            + name
            + "'; an ApprovalEnricher can");
  }
}
