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

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;

/** What the steps of the builder allow to be written. Each snippet is compiled, and none is run. */
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class HarnessPathsTest {

  /** What the snippets' agents are told. */
  record Reading(String sensor, String summary) {}

  /** The facts of the snippets' agents. */
  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  sealed interface Seen {
    @JsonTypeName("high")
    record High(String sensor) implements Seen {}
  }

  @Test
  void an_agent_is_told_after_input_and_instructions() {
    assertThat(
            compile(
                """
                TellHarness<Reading> told =
                    agents.harness("a").input(Reading.class).instructions("x").build();
                """))
        .isEmpty();
  }

  @Test
  void facts_come_before_the_instructions_and_not_after() {
    assertThat(
            compile(
                """
                agents.harness("a").input(Reading.class)
                    .facts(Seen.class, facts -> {}).instructions("x").build();
                """))
        .isEmpty();

    assertThat(
            compile(
                """
                agents.harness("a").input(Reading.class)
                    .instructions("x").facts(Seen.class, facts -> {}).build();
                """))
        .singleElement()
        .asString()
        .contains("cannot find symbol", "method facts");
  }

  @Test
  void nothing_is_built_without_instructions() {
    assertThat(compile("agents.harness(\"a\").input(String.class).instructions(\"x\").build();"))
        .isEmpty();

    assertThat(compile("agents.harness(\"a\").input(String.class).build();"))
        .singleElement()
        .asString()
        .contains("cannot find symbol", "method build");
  }

  @Test
  void nothing_is_built_without_an_input() {
    assertThat(compile("agents.harness(\"a\").input(String.class).instructions(\"x\").build();"))
        .isEmpty();

    assertThat(compile("agents.harness(\"a\").build();"))
        .singleElement()
        .asString()
        .contains("cannot find symbol", "method build");
    assertThat(compile("agents.harness(\"a\").instructions(\"x\").build();"))
        .singleElement()
        .asString()
        .contains("cannot find symbol", "method instructions");
  }

  @Test
  void a_subagent_has_nothing_to_call() {
    var built =
        """
        Subagent other =
            agents.harness("a").input(Reading.class).instructions("x")
                .answer(String.class).subagent("n", "d").build();
        """;
    assertThat(compile(built)).isEmpty();

    assertThat(compile(built + "other.ask(null, null);"))
        .singleElement()
        .asString()
        .contains("cannot find symbol", "method ask");
    assertThat(compile(built + "other.tell(null, null);"))
        .singleElement()
        .asString()
        .contains("cannot find symbol", "method tell");
  }

  @Test
  void a_harness_is_not_a_subagent() {
    var built =
        """
        TellHarness<Reading> told =
            agents.harness("a").input(Reading.class).instructions("x").build();
        """;
    assertThat(compile(built)).isEmpty();

    assertThat(
            compile(
                built
                    + """
                    agents.harness("b").input(String.class).instructions("x")
                        .tool(told, Approver.allow());
                    """))
        .singleElement()
        .asString()
        .contains("no suitable method", "tool");
  }

  @Test
  void an_answer_alone_builds_nothing() {
    assertThat(
            compile(
                """
                agents.harness("a").input(String.class).instructions("x")
                    .answer(String.class).subagent("n", "d").build();
                """))
        .isEmpty();

    assertThat(
            compile(
                """
                agents.harness("a").input(String.class).instructions("x")
                    .answer(String.class).build();
                """))
        .singleElement()
        .asString()
        .contains("cannot find symbol", "method build");
  }

  @Test
  void an_asked_agent_has_no_tell() {
    var built =
        """
        AskHarness<Reading, String, Reading> asked =
            agents.harness("a").input(Reading.class).instructions("x")
                .deliver(Reading.class, (to, outcome) -> {}).build();
        """;
    assertThat(compile(built)).isEmpty();

    assertThat(compile(built + "asked.tell(null, null);"))
        .singleElement()
        .asString()
        .contains("cannot find symbol", "method tell");
  }

  @Test
  void an_answer_leads_to_a_recipient_or_a_subagent() {
    assertThat(
            compile(
                """
                AskHarness<String, Integer, Reading> two =
                    agents.harness("a").input(String.class).instructions("x")
                        .answer(Integer.class)
                        .deliver(Reading.class, (to, outcome) -> {}).build();
                AskHarness<String, Integer, Reading> three =
                    agents.harness("b").input(String.class).instructions("x")
                        .answer(Integer.class)
                        .deliver(Reading.class, (to, outcome, delivery) -> {}).build();
                Subagent other =
                    agents.harness("c").input(String.class).instructions("x")
                        .answer(Integer.class).subagent("n", "d").build();
                """))
        .isEmpty();

    assertThat(
            compile(
                """
                agents.harness("a").input(String.class).instructions("x")
                    .answer(Integer.class).turnPolicy(null);
                """))
        .singleElement()
        .asString()
        .contains("cannot find symbol", "method turnPolicy");
  }

  @Test
  void an_agent_with_a_backlog_policy_cannot_be_asked() {
    var settled =
        """
        agents.harness("a").input(Reading.class).instructions("x")
            .backlogPolicy(BacklogPolicy.keepLatest())\
        """;
    assertThat(compile("TellHarness<Reading> told = " + settled + ".build();")).isEmpty();

    assertThat(compile(settled + ".deliver(Reading.class, (to, outcome) -> {});"))
        .singleElement()
        .asString()
        .contains("cannot find symbol", "method deliver");
    assertThat(compile(settled + ".answer(String.class);"))
        .singleElement()
        .asString()
        .contains("cannot find symbol", "method answer");
  }

  @Test
  void an_answer_leaves_no_backlog_policy() {
    var built = "agents.harness(\"a\").input(Reading.class).instructions(\"x\")";
    assertThat(compile(built + ".backlogPolicy(BacklogPolicy.keepAll()).build();")).isEmpty();

    assertThat(compile(built + ".answer(String.class).backlogPolicy(BacklogPolicy.keepAll());"))
        .singleElement()
        .asString()
        .contains("cannot find symbol", "method backlogPolicy");
  }

  /**
   * The errors of compiling a statement that uses {@code agents}, a {@code HarnessFactory}, against
   * the class path of the tests.
   */
  private static List<String> compile(String statement) {
    var source =
        """
        package org.jwcarman.nessy.harness;

        import org.jwcarman.nessy.api.BacklogPolicy;
        import org.jwcarman.nessy.api.tool.Approver;
        import org.jwcarman.nessy.harness.HarnessPathsTest.Reading;
        import org.jwcarman.nessy.harness.HarnessPathsTest.Seen;

        class Snippet {
          void make(HarnessFactory agents) {
            %s
          }
        }
        """
            .formatted(statement);
    var compiler = ToolProvider.getSystemJavaCompiler();
    var diagnostics = new DiagnosticCollector<JavaFileObject>();
    try (var files = new Discarding(compiler.getStandardFileManager(diagnostics, null, null))) {
      var options = List.of("-classpath", System.getProperty("java.class.path"), "-proc:none");
      compiler.getTask(null, files, diagnostics, options, null, List.of(sourceFile(source))).call();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    return diagnostics.getDiagnostics().stream()
        .filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)
        .map(diagnostic -> diagnostic.getMessage(Locale.ROOT))
        .toList();
  }

  private static JavaFileObject sourceFile(String source) {
    return new SimpleJavaFileObject(
        URI.create("string:///org/jwcarman/nessy/harness/Snippet.java"),
        JavaFileObject.Kind.SOURCE) {
      @Override
      public CharSequence getCharContent(boolean ignoreEncodingErrors) {
        return source;
      }
    };
  }

  /** Keeps no class files, as only the errors matter. */
  private static final class Discarding extends ForwardingJavaFileManager<StandardJavaFileManager> {

    private Discarding(StandardJavaFileManager files) {
      super(files);
    }

    @Override
    public JavaFileObject getJavaFileForOutput(
        JavaFileManager.Location location,
        String className,
        JavaFileObject.Kind kind,
        FileObject sibling) {
      return new SimpleJavaFileObject(
          URI.create("memory:///" + className.replace('.', '/') + kind.extension), kind) {
        @Override
        public OutputStream openOutputStream() {
          return OutputStream.nullOutputStream();
        }
      };
    }
  }
}
