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

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.ServerSocket;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.mimeo.Mimeo;
import org.jwcarman.nessy.harness.HarnessFactory;
import org.jwcarman.nessy.test.ScriptedModel;
import org.jwcarman.varve.InferenceProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

@Tag("container")
class ChatFailedStartTest {

  static final AtomicReference<HarnessFactory> MADE = new AtomicReference<>();

  @TestConfiguration(proxyBeanMethods = false)
  static class ScriptedModelConfiguration {
    @Bean
    InferenceProvider scriptedModels() {
      return ScriptedModel.answers("Noted.");
    }

    @Bean
    SmartInitializingSingleton remember(HarnessFactory factory) {
      return () -> MADE.set(factory);
    }
  }

  @Test
  void a_server_whose_port_is_taken_leaves_its_factory_closed() throws Exception {
    Mimeo.Database database = Mimeo.newDatabase();
    try (ServerSocket taken = new ServerSocket(0)) {
      SpringApplicationBuilder application =
          new SpringApplicationBuilder(ChatWebApplication.class, ScriptedModelConfiguration.class);
      String[] arguments = {
        "--server.port=" + taken.getLocalPort(),
        "--chat.provider=scriptedModels",
        "--spring.datasource.url=" + database.url(),
        "--spring.datasource.username=" + database.username(),
        "--spring.datasource.password=" + database.password()
      };

      assertThatThrownBy(() -> application.run(arguments)).isInstanceOf(Exception.class);

      HarnessFactory factory = MADE.get();
      assertThatThrownBy(factory::start).hasMessage("the factory is closed");
    }
  }
}
