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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;

/** The module is written with what anybody else could write it with. */
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class PublicTypesOnlyTest {

  @Test
  void every_class_of_the_module_is_in_its_own_package() throws IOException, URISyntaxException {
    var classes =
        Path.of(
            SummarizedHistory.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    List<String> compiled;
    try (Stream<Path> files = Files.walk(classes)) {
      compiled =
          files
              .map(file -> classes.relativize(file).toString().replace('\\', '/'))
              .filter(file -> file.endsWith(".class"))
              .toList();
    }

    assertThat(compiled)
        .isNotEmpty()
        .allSatisfy(file -> assertThat(file).startsWith("org/jwcarman/nessy/summaries/"));
  }

  @Test
  void the_engines_summarizer_is_not_there_to_be_used() {
    var loader = SummarizedHistory.class.getClassLoader();

    assertThatThrownBy(() -> loader.loadClass("org.jwcarman.nessy.engine.chapter.ProseSummarizer"))
        .isInstanceOf(ClassNotFoundException.class);
  }
}
