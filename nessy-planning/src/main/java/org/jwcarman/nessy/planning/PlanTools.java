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
package org.jwcarman.nessy.planning;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.jwcarman.nessy.api.AgentId;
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
 * The plan on an agent: the one tool a model keeps its plan with, {@code update_plan}, and the plan
 * in the ambient it is shown.
 *
 * <p><b>Wholesale replacement, not CRUD.</b> The model sends the ENTIRE task list every time
 * anything changes. That is the shape models are trained on, and it survives a call that is made
 * again: a replayed wholesale write stores the identical list, with no task ids to keep straight
 * and no merge to get wrong. An empty list clears the plan.
 *
 * <p>A plan cleared in a turn leaves what the turn was shown before. The tool's result is what says
 * that the plan is cleared.
 *
 * <p>The notebook mints ids, and a plan does not. A plan is small enough to resend whole, so
 * replacement is atomic and safe to repeat; a notebook is not, so it needs addressable notes.
 */
public final class PlanTools {

  /** The name of the plan in the ambient the model is shown. */
  private static final String KIND = "plan";

  private static final Logger log = LoggerFactory.getLogger(PlanTools.class);

  private PlanTools() {}

  /**
   * Installs the plan on an agent: the current plan as ambient, and the tool that changes it,
   * approved without asking, since it changes only what the agent keeps for itself.
   *
   * <p>The plan is read before every model call, so what the model sees is the plan as it stands.
   * An agent with no plan is shown nothing: a heading over no tasks tells the model it has a plan,
   * which is a claim.
   *
   * <p>The store passed in keeps the plans of one agent type, so a caller that installs the feature
   * for several types builds one store for each.
   */
  public static Customizer<HarnessConfig> feature(Plans store) {
    Objects.requireNonNull(store, "store must not be null");
    return config -> {
      config
          .ambient(KIND, (agentId, _) -> shown(store, agentId))
          .toolMethods(new Update(store), Approver.allow());
      // Says so, because a tool nobody wired by hand is otherwise a mystery in the logs.
      log.info(
          "NESSY PLAN: agent type '{}' keeps a plan (update_plan)", config.agentType().value());
    };
  }

  private static @Nullable String shown(Plans store, AgentId agentId) {
    return store.find(agentId).filter(plan -> !plan.isEmpty()).map(PlanTools::render).orElse(null);
  }

  /** A checklist, in the model's own order. */
  static String render(Plan plan) {
    StringBuilder text = new StringBuilder();
    for (Plan.Task task : plan.tasks()) {
      text.append(marker(task.status())).append(' ').append(task.title()).append('\n');
    }
    return text.append("Keep this current with the update_plan tool as you work.").toString();
  }

  private static String marker(Plan.Status status) {
    return switch (status) {
      case PENDING -> "- [ ]";
      case IN_PROGRESS -> "- [>]";
      case DONE -> "- [x]";
    };
  }

  /** One task as the model writes it. {@link Plan.Task} grows no schema annotations. */
  record PlannedTask(
      @Schema(description = "What this step is") String title,
      @Schema(description = "PENDING, IN_PROGRESS or DONE") Plan.Status status) {}

  private static final class Update {

    private final Plans store;

    private Update(Plans store) {
      this.store = store;
    }

    @ToolMethod(
        name = "update_plan",
        value =
            "Record or update your task list for multi-step work. Send the COMPLETE list every"
                + " time, including unchanged tasks — this replaces the whole plan. Keep at most"
                + " one task IN_PROGRESS, and mark tasks DONE as you finish them. An empty list"
                + " clears the plan.")
    public ToolResult updatePlan(
        ToolContext<?> context,
        Block.ToolCall call,
        @Schema(
                description =
                    "The complete task list, in order. Send every task every time, including the"
                        + " ones that have not changed. An empty list clears the plan.")
            List<PlannedTask> tasks) {
      try {
        Plan plan =
            new Plan(
                tasks.stream().map(task -> new Plan.Task(task.title(), task.status())).toList());
        store.save(context.agentId(), plan);
        return ToolResult.of(call, confirm(plan));
      } catch (IllegalArgumentException invalid) {
        // A failed result, not an exception: the model can read this and send a better list.
        return ToolResult.failed(call, invalid.getMessage());
      }
    }

    /** One line the model reads back, so it knows the plan it now has. */
    private static String confirm(Plan plan) {
      if (plan.isEmpty()) {
        return "Plan cleared.";
      }
      long inProgress = count(plan, Plan.Status.IN_PROGRESS);
      long done = count(plan, Plan.Status.DONE);
      return "Plan updated: %d tasks (%d in progress, %d done)."
          .formatted(plan.tasks().size(), inProgress, done);
    }

    private static long count(Plan plan, Plan.Status status) {
      return plan.tasks().stream().filter(task -> task.status() == status).count();
    }
  }
}
