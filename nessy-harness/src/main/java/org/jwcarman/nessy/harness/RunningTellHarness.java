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

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import org.jwcarman.codec.Codec;
import org.jwcarman.pawl.Pawl;
import org.jwcarman.pawl.Recorded;
import org.jwcarman.pawl.StateMachine;
import org.jwcarman.varve.Block;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/** One kind of agent, however many of them there are: its state machine and its backlog. */
final class RunningTellHarness<I> implements TellHarness<I>, AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(RunningTellHarness.class);

  private final AgentType type;
  private final Codec<I> codec;
  private final InputRenderer<I> renderer;
  private final Backlog backlog;
  private final TransactionTemplate transactions;
  private final StateMachine<AgentState, AgentCommand, AgentEvent> machine;

  RunningTellHarness(
      AgentType type,
      Class<I> inputType,
      TellHarnessConfig<I> config,
      Bindings bindings,
      Timing timing,
      Pawl pawl,
      Backlog backlog,
      TransactionTemplate transactions) {
    this.type = type;
    this.codec = Json.CODECS.create(inputType);
    this.renderer = config.renderer;
    this.backlog = backlog;
    this.transactions = transactions;
    // It may find work at once, before the machine is assigned.
    var started = new CompletableFuture<RunningTellHarness<I>>();
    this.machine =
        pawl.stateMachine(type.value(), new AgentRules(timing.retryPauses()))
            .taskHandler(
                new AgentTasks(
                    type,
                    config,
                    bindings,
                    timing,
                    id -> started.join().state(id),
                    id -> started.join().takeNext(id)))
            .start();
    started.complete(this);
  }

  @Override
  public TellOutcome tell(AgentId agentId, I input) {
    Objects.requireNonNull(agentId, "agentId");
    Objects.requireNonNull(input, "input");
    byte[] written = codec.encode(input);
    // Tried now, so that an input that cannot be used fails for whoever sent it.
    content(written);
    transactions.executeWithoutResult(status -> {
      backlog.lock(agentId);
      backlog.add(agentId, written);
      try {
        feed(agentId);
      } catch (Unusable e) {
        // The one at the front is not this sender's fault, and theirs is saved behind it.
        report(agentId, e);
      }
    });
    return new TellOutcome.Accepted();
  }

  /** Starts on the input at the front, if there is one and the agent is idle. */
  void takeNext(AgentId agentId) {
    transactions.executeWithoutResult(status -> {
      backlog.lock(agentId);
      try {
        feed(agentId);
      } catch (Unusable e) {
        report(agentId, e);
        throw e;
      }
    });
  }

  /** Says whether the agent had a use for the command. */
  boolean heard(AgentId agentId, AgentCommand command) {
    return !machine.tell(agentId.value().toString(), command).events().isEmpty();
  }

  AgentState state(AgentId agentId) {
    return machine.state(agentId.value().toString());
  }

  List<AgentEvent> events(AgentId agentId) {
    return machine.history(agentId.value().toString()).stream().map(Recorded::event).toList();
  }

  List<I> waiting(AgentId agentId) {
    return backlog.all(agentId).stream().map(codec::decode).toList();
  }

  @Override
  public void close() {
    machine.close();
  }

  private void feed(AgentId agentId) {
    backlog
        .front(agentId)
        .ifPresent(front -> {
          if (heard(agentId, new AgentCommand.Begin(usable(front)))) {
            backlog.remove(front);
          }
        });
  }

  private List<Block.InputContent> usable(Backlog.Waiting front) {
    try {
      return content(front.input());
    } catch (RuntimeException e) {
      throw new Unusable(e);
    }
  }

  private List<Block.InputContent> content(byte[] written) {
    var content = renderer.render(codec.decode(written));
    if (content == null || content.isEmpty()) {
      throw new IllegalArgumentException("the input renderer made nothing of the input");
    }
    return content;
  }

  private void report(AgentId agentId, Unusable e) {
    // Only the kind of failure: its message may quote the input.
    LOG.error(
        "{}/{}: the input at the front of the backlog cannot be read or rendered ({}); it stays"
            + " there until it can be",
        type.value(),
        agentId,
        e.getCause().getClass().getName());
  }

  /** The input at the front of a backlog cannot be read or rendered. */
  private static final class Unusable extends RuntimeException {
    private static final long serialVersionUID = 1L;

    Unusable(RuntimeException cause) {
      super("the input at the front of the backlog cannot be read or rendered", cause);
    }
  }
}
