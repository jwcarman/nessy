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
package org.jwcarman.nessy.examples.chatweb;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.jwcarman.codec.CodecFactory;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.api.BacklogPolicy;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.harness.HarnessFactory;
import org.jwcarman.nessy.harness.TellHarness;
import org.jwcarman.nessy.memory.notebook.JdbcNotebook;
import org.jwcarman.nessy.memory.notebook.NotebookTools;
import org.jwcarman.nessy.narration.odyssey.AgentStreams;
import org.jwcarman.nessy.narration.odyssey.OdysseyTurnListener;
import org.jwcarman.nessy.planning.JdbcPlans;
import org.jwcarman.nessy.planning.PlanTools;
import org.jwcarman.nessy.summaries.SummarizedHistory;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * The chat agent: a date tool, an email tool that a person has to approve, a notebook and a plan.
 */
@Configuration(proxyBeanMethods = false)
class ChatConfiguration {

  static final AgentType TYPE = new AgentType("chat");

  @Bean
  ChatTools.Email emailTool() {
    return new ChatTools.Email();
  }

  /**
   * An agent that is told. Whoever speaks hears that the message was accepted and is not held for
   * the answer: the stream carries what happens, and the turns hold what was said. A message told
   * while a turn is under way waits and runs after it.
   *
   * <p>The email tool's approver puts its answer off and keeps nothing, because Nessy keeps what
   * waits. The request is there for the page until somebody answers it, whatever happens to the tab
   * or the server.
   *
   * <p>A long conversation is summarized, by the same model, so that a call's input stays under
   * {@code chat.history-tokens}.
   *
   * <p>The notebook and the plan are features of their modules: each adds its tools and what the
   * model is shown of it. The model keeps both for itself, so neither waits for a person.
   *
   * @param providers a provider for each service under {@code varve.providers}, by name
   * @param providerName which of them answers
   */
  @Bean
  TellHarness<ChatInput> chat(
      HarnessFactory factory,
      DataSource dataSource,
      PlatformTransactionManager transactions,
      AgentStreams streams,
      CodecFactory codecs,
      Map<String, InferenceProvider> providers,
      ChatTools.Email email,
      @Value("${chat.provider}") String providerName,
      @Value("${chat.model}") String model,
      @Value("${chat.instructions}") String instructions,
      @Value("${chat.history-tokens}") int historyTokens) {
    InferenceProvider provider = providers.get(providerName);
    if (provider == null) {
      throw new IllegalStateException(
          "chat.provider is " + providerName + ", and the providers are " + providers.keySet());
    }
    InferenceOptions options = InferenceOptions.of(model);
    Approver deferring = _ -> Awaited.deferred();
    SummarizedHistory summarized =
        SummarizedHistory.with(dataSource, transactions, provider, options).limit(historyTokens);
    return factory
        .harness(TYPE.value())
        .input(ChatInput.class, ChatInput::blocks)
        .instructions(instructions)
        .inference(provider, options)
        .toolMethods(new ChatTools.Calendar(), Approver.allow())
        .toolMethods(
            email,
            deferring,
            // The body too: approving a message you have not read is not approval.
            tool ->
                tool.describeAction((_, arguments) ->
                    "Send an email to %s, subject \"%s\": %s"
                        .formatted(
                            arguments.get("to").asString(),
                            arguments.get("subject").asString(),
                            arguments.get("body").asString())))
        .feature(summarized.feature())
        .feature(NotebookTools.feature(new JdbcNotebook(dataSource, TYPE, codecs)))
        .feature(PlanTools.feature(new JdbcPlans(dataSource, TYPE, codecs)))
        .listener(new OdysseyTurnListener(streams, TYPE))
        .backlogPolicy(together())
        .build();
  }

  /**
   * Messages that arrive while the agent is busy are given to it together.
   *
   * <p>One constant key makes everything waiting a single input, joined with a blank line, the
   * earlier message first, and their attachments kept in order. A person who sends three lines in a
   * row means one thing, and one turn answers it better than three. A message sent to an idle agent
   * starts its turn at once and is never merged.
   */
  static BacklogPolicy<ChatInput> together() {
    return BacklogPolicy.mergeBy(
        _ -> "chat",
        (earlier, later) -> {
          List<ChatInput.Attachment> attachments = new ArrayList<>(earlier.attachments());
          attachments.addAll(later.attachments());
          return new ChatInput(earlier.text() + "\n\n" + later.text(), attachments);
        });
  }
}
