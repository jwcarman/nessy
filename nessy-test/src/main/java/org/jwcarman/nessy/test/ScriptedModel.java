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
package org.jwcarman.nessy.test;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.stream.Stream;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceContext;
import org.jwcarman.varve.InferenceNarrator;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.Usage;

/**
 * A model that does what a test says, for testing an agent with no model, no key and no network. It
 * goes wherever an {@link InferenceProvider} does, and may be shared by agents and tests.
 *
 * <pre>{@code
 * ScriptedModel.calls("pay", "{\"amount\":950}").thenAnswers("Paid.")
 * }</pre>
 *
 * <p>A script starts over with each turn. The model finds its step by counting the exchanges the
 * turn holds already and keeps no position of its own, so a restart, a retry or several agents at
 * once do not confuse it. A typed answer is its JSON.
 *
 * <p>A narrator is told the whole text of an answer in one piece, and each commentary before a call
 * in one piece.
 */
public final class ScriptedModel implements InferenceProvider {

  private static final String VENDOR = "script";
  private static final Usage USAGE = Usage.unreported(VENDOR);

  private final Function<InferenceContext, InferenceResult> script;
  private final List<InferenceContext> shown = new CopyOnWriteArrayList<>();

  private ScriptedModel(Function<InferenceContext, InferenceResult> script) {
    this.script = script;
  }

  /** A model that answers every turn with this. */
  public static ScriptedModel answers(String text) {
    return always(answer(text));
  }

  /** A model that refuses every turn. */
  public static ScriptedModel refuses(String reason) {
    return always(refusal(reason));
  }

  /** A model that fails every turn for good. */
  public static ScriptedModel fails(String reason) {
    return always(failure(reason));
  }

  /**
   * A model that calls one tool and then does the next step. The call's id is {@code call-1} in the
   * first step, {@code call-2} in the second, and so on.
   *
   * @param arguments the JSON of the arguments
   */
  public static Steps calls(String tool, String arguments) {
    return new Steps(List.of()).thenCalls(tool, arguments);
  }

  /**
   * A model that sends this and then does the next step: one call or several, with or without words
   * before them.
   */
  public static Steps calls(Block.ToolCallContent... content) {
    return new Steps(List.of()).thenCalls(content);
  }

  /**
   * A model that does what the model the function returns would do, for one that differs by input,
   * or that throws once, which the harness tries again, and then works. This model is the one that
   * {@link #shown()} is asked of.
   */
  public static ScriptedModel of(Function<InferenceContext, ScriptedModel> choice) {
    Objects.requireNonNull(choice, "choice");
    return new ScriptedModel(context -> choice.apply(context).script.apply(context));
  }

  /** Every context this model was given, in order, to check what a prompt came to. */
  public List<InferenceContext> shown() {
    return List.copyOf(shown);
  }

  @Override
  public String vendor() {
    return VENDOR;
  }

  @Override
  public void validate(InferenceOptions options) {
    // A script takes any options.
  }

  @Override
  public InferenceResult infer(InferenceContext context, InferenceOptions options) {
    shown.add(context);
    return script.apply(context);
  }

  @Override
  public InferenceResult infer(
      InferenceContext context, InferenceOptions options, InferenceNarrator narrator) {
    var result = infer(context, options);
    switch (result) {
      case InferenceResult.Answer answer -> narrator.text(answer.text());
      case InferenceResult.ToolCalls wanted ->
          wanted.content().stream()
              .filter(Block.Commentary.class::isInstance)
              .map(Block.Commentary.class::cast)
              .forEach(commentary -> narrator.text(commentary.text()));
      case InferenceResult.Truncated _, InferenceResult.Refusal _, InferenceResult.Failure _ -> {
        // A script makes none of these with anything to say.
      }
    }
    return result;
  }

  private static ScriptedModel always(InferenceResult result) {
    return new ScriptedModel(_ -> result);
  }

  private static InferenceResult answer(String text) {
    return new InferenceResult.Answer(List.of(new Block.Text(text)), USAGE);
  }

  private static InferenceResult refusal(String reason) {
    return new InferenceResult.Refusal(reason, USAGE);
  }

  private static InferenceResult failure(String reason) {
    return new InferenceResult.Failure(InferenceResult.Failure.Kind.PERMANENT, reason, USAGE);
  }

  /**
   * A script that has called tools and does not yet say how the turn ends. Each {@code then} gives
   * a new one, so one beginning can have two endings.
   */
  public static final class Steps {

    private final List<InferenceResult> made;

    private Steps(List<InferenceResult> made) {
      this.made = made;
    }

    /** Then calls one tool. */
    public Steps thenCalls(String tool, String arguments) {
      return thenCalls(new Block.ToolCall("call-" + (made.size() + 1), tool, arguments));
    }

    /** Then sends this: one call or several, with or without words before them. */
    public Steps thenCalls(Block.ToolCallContent... content) {
      return new Steps(with(new InferenceResult.ToolCalls(List.of(content), USAGE)));
    }

    /** Then answers with this. */
    public ScriptedModel thenAnswers(String text) {
      return ending(answer(text));
    }

    /** Then refuses. */
    public ScriptedModel thenRefuses(String reason) {
      return ending(refusal(reason));
    }

    /** Then fails for good. */
    public ScriptedModel thenFails(String reason) {
      return ending(failure(reason));
    }

    private List<InferenceResult> with(InferenceResult next) {
      return Stream.concat(made.stream(), Stream.of(next)).toList();
    }

    private ScriptedModel ending(InferenceResult end) {
      var results = with(end);
      // A turn that holds more exchanges than the script made, as one chosen by of(..) part way
      // through may, gets the end.
      return new ScriptedModel(context ->
          results.get(Math.min(context.activeTurn().exchanges().size(), results.size() - 1)));
    }
  }
}
