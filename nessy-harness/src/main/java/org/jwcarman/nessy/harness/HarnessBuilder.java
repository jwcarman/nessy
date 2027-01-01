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

import java.util.function.BiConsumer;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.NarrationListener;
import org.jwcarman.nessy.api.TurnPolicy;
import org.jwcarman.nessy.api.tool.ApprovalEnricher;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.pawl.TaskPolicy;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.tool.ToolSource;

/**
 * The steps that make a harness, begun with {@link HarnessFactory#harness}. An input comes first,
 * then facts if the agents have them, then instructions, then any settings in any order, and {@code
 * build()} makes the harness. Nothing is made or saved before that.
 */
public interface HarnessBuilder {

  /** What the agents are told. */
  interface Input {

    /** Agents that are told inputs of this type, and read each as its string. */
    <I> Facts<I> input(Class<I> type);

    /**
     * Agents that are told inputs of this type.
     *
     * @param shownAs how an input becomes content
     */
    <I> Facts<I> input(Class<I> type, InputRenderer<I> shownAs);
  }

  /**
   * Whether the agents have knowledge. Go on to the instructions if they have none.
   *
   * @param <I> what they are told
   */
  interface Facts<I> extends Instructions<I, Void> {

    /**
     * Gives the agents knowledge: facts of one sealed family of records, which tools establish and
     * refute. What somebody said and what was looked up should be different records, and evidence
     * for an approval should come from what was looked up. Nothing checks this.
     *
     * @param type the family of facts
     * @param facts how facts are found in an input, and how they are shown
     */
    <F> Instructions<I, F> facts(Class<F> type, Customizer<FactsConfig<I, F>> facts);
  }

  /**
   * What the model is told to do.
   *
   * @param <I> what the agents are told
   * @param <F> their family of facts, or {@link Void}
   */
  interface Instructions<I, F> {

    /** The agents' instructions, which must not be blank. */
    Settings<I, F> instructions(String text);
  }

  /**
   * The settings, in any order. A model is needed.
   *
   * @param <I> what the agents are told
   * @param <F> their family of facts, or {@link Void}
   */
  interface Settings<I, F> extends Finish<TellHarness<I>> {

    /** The model, and the options it is called with. */
    Settings<I, F> inference(InferenceProvider model, InferenceOptions settings);

    /** Tools that run once, and who says whether each call may be made. */
    Settings<I, F> tools(ToolSource source, Approver approver);

    /** Tools with a policy of their own, as {@link ToolsConfig#taskPolicy} explains. */
    Settings<I, F> tools(ToolSource source, Approver approver, TaskPolicy policy);

    /**
     * Tools with settings of their own, such as when they are offered, and enrichers that only they
     * need.
     */
    Settings<I, F> tools(
        ToolSource source, Approver approver, Customizer<ToolsConfig<F>> customizer);

    /** A subagent as a tool, as {@link HarnessConfig#tools(SubagentHarness, Approver)} explains. */
    Settings<I, F> tools(SubagentHarness<?, ?> subagent, Approver approver);

    /** As {@link HarnessConfig#enricher(KnowledgeEnricher)} explains. */
    Settings<I, F> enricher(KnowledgeEnricher<F> enricher);

    /** An enricher that uses no facts, in its place among the others. */
    Settings<I, F> enricher(ApprovalEnricher enricher);

    /** As {@link HarnessConfig#history(HistoryContributor)} explains. */
    Settings<I, F> history(HistoryContributor history);

    /** As {@link HarnessConfig#history(HistoryContributor, SummariesContributor)} explains. */
    Settings<I, F> history(HistoryContributor history, SummariesContributor summaries);

    /** As {@link HarnessConfig#turnPolicy} explains. */
    Settings<I, F> turnPolicy(TurnPolicy policy);

    /** As {@link HarnessConfig#whenTurnEnds} explains. */
    Settings<I, F> whenTurnEnds(BiConsumer<AgentId, Turn> callback);

    /** Something that hears what these agents do, as {@link HarnessConfig#listener} explains. */
    Settings<I, F> listener(NarrationListener listener);

    /**
     * Agents that answer each input with this. For {@code String} the model writes plain text. For
     * any other type the model is given its schema, in place of any in the options, and an answer
     * that does not fit is a failure.
     *
     * <p>An answer is checked for its shape only, not for whether it is true.
     */
    <O> Answer<I, O> answer(Class<O> type);
  }

  /**
   * Agents that answer, and who asks them.
   *
   * @param <I> what they are asked
   * @param <O> what they answer
   */
  interface Answer<I, O> {

    /**
     * Agents that only other agents ask, as a tool.
     *
     * @param name the tool's name, as a parent's model knows it
     * @param description what that model is told the tool does
     */
    Finish<SubagentHarness<I, O>> subagent(String name, String description);
  }

  /**
   * The end of the path.
   *
   * @param <H> the kind of harness it makes
   */
  interface Finish<H> {

    /**
     * Makes the harness. Once the factory is started, it works on what is saved for it, at once if
     * the factory was started before this call.
     *
     * @throws IllegalArgumentException if the instructions are blank, if there is no model, if the
     *     model will not take the options, if two tools have one name, if this factory already has
     *     a harness of the name, if a subagent among the tools was not made by this factory, if
     *     what a subagent is asked or answers cannot be described, if the facts are not a sealed
     *     family of records, or if the name ends in {@code " after turns"}
     * @throws IllegalStateException if the factory is closed, or if agents of this name were of
     *     another kind and answers or outcomes are still owed. Nothing is started then.
     */
    H build();
  }
}
