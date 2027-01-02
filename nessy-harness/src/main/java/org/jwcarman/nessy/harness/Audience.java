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

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.TurnId;
import org.jwcarman.nessy.api.tool.CallId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The listeners of one harness, and the harnesses that are told what its agents do because they are
 * subagents of theirs. Once started, a thread of its own tells the listeners, one event after
 * another, so that whoever hands an event over goes straight on. What is handed over before then
 * waits. What the listeners cannot keep up with is dropped beyond {@link #CAPACITY}, with one
 * warning. Nothing here throws to whoever hands an event over. What a listener throws is logged by
 * its class, and at DEBUG with its stack too, never with its message, which may quote what it
 * heard.
 */
final class Audience implements AutoCloseable {

  /**
   * How many events may wait to be told, and how many calls one async listener may have at work.
   */
  static final int CAPACITY = 10_000;

  private static final Logger LOG = LoggerFactory.getLogger(Audience.class);

  /** The call of a parent agent that waits for a subagent. */
  record Caller(AgentId agentId, TurnId turnId, CallId callId) {}

  /**
   * A harness that has this one's agents as a tool.
   *
   * @param audience its listeners
   * @param waitingFor the call of one of its agents that waits for an agent of this harness, if one
   *     does
   */
  record Parent(Audience audience, Function<AgentId, Optional<Caller>> waitingFor) {}

  /** A parent that hears an agent below it, and the call through which it does. */
  private record Hop(Audience audience, Caller caller) {}

  /** Something waiting to be told, and to whom. */
  private record Told(AgentId agentId, TurnEvent event, List<Listening> to) {}

  private final AgentType type;
  private final List<Listening> own;
  private final List<Listening> all;
  private final List<Parent> parents = new CopyOnWriteArrayList<>();
  private final Set<Thread> apart = ConcurrentHashMap.newKeySet();
  private final BlockingQueue<Told> waiting = new LinkedBlockingQueue<>(CAPACITY);
  private final AtomicBoolean warned = new AtomicBoolean();
  private final Thread teller;
  private volatile boolean closed;

  /**
   * @param everyAgents the listeners that every harness has, which hear this one's agents only
   */
  Audience(AgentType type, List<TurnListener> everyAgents) {
    this(type, everyAgents, List.of());
  }

  /**
   * @param everyAgents the listeners that every harness has, which hear this one's agents only
   * @param own the listeners of this harness alone, which hear its subagents too
   */
  Audience(AgentType type, List<TurnListener> everyAgents, List<TurnListener> own) {
    this.type = type;
    this.own = own.stream().map(Listening::new).toList();
    this.all = Stream.concat(everyAgents.stream().map(Listening::new), this.own.stream()).toList();
    this.teller = Thread.ofVirtual().name("nessy-turn-events").unstarted(this::tellInTurn);
  }

  /** Starts telling, if this harness has listeners. Calling it again does nothing. */
  synchronized void start() {
    if (!all.isEmpty() && teller.getState() == Thread.State.NEW) {
      teller.start();
    }
  }

  /** From now on, what this harness's agents do is heard by a parent too. */
  void under(Parent parent) {
    parents.add(parent);
  }

  /** A listener, and for an async one the calls it may still start. */
  private record Listening(TurnListener listener, Semaphore room) {
    Listening(TurnListener listener) {
      this(listener, new Semaphore(CAPACITY));
    }

    /** The listener that was given, whether or not it is to be called apart. */
    TurnListener itself() {
      return listener instanceof AsyncListener(var delegate) ? delegate : listener;
    }
  }

  /** Whether anybody hears what this harness's agents do. */
  boolean listening() {
    return !all.isEmpty() || heardAbove();
  }

  /** Whether a parent, or a parent of a parent, hears what this harness's agents do. */
  boolean heardAbove() {
    return parents.stream().anyMatch(parent -> parent.audience().hearsSubagents());
  }

  private boolean hearsSubagents() {
    return !own.isEmpty() || heardAbove();
  }

  /**
   * Where what one agent does is heard. The calls that wait for it are looked for here, once, and
   * only if somebody above listens.
   */
  Voice voice(AgentId agentId) {
    List<Hop> above = new ArrayList<>();
    try {
      climb(agentId, above);
    } catch (RuntimeException e) {
      // Listeners watch, and nothing depends on them. Its message may quote what was stored.
      LOG.warn(
          "{}/{}: the call that waits for this agent was not found: {}",
          type.value(),
          agentId.value(),
          e.getClass().getName());
      LOG.debug(
          "{}/{}: the call was not found",
          type.value(),
          agentId.value(),
          new AgentTasks.Unquoted(e));
    }
    return new Voice(agentId, above);
  }

  private void climb(AgentId agentId, List<Hop> found) {
    for (Parent parent : parents) {
      if (parent.audience().hearsSubagents()) {
        var caller = parent.waitingFor().apply(agentId);
        if (caller.isPresent()) {
          var above = caller.get().agentId();
          found.add(new Hop(parent.audience(), caller.get()));
          parent.audience().climb(above, found);
          return;
        }
      }
    }
  }

  /** Tells what one agent does, to its harness's listeners and to those above. */
  final class Voice {

    private final AgentId agentId;
    private final List<Hop> above;

    private Voice(AgentId agentId, List<Hop> above) {
      this.agentId = agentId;
      this.above = above;
    }

    void tell(TurnEvent event) {
      hand(agentId, event, all);
      above(event);
    }

    /** To the parents only, each under its own agent, wrapped once for each level. */
    void above(TurnEvent event) {
      if (above.isEmpty()) {
        return;
      }
      // Nobody is told one event twice: whoever hears it at one level is passed over higher up.
      Set<TurnListener> heard = Collections.newSetFromMap(new IdentityHashMap<>());
      all.forEach(listening -> heard.add(listening.itself()));
      TurnEvent wrapped = event;
      for (Hop hop : above) {
        wrapped =
            new TurnEvent.SubagentEvent(hop.caller().turnId(), hop.caller().callId(), wrapped);
        var unheard =
            hop.audience().own.stream()
                .filter(listening -> !heard.contains(listening.itself()))
                .toList();
        unheard.forEach(listening -> heard.add(listening.itself()));
        hop.audience().hand(hop.caller().agentId(), wrapped, unheard);
      }
    }
  }

  /**
   * Tells one event, once the transaction that is open on this thread has committed, or at once if
   * none is. The event is made then, and nothing is made or looked for if nobody listens.
   */
  void tellAfterCommit(AgentId agentId, Supplier<TurnEvent> event) {
    if (!listening()) {
      return;
    }
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      tellMade(agentId, event);
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            tellMade(agentId, event);
          }
        });
  }

  private void tellMade(AgentId agentId, Supplier<TurnEvent> event) {
    try {
      voice(agentId).tell(event.get());
    } catch (RuntimeException e) {
      // Listeners watch, and nothing depends on them. Its message may quote what was stored.
      LOG.warn(
          "{}/{}: an event could not be told: {}",
          type.value(),
          agentId.value(),
          e.getClass().getName());
      LOG.debug(
          "{}/{}: an event could not be told",
          type.value(),
          agentId.value(),
          new AgentTasks.Unquoted(e));
    }
  }

  /** Tells this harness's own listeners, with nothing looked for above. */
  void tell(AgentId agentId, TurnEvent event) {
    hand(agentId, event, all);
  }

  /**
   * Stops telling, and interrupts the threads that are telling, without waiting for any of them.
   * What has not been told may be dropped, and no listener is called after this returns unless its
   * call was already on the way.
   */
  @Override
  public void close() {
    closed = true;
    waiting.clear();
    teller.interrupt();
    apart.forEach(Thread::interrupt);
  }

  private void hand(AgentId agentId, TurnEvent event, List<Listening> to) {
    if (!to.isEmpty() && !closed && !waiting.offer(new Told(agentId, event, to))) {
      dropped("the listeners are");
    }
  }

  private void dropped(String behind) {
    if (warned.compareAndSet(false, true)) {
      LOG.warn(
          "{}: {} too far behind; what does not fit is dropped from now on,"
              + " and this is not said again",
          type.value(),
          behind);
    }
  }

  private void tellInTurn() {
    try {
      while (!closed) {
        var next = waiting.take();
        for (var listening : next.to()) {
          // Closing may have come while the one before was being told.
          if (closed) {
            return;
          }
          tell(listening, next);
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private void tell(Listening listening, Told told) {
    if (listening.listener() instanceof AsyncListener(var delegate)) {
      tellApart(delegate, listening.room(), told);
      return;
    }
    call(listening.listener(), told);
    // Only closing interrupts, and that is seen by its flag. One a listener left behind is not
    // to end the telling.
    Thread.interrupted();
  }

  private void tellApart(TurnListener listener, Semaphore room, Told told) {
    if (!room.tryAcquire()) {
      dropped("an async listener is");
      return;
    }
    var thread =
        Thread.ofVirtual()
            .name("nessy-listener")
            .unstarted(() -> {
              try {
                // Closing may have missed this thread, or come before it ran.
                if (!closed) {
                  call(listener, told);
                }
              } finally {
                apart.remove(Thread.currentThread());
                room.release();
              }
            });
    // Known before it starts, so that closing either finds it or is seen by it.
    apart.add(thread);
    try {
      thread.start();
    } catch (Throwable e) {
      // It never ran, so nothing else gives back what was taken for it.
      apart.remove(thread);
      room.release();
      failed(told, e);
    }
  }

  private void call(TurnListener listener, Told told) {
    try {
      listener.on(told.agentId(), told.event());
    } catch (Throwable e) {
      // All of it is caught: these threads are only for calling others' code, and what got past
      // would end the telling and be printed.
      failed(told, e);
    }
  }

  /** A failure's message may quote what was heard, so only its kind is said above DEBUG. */
  private void failed(Told told, Throwable e) {
    if (!closed) {
      LOG.warn(
          "{}/{}: a listener threw {} on {}",
          type.value(),
          told.agentId().value(),
          e.getClass().getName(),
          told.event().getClass().getSimpleName());
    }
    // A listener's message may quote what it heard, so only the class and the stack are logged.
    LOG.debug(
        "{}/{}: a listener threw",
        type.value(),
        told.agentId().value(),
        new AgentTasks.Unquoted(e));
  }
}
