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
import java.util.function.BiFunction;
import org.jwcarman.codec.BoundCodecFactory;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.BacklogPolicy;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.Stringifier;
import org.jwcarman.nessy.api.TurnPolicy;
import org.jwcarman.nessy.api.tool.ApprovalEnricher;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.Turn;
import org.jwcarman.varve.tool.Tool;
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
     * <p>Facts are saved with Jackson's type names, so the interface says {@code @JsonTypeInfo(use
     * = Id.NAME, property = "type")} and names each record, with {@code @JsonSubTypes} or
     * {@code @JsonTypeName}. {@code @JsonSubTypes}, where it is used, lists every record. A record
     * can then be renamed or moved, as long as its name stays.
     *
     * @param type the family of facts: a sealed interface of records
     * @param facts how facts are found in an input, and how they are shown
     * @throws IllegalArgumentException if the type is not such a family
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

    /**
     * A short label for each input, written on the start of the turn that takes it up.
     *
     * <p><b>A label is a category, never content.</b> Name the kind of work the input asks for, one
     * of a small set of values such as {@code invoice:PRICE_VARIANCE}, not what the input says: it
     * is written to the turn's row in plain text, so a query can group turns by it, and the row is
     * not encrypted, whatever {@link #encryption} says. It is not part of the trajectory, so one
     * behavior under two labels is one trajectory.
     *
     * <p><b>A label over 256 characters is cut to 256, silently.</b> It is made one line first,
     * then cut to its first 253 characters followed by {@code ...}. Nothing is logged and nothing
     * fails when the cut happens. So put the parts that tell labels apart first: {@code
     * price-variance:invoice}, not a long shared prefix with the discriminator last. Two labels
     * over 256 characters that agree in their first 253 become one category, in the turn rows, in
     * trajectory statistics and in novelty. A label that long is a misuse in any case: it is a
     * category from a small closed set, never content, ids, names or free text.
     *
     * <p>Defaults to the input's simple class name, which is also what is written when this label
     * throws, returns null or returns a blank string. A label that fails never fails the turn; a
     * warning names the agent type. One that leaves the transaction unable to commit is treated as
     * an input renderer is that does so.
     */
    Settings<I, F> inputLabel(Stringifier<I> label);

    /** The model, and the options it is called with. */
    Settings<I, F> inference(InferenceProvider model, InferenceOptions settings);

    /**
     * Gives the agent one tool, and says who approves each call to it. The tool is one you wrote as
     * a {@link Tool} of Varve's, with its own name, description and schema.
     *
     * <p>For the methods of your own object, marked {@code @ToolMethod}, use {@link #toolMethods}.
     * For several tools that something else hands you, such as those of an MCP server, use {@link
     * #toolSource}. To let another agent do a job, use {@link #tool(Subagent, Approver)}.
     */
    default Settings<I, F> tool(Tool tool, Approver approver) {
      return tool(tool, approver, Customizer.withDefaults());
    }

    /**
     * As {@link #tool(Tool, Approver)}, with settings of its own, such as when it is offered,
     * enrichers that only it needs, and how hard to try each call.
     */
    Settings<I, F> tool(Tool tool, Approver approver, Customizer<ToolsConfig<F>> settings);

    /**
     * Makes another agent a tool of this one, and says who approves each call to it. The model
     * writes what the subagent is asked, and reads its answer as the tool's result. Any other
     * outcome is a failed call. The tool has the name and description the subagent was made with,
     * which no other tool of this agent may have.
     *
     * <p>Each call is put to a new agent, whose id is the call's idempotency key, and a call that
     * is tried again asks once. The call is put aside while it waits, so nothing is held, and both
     * agents can be restarted in the meantime. The outcome is saved until it is delivered, which
     * takes a server that has this harness too. The call is given up on when it has waited as long
     * as an approval may.
     *
     * <p>For a tool that is code of yours, use {@link #tool(Tool, Approver)} or {@link
     * #toolMethods}.
     *
     * @param subagent made by the same factory as this harness
     * @param approver says whether each call may be made
     */
    default Settings<I, F> tool(Subagent subagent, Approver approver) {
      return tool(subagent, approver, Customizer.withDefaults());
    }

    /**
     * As {@link #tool(Subagent, Approver)}, with settings of its own, like any tool. A policy in
     * the settings says how hard to try to ask it. The wait for its answer is always as long as an
     * approval may wait.
     */
    Settings<I, F> tool(Subagent subagent, Approver approver, Customizer<ToolsConfig<F>> settings);

    /**
     * Gives the agent every tool of a {@link ToolSource}, such as the tools of an MCP server, with
     * one approver for them all. The source is asked for its tools once.
     *
     * <p>For one tool use {@link #tool(Tool, Approver)}. For your own object with
     * {@code @ToolMethod} methods use {@link #toolMethods}: only that can give a method a {@link
     * ToolContext}.
     */
    default Settings<I, F> toolSource(ToolSource source, Approver approver) {
      return toolSource(source, approver, Customizer.withDefaults());
    }

    /** As {@link #toolSource(ToolSource, Approver)}, with settings for all of its tools. */
    Settings<I, F> toolSource(
        ToolSource source, Approver approver, Customizer<ToolsConfig<F>> settings);

    /**
     * Makes a tool of each {@code @ToolMethod} method of your object, with one approver for them
     * all. This is the way to write a tool as a plain Java method. A method that takes a {@link
     * ToolContext} is given the context of the call, which is how a tool learns which agent it is
     * working for and changes what is known. {@code build()} refuses a method that takes a {@code
     * ToolContext} of other facts than the agent has.
     *
     * <p>Each parameter that the model fills in needs a {@code @Schema(description = ..)}, or the
     * method is refused. Compile with {@code -parameters}, so that the model is told the names of
     * the parameters.
     *
     * <p>For a tool you wrote as a {@link Tool} use {@link #tool(Tool, Approver)}, and for tools
     * that something else hands you use {@link #toolSource}.
     *
     * @throws IllegalArgumentException if the object has no such method, or one cannot be a tool
     */
    default Settings<I, F> toolMethods(Object annotated, Approver approver) {
      return toolMethods(annotated, approver, Customizer.withDefaults());
    }

    /** As {@link #toolMethods(Object, Approver)}, with settings for all of its tools. */
    Settings<I, F> toolMethods(
        Object annotated, Approver approver, Customizer<ToolsConfig<F>> settings);

    /**
     * Adds evidence to each approval request before the approver is asked, from what is known or
     * from anywhere else. Each one given runs, in order, before those of {@link
     * ToolsConfig#enricher}. If it throws, the request is tried three times and then the call is
     * not approved.
     *
     * <p>The evidence is then saved and closed. The approver cannot add to it, and if the approver
     * fails it is asked again with the same evidence.
     */
    Settings<I, F> enricher(KnowledgeEnricher<F> enricher);

    /** An enricher that uses no facts, in its place among the others. */
    Settings<I, F> enricher(ApprovalEnricher enricher);

    /** Adds to the state the model is shown, as {@link HarnessConfig#state} explains. */
    Settings<I, F> state(String name, BiFunction<AgentId, Turn, String> source);

    /** Adds to the memory the model is shown, as {@link HarnessConfig#memory} explains. */
    Settings<I, F> memory(String name, BiFunction<AgentId, Turn, String> source);

    /** Adds to the ambient the model is shown, as {@link HarnessConfig#ambient} explains. */
    Settings<I, F> ambient(String name, BiFunction<AgentId, Turn, String> source);

    /** As {@link HarnessConfig#history(HistoryContributor)} explains. */
    Settings<I, F> history(HistoryContributor history);

    /** As {@link HarnessConfig#history(HistoryContributor, SummariesContributor)} explains. */
    Settings<I, F> history(HistoryContributor history, SummariesContributor summaries);

    /** As {@link HarnessConfig#turnPolicy} explains. */
    Settings<I, F> turnPolicy(TurnPolicy policy);

    /**
     * Encrypts everything saved about these agents, as {@link HarnessConfig#encryption} says. A
     * subagent has its own, since what its parent asks it is saved with the subagent's, so it is
     * set on the subagent too, or by {@link HarnessFactory#feature}.
     *
     * @throws IllegalArgumentException if it is set already
     */
    Settings<I, F> encryption(BoundCodecFactory<? super Saved, byte[]> encryption);

    /**
     * Gives this agent what a feature sets up: everything one optional module needs, such as {@code
     * SummarizedHistory.feature()}. As {@link HarnessFactory#feature} says, which gives it to every
     * agent. A listener of a feature given here hears this agent's subagents, as {@link
     * HarnessConfig#listener} explains.
     */
    Settings<I, F> feature(Customizer<HarnessConfig> feature);

    /** Something that hears what these agents do, as {@link HarnessConfig#listener} explains. */
    Settings<I, F> listener(TurnListener listener);

    /**
     * Agents that are asked, and answer in plain text. Each ask names who hears how it turned out,
     * and the handler is given that and the outcome.
     *
     * @param recipientType what an ask names: a record, or a sealed interface of records, which
     *     holds no password or token
     * @param handler hears each outcome, as {@link OutcomeHandler} describes
     * @throws IllegalArgumentException if the type is neither, or is a sealed interface without
     *     {@code @JsonTypeInfo(use = Id.NAME)} or with records that have no name of their own, as
     *     {@link AskHarness#ask} says
     */
    <R> Finish<AskHarness<I, String, R>> deliver(
        Class<R> recipientType, BiConsumer<? super R, ? super AskOutcome<String>> handler);

    /**
     * As {@link #deliver(Class, BiConsumer)}, for a handler that also hears which delivery it is.
     */
    <R> Finish<AskHarness<I, String, R>> deliver(
        Class<R> recipientType, OutcomeHandler<R, String> handler);

    /**
     * Agents that answer each input with this. For {@code String} the model writes plain text. For
     * any other type the model is given its schema, in place of any in the options, and an answer
     * that does not fit is a failure.
     *
     * <p>An answer is checked for its shape only, not for whether it is true.
     */
    <O> Answer<I, O> answer(Class<O> type);

    /**
     * Decides what waits when an input arrives, instead of keeping every input in order. Choosing a
     * policy settles that the agents are told, as an input that may be dropped or merged cannot be
     * promised an outcome.
     *
     * <p>The policy runs in {@code tell}'s transaction, with the agent's backlog locked, and sees
     * only what waits. A turn under way is never touched. An input that the policy makes, such as
     * by merging, is saved, read back and rendered before it is kept. If the policy throws, {@code
     * tell} throws what it threw and nothing is saved. A policy that reads what waits cannot run if
     * one of those inputs can no longer be read, and then {@code tell} throws too. {@code tell}
     * answers that the input was accepted even if the policy drops it.
     */
    Finish<TellHarness<I>> backlogPolicy(BacklogPolicy<I> policy);
  }

  /**
   * Agents that answer, and who asks them.
   *
   * @param <I> what they are asked
   * @param <O> what they answer
   */
  interface Answer<I, O> {

    /**
     * Agents that are asked. Each ask names who hears how it turned out, and the handler is given
     * that and the outcome.
     *
     * @param recipientType what an ask names: a record, or a sealed interface of records, which
     *     holds no password or token
     * @param handler hears each outcome, as {@link OutcomeHandler} describes
     * @throws IllegalArgumentException if the type is neither, or is a sealed interface without
     *     {@code @JsonTypeInfo(use = Id.NAME)} or with records that have no name of their own, as
     *     {@link AskHarness#ask} says
     */
    <R> Finish<AskHarness<I, O, R>> deliver(
        Class<R> recipientType, BiConsumer<? super R, ? super AskOutcome<O>> handler);

    /**
     * As {@link #deliver(Class, BiConsumer)}, for a handler that also hears which delivery it is.
     */
    <R> Finish<AskHarness<I, O, R>> deliver(Class<R> recipientType, OutcomeHandler<R, O> handler);

    /**
     * An agent that other agents use as a tool, and nobody else asks.
     *
     * @param name the tool's name, as a parent's model knows it
     * @param description what that model is told the tool does
     */
    Finish<Subagent> subagent(String name, String description);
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
     *     model will not take the options, if two tools have one name, if a tool method takes a
     *     {@link ToolContext} of other facts than the agents have, if this factory already has a
     *     harness of the name, if a subagent among the tools was not made by this factory, if what
     *     a subagent is asked or answers cannot be described, if the facts are not a sealed family
     *     of records, if two features set the same single value, if a stratum has one name twice or
     *     a name the harness uses there, or if the name ends in {@code " after turns"} or {@code "
     *     deliveries"}
     * @throws IllegalStateException if the factory is closed, or if agents of this name were of
     *     another kind and outcomes are still owed. Nothing is started then.
     */
    H build();
  }
}
