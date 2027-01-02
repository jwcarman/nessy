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

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.sql.DataSource;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Awaited;
import org.jwcarman.nessy.harness.HarnessFactory;
import org.jwcarman.nessy.harness.TellHarness;
import org.jwcarman.varve.InferenceOptions;
import org.jwcarman.varve.InferenceProvider;
import org.jwcarman.varve.tool.annotation.ToolMethod;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.PlatformTransactionManager;

@SpringBootApplication
class PaymentApplication {

  static final AgentType PAYMENTS = new AgentType("payments");

  record Invoice(String number, int amount) {}

  static class Bank {

    private final List<String> sent = new CopyOnWriteArrayList<>();

    @ToolMethod(name = "pay", value = "Pays an invoice.")
    public String pay(
        @Schema(description = "The invoice to pay") String invoice,
        @Schema(description = "How much, in dollars") int amount) {
      sent.add(invoice);
      return "Sent " + amount + " for " + invoice + ".";
    }

    List<String> sent() {
      return sent;
    }
  }

  @Bean
  Bank bank() {
    return new Bank();
  }

  @Bean
  HarnessFactory harnessFactory(DataSource dataSource, PlatformTransactionManager transactions) {
    return HarnessFactory.of(dataSource, transactions);
  }

  /** Every payment waits for a person. */
  @Bean
  TellHarness<Invoice> payments(HarnessFactory factory, InferenceProvider model, Bank bank) {
    return factory
        .harness(PAYMENTS.value())
        .input(Invoice.class)
        .instructions("You pay invoices.")
        .inference(model, InferenceOptions.of("claude-sonnet-5-5"))
        .toolMethods(bank, _ -> Awaited.deferred())
        .build();
  }

  @Bean
  ApplicationRunner startAgents(HarnessFactory factory) {
    return _ -> factory.start();
  }
}
