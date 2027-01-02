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

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.tool.annotation.ToolMethod;

/**
 * The chat agent's tools. They are in two classes because each class is given to the agent with one
 * approver: counting days runs at once, and sending an email waits for a person.
 */
public final class ChatTools {

  private ChatTools() {}

  /** Something a model is bad at and a tool is good at. */
  public static final class Calendar {

    @ToolMethod(
        name = "days_until",
        value =
            "Counts the whole days from today until a given ISO-8601 date. Negative if it is past.")
    public ToolResult daysUntil(
        Block.ToolCall call,
        @Schema(description = "The target date, as ISO-8601: 2026-12-25") String date) {
      try {
        long days = ChronoUnit.DAYS.between(LocalDate.now(), LocalDate.parse(date));
        return ToolResult.of(call, days + " days");
      } catch (DateTimeParseException _) {
        // A failed result, not an exception: the model can read this and try a better date.
        return ToolResult.failed(call, "'" + date + "' is not an ISO-8601 date like 2026-12-25");
      }
    }
  }

  /**
   * Sends mail, or would. It sends nothing, so that the example is safe to run, but it has the
   * shape of what approval protects: it reaches outward and cannot be taken back. The tool knows
   * nothing of approval; that is said where the agent is given the tool.
   */
  public static final class Email {

    /** One mail that was sent. */
    public record Sent(String to, String subject, String body) {}

    private final List<Sent> sent = new CopyOnWriteArrayList<>();

    @ToolMethod(
        name = "send_email",
        value =
            "Sends an email. A person must approve every send, so say what you intend to send and"
                + " expect to wait.")
    public String send(
        @Schema(description = "Recipient address") String to,
        @Schema(description = "Subject line") String subject,
        @Schema(description = "Message body") String body) {
      sent.add(new Sent(to, subject, body));
      return "sent to " + to;
    }

    /** What this tool has done, newest last. */
    public List<Sent> sent() {
      return List.copyOf(sent);
    }
  }
}
