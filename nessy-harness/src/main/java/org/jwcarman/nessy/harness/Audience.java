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
import java.util.concurrent.BlockingQueue;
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
 * The listeners of one harness. A thread of its own tells them, one event after another, so that
 * whoever hands an event over goes straight on. What the listeners cannot keep up with is dropped
 * beyond {@link #CAPACITY}, with one warning. Nothing here throws to whoever hands an event over.
 */
final class Audience implements AutoCloseable {

  /** How many events may wait to be told, and how many async listeners may be at work at once. */
  static final int CAPACITY = 10_000;

  private static final Logger LOG = LoggerFactory.getLogger(Audience.class);

  private final AgentType type;
  private final List<NarrationListener> listeners;
  private final BlockingQueue<Narrated> waiting = new LinkedBlockingQueue<>(CAPACITY);
  private final Semaphore apart = new Semaphore(CAPACITY);
  private final AtomicBoolean warned = new AtomicBoolean();
  private final Thread teller;
  private volatile boolean closed;

  Audience(AgentType type, List<NarrationListener> listeners) {
    this.type = type;
    this.listeners = List.copyOf(listeners);
    this.teller = Thread.ofVirtual().name("nessy-narration").unstarted(this::tellInTurn);
    if (listening()) {
      teller.start();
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

  /** Stops telling, without waiting for a listener. What has not been told may be dropped. */
  @Override
  public void close() {
    closed = true;
    waiting.clear();
    teller.interrupt();
  }

  private void hand(Narrated narrated) {
    if (listening() && !closed && !waiting.offer(narrated)) {
      dropped();
    }
  }

  private void dropped() {
    if (warned.compareAndSet(false, true)) {
      LOG.warn(
          "{}: the listeners are too far behind; what does not fit is dropped from now on,"
              + " and this is not said again",
          type.value());
    }
  }

  private void tellInTurn() {
    try {
      while (!closed) {
        var next = waiting.take();
        listeners.forEach(listener -> tell(listener, next));
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private void tell(NarrationListener listener, Narrated narrated) {
    if (listener instanceof NarrationListener.Async(var delegate)) {
      if (!apart.tryAcquire()) {
        dropped();
        return;
      }
      Thread.ofVirtual()
          .name("nessy-listener")
          .start(() -> {
            try {
              call(delegate, narrated);
            } finally {
              apart.release();
            }
          });
      return;
    }
    call(listener, narrated);
    // Only closing interrupts, and that is seen by its flag. One a listener left behind is not
    // to end the telling.
    Thread.interrupted();
  }

  private void call(NarrationListener listener, Narrated narrated) {
    try {
      listener.on(narrated);
    } catch (Exception | AssertionError | LinkageError | StackOverflowError e) {
      // Its message may quote what was heard, so only its kind is said above DEBUG.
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
}
