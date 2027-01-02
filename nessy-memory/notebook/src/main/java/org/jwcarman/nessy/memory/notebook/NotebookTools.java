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
package org.jwcarman.nessy.memory.notebook;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Objects;
import org.jwcarman.nessy.api.Customizer;
import org.jwcarman.nessy.api.tool.Approver;
import org.jwcarman.nessy.harness.HarnessConfig;
import org.jwcarman.nessy.harness.ToolContext;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.tool.annotation.ToolMethod;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The notebook on an agent: four tools that the model writes and reads notes with, and an index of
 * the notes in the state it is shown.
 *
 * <p>The tools are {@code remember}, {@code revise}, {@code recall} and {@code forget}. The index
 * makes the model the judge of relevance, and the tools let it act on the judgment: a model that
 * cannot see its index does not know that a note exists.
 */
public final class NotebookTools {

  /** The name of the index in the state the model is shown. */
  private static final String KIND = "notebook";

  private static final String HOOK = "One line saying what this note is about; shown in your index";

  private static final Logger log = LoggerFactory.getLogger(NotebookTools.class);

  private NotebookTools() {}

  /**
   * Installs the notebook on an agent: the index as state, and the four tools, each approved
   * without asking, since it changes only what the agent keeps for itself.
   *
   * <p>The index is read when a turn starts and stays the same for the whole turn. What a tool did
   * in the turn is in its result.
   *
   * <p>The notebook passed in keeps the notes of one agent type, so a caller that installs the
   * feature for several types builds one notebook for each.
   */
  public static Customizer<HarnessConfig> feature(Notebook notebook) {
    Objects.requireNonNull(notebook, "notebook must not be null");
    return config -> {
      config
          .state(KIND, (agentId, _) -> render(notebook.headings(agentId)))
          .toolMethods(new Remember(notebook), Approver.allow())
          .toolMethods(new Revise(notebook), Approver.allow())
          .toolMethods(new Recall(notebook), Approver.allow())
          .toolMethods(new Forget(notebook), Approver.allow());
      // Says so, because a tool nobody wired by hand is otherwise a mystery in the logs.
      log.info(
          "NESSY NOTEBOOK: agent type '{}' keeps notes (remember, revise, recall, forget)",
          config.agentType().value());
    };
  }

  /** What the model sees. Ids and hooks only: the bodies are what {@code recall} is for. */
  private static String render(List<Notebook.Heading> headings) {
    if (headings.isEmpty()) {
      // Said even when empty: a model that sees a recall tool and no index takes recall for a
      // search and invents an id. The sentence stands alone, because an empty notebook with an
      // instruction to maintain it reads to a small model as an instruction to fill it.
      return "There are no notes in this notebook.";
    }
    StringBuilder text = new StringBuilder("Notes you wrote, by id:\n");
    for (Notebook.Heading heading : headings) {
      text.append("- ").append(heading.id()).append(" — ").append(heading.hook()).append('\n');
    }
    return text.append(
            "Maintain these with the remember and forget tools, and read one in full with recall"
                + " when it is relevant.")
        .toString();
  }

  /** The same answer wherever an id turns out to name nothing: look at the index again. */
  private static ToolResult unknown(Block.ToolCall call, String id) {
    return ToolResult.failed(
        call, "no note with id '" + id + "' -- check the notebook index in your context");
  }

  /**
   * Files a new note, always. The model can name a note only by an id it reads in the index, so it
   * is never invited to invent one.
   */
  private static final class Remember {

    private final Notebook notebook;

    private Remember(Notebook notebook) {
      this.notebook = notebook;
    }

    @ToolMethod(
        name = "remember",
        value =
            "File a new note with a one-line hook, ONLY for something the user told you to keep: a"
                + " preference, a name, a standing fact. Never file your own answers, explanations"
                + " or drafts, and never file anything the user did not ask you to keep. Returns"
                + " the id it was given. To CHANGE a note that already exists, use revise with the"
                + " id from your notebook index — never guess an id, and never use this tool to"
                + " replace a note.")
    public ToolResult remember(
        ToolContext<?> context,
        Block.ToolCall call,
        @Schema(description = HOOK) String hook,
        @Schema(description = "The note itself") String body) {
      try {
        Notebook.Entry written = notebook.write(context.agentId(), hook, body);
        return ToolResult.of(call, "Remembered as '" + written.id() + "'.");
      } catch (IllegalArgumentException invalid) {
        // A failed result, not an exception: the model can read this and try again.
        return ToolResult.failed(call, invalid.getMessage());
      }
    }
  }

  /** Replaces a note that the model has an id for. */
  private static final class Revise {

    private final Notebook notebook;

    private Revise(Notebook notebook) {
      this.notebook = notebook;
    }

    @ToolMethod(
        name = "revise",
        value =
            "Replace a note that already exists, using its id exactly as it appears in your"
                + " notebook index. If you do not have an id from the index, file a new note with"
                + " remember instead.")
    public ToolResult revise(
        ToolContext<?> context,
        Block.ToolCall call,
        @Schema(description = "The id of the note to replace, exactly as it appears in your index")
            String id,
        @Schema(description = HOOK) String hook,
        @Schema(description = "The replacement text") String body) {
      try {
        return notebook
            .revise(context.agentId(), id, hook, body)
            .map(revised -> ToolResult.of(call, "Replaced '" + revised.id() + "'."))
            .orElseGet(() -> unknown(call, id));
      } catch (IllegalArgumentException invalid) {
        return ToolResult.failed(call, invalid.getMessage());
      }
    }
  }

  /** Reads one note back. */
  private static final class Recall {

    private final Notebook notebook;

    private Recall(Notebook notebook) {
      this.notebook = notebook;
    }

    @ToolMethod(
        name = "recall",
        value = "Read one of your notes in full, by the id shown in your notebook index.")
    public ToolResult recall(
        ToolContext<?> context,
        Block.ToolCall call,
        @Schema(description = "The id of the note, exactly as it appears in your index")
            String id) {
      return notebook
          .find(context.agentId(), id)
          .map(entry -> ToolResult.of(call, entry.body()))
          // An error the model can act on: it can see the index, so it can correct itself.
          .orElseGet(() -> unknown(call, id));
    }
  }

  /** Drops a note. */
  private static final class Forget {

    private final Notebook notebook;

    private Forget(Notebook notebook) {
      this.notebook = notebook;
    }

    @ToolMethod(name = "forget", value = "Delete one of your notes by id.")
    public ToolResult forget(
        ToolContext<?> context,
        Block.ToolCall call,
        @Schema(description = "The id of the note to forget") String id) {
      notebook.forget(context.agentId(), id);
      return ToolResult.of(call, "Forgotten '" + id + "'.");
    }
  }
}
