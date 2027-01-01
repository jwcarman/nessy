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
package org.jwcarman.nessy.summaries;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jwcarman.nessy.api.Stringifier;
import org.jwcarman.nessy.api.tool.ToolConfig;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.Block.ToolCall;
import org.jwcarman.varve.Exchange;
import org.jwcarman.varve.ToolResult;
import org.jwcarman.varve.Turn;

/**
 * Turns as a summarizing model is shown them: one line per thing that happened.
 *
 * <p>A call is {@code assistant did: <call> -- <how it ended>}, where the call and its result are
 * each made one line and cut to {@link ToolConfig#DEFAULT_LINE_LIMIT} characters, keeping both
 * ends. Every line of what was said after the first is indented four spaces, so only the lines
 * written here begin at the left margin. A refused turn is one line that shows none of it. Vendor
 * data and ambient information are left out.
 */
final class TurnText {

  private static final Stringifier<String> ONE_LINE =
      Stringifier.<String>byToString().dropMiddle(ToolConfig.DEFAULT_LINE_LIMIT);

  private static final Pattern LINE_BREAK = Pattern.compile("\\R");

  private TurnText() {}

  /**
   * @param turns finished turns, oldest first
   * @return their lines, each ending with a line break
   */
  static String of(List<Turn> turns) {
    var out = new StringBuilder();
    turns.forEach(turn -> write(out, turn));
    return out.toString();
  }

  /** The text with every line after the first indented four spaces. A blank line stays empty. */
  static String indented(String text) {
    var lines = LINE_BREAK.split(text, -1);
    var out = new StringBuilder(lines[0]);
    for (int i = 1; i < lines.length; i++) {
      out.append('\n');
      if (!lines[i].isEmpty()) {
        out.append("    ").append(lines[i]);
      }
    }
    return out.toString();
  }

  private static void write(StringBuilder out, Turn turn) {
    var result = turn.result().orElse(null);
    if (result instanceof Turn.Result.Refused) {
      line(out, "(a message was withdrawn)");
      return;
    }
    line(out, "user: " + indented(words(turn.input())));
    turn.exchanges().forEach(exchange -> write(out, exchange));
    if (result instanceof Turn.Result.Answered answered) {
      line(out, "assistant: " + indented(words(answered.content())));
    } else if (result instanceof Turn.Result.Failed) {
      line(out, "(the assistant could not answer)");
    }
  }

  private static void write(StringBuilder out, Exchange exchange) {
    var said = words(exchange.request());
    if (!said.isBlank()) {
      line(out, "assistant: " + indented(said));
    }
    var unsaid = new ArrayList<>(exchange.results());
    for (ToolCall call : exchange.calls()) {
      var result = resultOf(call, unsaid);
      unsaid.remove(result);
      line(
          out,
          "assistant did: "
              + ONE_LINE.stringify(call.tool() + "(" + call.arguments() + ")")
              + " -- "
              + ending(result));
    }
  }

  /**
   * The first result not yet written that has the call's id. Calls of one exchange may share an id,
   * and then they take the results of that id in order. An exchange holds as many results as calls,
   * so there is always one left for each.
   */
  private static ToolResult resultOf(ToolCall call, List<ToolResult> unsaid) {
    return unsaid.stream()
        .filter(result -> result.callId().equals(call.id()))
        .findFirst()
        .orElseGet(unsaid::getFirst);
  }

  private static String ending(ToolResult result) {
    var how = result.failed() ? "failed" : "succeeded";
    var said = ONE_LINE.stringify(words(result.content()));
    return said.isEmpty() ? how : how + ": " + said;
  }

  /** Text and commentary, and what a picture or document is. Calls and vendor data say nothing. */
  private static String words(List<? extends Block> blocks) {
    return blocks.stream()
        .map(block ->
            switch (block) {
              case Block.Text(String text) -> text;
              case Block.Commentary(String text) -> text;
              case Block.Media media -> named(media);
              case Block.ToolCall _, Block.VendorData _ -> "";
            })
        .filter(text -> !text.isEmpty())
        .collect(Collectors.joining("\n"));
  }

  private static String named(Block.Media media) {
    return media
        .name()
        .map(name -> "[" + media.mediaType() + " \"" + name + "\"]")
        .orElse("[" + media.mediaType() + "]");
  }

  private static void line(StringBuilder out, String line) {
    out.append(line).append('\n');
  }
}
