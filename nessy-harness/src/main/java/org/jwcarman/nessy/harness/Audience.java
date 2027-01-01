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

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.Narrated;
import org.jwcarman.nessy.api.Narration;
import org.jwcarman.nessy.api.NarrationListener;
import org.jwcarman.nessy.backend.event.AgentEvent;
import org.jwcarman.nessy.engine.core.StoryEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The listeners of one harness. Once started, a thread of its own tells them, one event after
 * another, so that whoever hands an event over goes straight on. What is handed over before then
 * waits. What the listeners cannot keep up with is dropped beyond {@link #CAPACITY}, with one
 * warning. Nothing here throws to whoever hands an event over, and nothing a listener throws goes
 * further than the log.
 */
final class Audience implements AutoCloseable {

  /**
   * How many events may wait to be told, and how many calls one async listener may have at work.
   */
  static final int CAPACITY = 10_000;

  private static final Logger LOG = LoggerFactory.getLogger(Audience.class);

  private final AgentType type;
  private final List<Listening> listeners;
  private final Set<Thread> apart = ConcurrentHashMap.newKeySet();
  private final BlockingQueue<Narrated> waiting = new LinkedBlockingQueue<>(CAPACITY);
  private final AtomicBoolean warned = new AtomicBoolean();
  private final Thread teller;
  private volatile boolean closed;

  Audience(AgentType type, List<NarrationListener> listeners) {
    this.type = type;
    this.listeners = listeners.stream().map(Listening::new).toList();
    this.teller = Thread.ofVirtual().name("nessy-narration").unstarted(this::tellInTurn);
  }

  /** Starts telling, if anybody listens. Calling it again does nothing. */
  synchronized void start() {
    if (listening() && teller.getState() == Thread.State.NEW) {
      teller.start();
    }
  }

  /** A listener, and for an async one the calls it may still start. */
  private record Listening(NarrationListener listener, Semaphore room) {
    Listening(NarrationListener listener) {
      this(listener, new Semaphore(CAPACITY));
    }
  }

  boolean listening() {
    return !listeners.isEmpty();
  }

  /** A signal that is heard only as it happens. */
  void live(AgentId agentId, Narration.Live event) {
    hand(Narrated.live(type, agentId, event));
  }

  /**
   * A saved event, told as {@link StoryEvents} has it.
   *
   * @param at when it was saved
   */
  void story(AgentId agentId, AgentEvent event, Instant at) {
    hand(Narrated.story(type, agentId, StoryEvents.of(event), event.seq(), at));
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

  private void hand(Narrated narrated) {
    if (listening() && !closed && !waiting.offer(narrated)) {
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
        for (var listening : listeners) {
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

  private void tell(Listening listening, Narrated narrated) {
    if (listening.listener() instanceof NarrationListener.Async(var delegate)) {
      tellApart(delegate, listening.room(), narrated);
      return;
    }
    call(listening.listener(), narrated);
    // Only closing interrupts, and that is seen by its flag. One a listener left behind is not
    // to end the telling.
    Thread.interrupted();
  }

  private void tellApart(NarrationListener listener, Semaphore room, Narrated narrated) {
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
                  call(listener, narrated);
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
      failed(narrated, e);
    }
  }

  private void call(NarrationListener listener, Narrated narrated) {
    try {
      listener.on(narrated);
    } catch (Throwable e) {
      // All of it is caught: these threads are only for calling others' code, and what got past
      // would end the telling and be printed.
      failed(narrated, e);
    }
  }

  /** A failure's message may quote what was heard, so only its kind is said above DEBUG. */
  private void failed(Narrated narrated, Throwable e) {
    if (!closed) {
      LOG.warn(
          "{}/{}: a listener threw {} on {}",
          type.value(),
          narrated.agentId().value(),
          e.getClass().getName(),
          narrated.event().getClass().getSimpleName());
    }
    LOG.debug("{}/{}: a listener threw", type.value(), narrated.agentId().value(), e);
  }
}
