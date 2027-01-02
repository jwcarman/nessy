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
package org.jwcarman.nessy.approval.policy.opa;

import org.jwcarman.nessy.api.tool.ApprovalRequest;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Builds the <b>input document</b> — what a Rego policy sees as {@code input}.
 *
 * <p>{@code input} is OPA's own word for what a policy is evaluated against, and it is not ours: in
 * Nessy an input is what a caller hands an agent. Two unrelated meanings of one word, so this one
 * says <em>document</em> and does not leave this package.
 *
 * <p>Named for what it DOES rather than what it produces — the document is the noun, this renders
 * one — matching the action stringifier on a tool's binding, which renders the sentence a person
 * consents to. One request, two audiences: a person reads the action, a policy engine reads this.
 *
 * <p><b>This is where a field can leak.</b> A policy engine logs its input and is frequently
 * somebody else's service. Both renderers below build field by field rather than serializing the
 * record — so a field added to {@link ApprovalRequest} later cannot arrive in a policy engine
 * without somebody deciding it should.
 */
@FunctionalInterface
public interface InputDocumentRenderer {

  String ACTION_FIELD = "action";

  ObjectNode render(ApprovalRequest request);

  private static JsonNode arguments(ObjectMapper mapper, ApprovalRequest request) {
    try {
      return mapper.readTree(request.arguments());
    } catch (JacksonException _) {
      // Without the cause, which quotes the arguments.
      throw new IllegalArgumentException("the arguments of the call are not JSON");
    }
  }

  /** Everything a rule could reasonably judge on, flat, and no more. */
  static InputDocumentRenderer standard(ObjectMapper mapper) {
    return request -> {
      ObjectNode input = mapper.createObjectNode();
      input.put("agentType", request.agentType().value());
      input.put("agentId", request.agentId().value().toString());
      input.put("turnId", request.turn().value());
      input.put("callId", request.callId().value());
      input.put("toolName", request.toolName().value());
      input.put(ACTION_FIELD, request.action());
      input.put("askedAt", request.askedAt().toString());
      // Arguments travel as JSON text; a policy wants a document it can walk, not a string.
      input.set("arguments", arguments(mapper, request));
      input.set("evidence", request.evidence());
      return input;
    };
  }

  /**
   * The shape the OpenID Foundation's Authorization API 1.0 (AuthZEN) defines, for a shop already
   * running such an endpoint.
   *
   * <p>The mapping is natural: the agent is the subject, the tool is the resource, calling it is
   * the action, and the evidence other approvers deposited is context.
   *
   * <p><b>One judgement call worth knowing about.</b> AuthZEN's {@code resource} is the thing being
   * protected, and a policy usually cares about the tool's TARGET — {@code prod-eu-1} — rather than
   * the tool itself. Which argument that is cannot be known here, so this defaults to the tool. An
   * application that knows its own domain should supply its own renderer; that is the seam earning
   * its keep.
   *
   * <p>Note that AuthZEN's <em>response</em> is a boolean and cannot express {@code Delegate}. See
   * {@link DecisionInterpreter#authzen()}.
   */
  static InputDocumentRenderer authzen(ObjectMapper mapper) {
    return request -> {
      ObjectNode input = mapper.createObjectNode();
      ObjectNode subject = input.putObject("subject");
      subject.put("type", "agent");
      subject.put("id", request.agentId().value().toString());
      subject.putObject("properties").put("agentType", request.agentType().value());

      ObjectNode resource = input.putObject("resource");
      resource.put("type", "tool");
      resource.put("id", request.toolName().value());

      ObjectNode action = input.putObject(ACTION_FIELD);
      action.put("name", "call");
      action.putObject("properties").set("arguments", arguments(mapper, request));

      ObjectNode context = input.putObject("context");
      context.put(ACTION_FIELD, request.action());
      context.put("askedAt", request.askedAt().toString());
      context.set("evidence", request.evidence());
      return input;
    };
  }
}
