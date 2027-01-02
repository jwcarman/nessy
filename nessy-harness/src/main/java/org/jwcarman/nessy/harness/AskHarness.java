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

/**
 * Agents that are asked. Each ask gets a turn of its own, in the order asked, and names who hears
 * how it turned out. That is told to the {@link OutcomeHandler} the harness was built with, which
 * may be called more than once for one outcome, and out of order.
 *
 * <p>An answer is checked for its shape only, not for whether it is true. A model may answer
 * without using a tool it was given, so an application that depends on one checks {@code
 * stats().toolCalls()} of the answer, which counts the calls the model asked for, whether or not
 * they were made or succeeded. Try the model first: some local servers stop calling tools once they
 * are given an answer shape.
 *
 * @param <I> what they are asked
 * @param <O> what they answer
 * @param <R> what an ask names as who hears: a record, or a sealed interface of records
 */
public interface AskHarness<I, O, R> {

  /**
   * Saves the question together with its recipient. It joins the caller's transaction if there is
   * one, and that transaction must be at the read committed isolation level. The question is asked
   * only if it commits, and every ask that commits is delivered an outcome. If this throws, or the
   * transaction rolls back, nothing was asked and nothing is delivered.
   *
   * <p>The recipient is whatever the application needs to finish the job, such as an address or the
   * number of an invoice. It belongs to this ask alone. It is kept until its outcome is delivered,
   * is no part of the history, and is never shown to the model or quoted in a log. It is saved as
   * plain JSON, as inputs are, unless encryption is set, so it should hold an address or an id, and
   * never a password or a token. A record needs no annotation. A sealed interface says
   * {@code @JsonTypeInfo(use = Id.NAME, property = "type")} and names each record, with
   * {@code @JsonSubTypes} or {@code @JsonTypeName}. {@code @JsonSubTypes}, where it is used, lists
   * every record. A record can then be renamed or moved, but after its name is changed, what is
   * waiting cannot be read until a harness that knows the old name takes it up.
   *
   * <p>The input is rendered now, and if that fails, this throws and nothing is saved. Its facts
   * ({@link FactsConfig#fromInput}) are made when its turn starts. If the agent is idle with
   * nothing waiting, that is now too: if they cannot be made, this throws that exception and
   * nothing is saved. Otherwise the question is accepted, and if it cannot be rendered or made into
   * facts when its turn comes, that turn ends as failed, which is delivered, and the agent goes on.
   * A failure that may not happen next time, such as the database's, leaves it at the front to be
   * tried again.
   *
   * <p>An application that asks several agents in one transaction does so in a fixed order, such as
   * that of their ids, or the database may end one of two such transactions.
   *
   * @throws IllegalArgumentException if the renderer makes nothing of the input, or the recipient
   *     does not read back equal to what is written
   * @throws IllegalStateException if the caller's transaction is at another isolation level
   */
  void ask(AgentId agentId, I input, R recipient);
}
