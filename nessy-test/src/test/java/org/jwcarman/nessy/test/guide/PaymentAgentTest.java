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
package org.jwcarman.nessy.test.guide;

import static org.assertj.core.api.Assertions.assertThat;
import static org.jwcarman.nessy.test.guide.PaymentApplication.PAYMENTS;

import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jwcarman.mimeo.MimeoDatabase;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.harness.HarnessFactory;
import org.jwcarman.nessy.harness.TellHarness;
import org.jwcarman.nessy.test.ScriptedModel;
import org.jwcarman.nessy.test.TestAgent;
import org.jwcarman.nessy.test.guide.PaymentApplication.Bank;
import org.jwcarman.nessy.test.guide.PaymentApplication.Invoice;
import org.jwcarman.varve.InferenceProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

@Tag("container")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
@SpringBootTest
@MimeoDatabase
class PaymentAgentTest {

  @TestConfiguration
  static class Model {
    @Bean
    InferenceProvider model() {
      return ScriptedModel.calls(
              "pay",
              """
              {"invoice": "INV-7", "amount": 950}
              """)
          .thenAnswers("Paid.");
    }
  }

  @Autowired TellHarness<Invoice> payments;
  @Autowired HarnessFactory factory;
  @Autowired Bank bank;

  @Test
  void a_payment_waits_for_a_person() {
    var id = AgentId.random();
    var agent = TestAgent.of(factory, PAYMENTS, id);

    payments.tell(id, new Invoice("INV-7", 950));

    var request = agent.awaitApproval();
    assertThat(bank.sent()).isEmpty();

    agent.approve(request);

    assertThat(agent.awaitAnswer()).isEqualTo("Paid.");
    assertThat(bank.sent()).containsExactly("INV-7");
  }
}
