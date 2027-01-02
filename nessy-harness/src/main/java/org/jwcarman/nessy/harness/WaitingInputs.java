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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.jwcarman.codec.Codec;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.BacklogItem;
import org.jwcarman.nessy.api.BacklogPolicy;
import org.jwcarman.nessy.api.Coalescing;
import org.springframework.dao.DataAccessResourceFailureException;

/**
 * What waits for one agent, as its policy sees it when one input arrives. Used once, in the
 * transaction that holds the backlog's lock.
 *
 * <p>An input that the policy writes back as it was read keeps the bytes it was saved with, and a
 * rewrite leaves its row alone, but for its place. Any other, such as a merged one, or one that the
 * policy changed where it lay, is saved anew, and is first read back and rendered.
 */
final class WaitingInputs<I> implements Coalescing<I> {

  /**
   * An input as the policy was given it.
   *
   * @param read as it reads back from {@code saved}, written again, which tells whether the policy
   *     has changed it since
   * @param arriving whether it is the one that arrived, or was read from a row that holds what this
   *     arrival wrote
   */
  private record Given<I>(BacklogItem<I> item, byte[] saved, byte[] read, boolean arriving) {}

  /**
   * A row that waits.
   *
   * @param input what was written down in it, or null if it is not compared
   */
  private record Held(Backlog.Waiting row, byte[] input) {}

  /** What one item of the policy's is to be saved as. */
  private record Saving(byte[] input, Instant arrivedAt, boolean ours) {}

  private final Backlog backlog;
  private final AgentId agentId;
  private final Class<I> inputType;
  private final Codec<I> codec;
  private final Consumer<I> usable;

  /** By the input itself, since two that are equal may have been saved as different bytes. */
  private final Map<I, List<Given<I>>> given = new IdentityHashMap<>();

  private final Set<UUID> written = new HashSet<>();

  /** What was written down in each row, so that no row is decrypted twice. */
  private final Map<UUID, byte[]> opened = new HashMap<>();

  /**
   * @param usable throws if an input cannot be rendered
   */
  WaitingInputs(
      Backlog backlog, AgentId agentId, Class<I> inputType, Codec<I> codec, Consumer<I> usable) {
    this.backlog = backlog;
    this.agentId = agentId;
    this.inputType = inputType;
    this.codec = codec;
    this.usable = usable;
  }

  /**
   * Has the policy decide what waits, now that an input has arrived.
   *
   * @param input as it is to be saved, which has been read back and rendered already
   * @return the rows that hold what this arrival wrote: the input itself or what was made of it,
   *     and not what waited before
   */
  Set<UUID> arrive(BacklogPolicy<I> policy, byte[] input, Instant arrivedAt) {
    var arriving = new BacklogItem<>(codec.decode(input), arrivedAt);
    give(new Given<>(arriving, input, codec.encode(arriving.input()), true));
    policy.coalesce(this, arriving);
    return written;
  }

  @Override
  public void append(BacklogItem<I> item) {
    var saving = saving(item);
    note(backlog.add(agentId, saving.input(), saving.arrivedAt(), null), saving);
  }

  @Override
  public void prepend(BacklogItem<I> item) {
    var saving = saving(item);
    note(backlog.addFirst(agentId, saving.input(), saving.arrivedAt()), saving);
  }

  @Override
  public void replaceAll(BacklogItem<I> item) {
    rewrite(List.of(Objects.requireNonNull(item, "item")));
  }

  @Override
  public int size() {
    return backlog.count(agentId);
  }

  @Override
  public void dropOldest(int count) {
    if (count > 0) {
      backlog.removeOldest(agentId, count);
    }
  }

  /**
   * @throws IllegalStateException if a waiting input cannot be read
   * @throws DataAccessResourceFailureException if it cannot be read now and may be later
   */
  @Override
  public List<BacklogItem<I>> all() {
    var items = new ArrayList<BacklogItem<I>>();
    for (Backlog.Waiting waiting : backlog.waiting(agentId)) {
      Given<I> one;
      try {
        var input = opened(waiting);
        var item = new BacklogItem<>(codec.decode(input), waiting.arrivedAt());
        one = new Given<>(item, input, codec.encode(item.input()), written.contains(waiting.id()));
      } catch (RuntimeException | Error e) {
        throw unreadable(e);
      }
      give(one);
      items.add(one.item());
    }
    return List.copyOf(items);
  }

  @Override
  public void rewrite(List<BacklogItem<I>> items) {
    // All of them first, so that one that cannot be saved leaves what waits as it was.
    var savings = items.stream().map(this::saving).toList();
    var left = compared(savings);
    // From where the first row is, so that taking from the front does not move all that are left.
    long place = left.isEmpty() ? 0 : left.getFirst().row().place() - 1;
    for (Saving saving : savings) {
      place++;
      note(put(saving, place, left), saving);
    }
    left.forEach(held -> backlog.remove(held.row()));
  }

  /**
   * What waits, and what was written down in each row that may hold one of these. All are read
   * before a row is touched, so that one that cannot be read for now leaves what waits as it was.
   */
  private List<Held> compared(List<Saving> savings) {
    var arrivals = savings.stream().map(Saving::arrivedAt).collect(Collectors.toSet());
    var held = new ArrayList<Held>();
    for (Backlog.Waiting row : backlog.waiting(agentId)) {
      held.add(new Held(row, arrivals.contains(row.arrivedAt()) ? written(row) : null));
    }
    return held;
  }

  /**
   * What was written down in a row, or null if it can never be read, so that nothing matches it.
   */
  private byte[] written(Backlog.Waiting row) {
    try {
      return opened(row);
    } catch (RuntimeException e) {
      if (Failures.mayPass(e)) {
        throw unreadable(e);
      }
      return null;
    }
  }

  /**
   * Puts an input in its place, in the row that holds it already if one of those left does.
   *
   * @param left the rows that no input has yet been put in
   * @return the row
   */
  private UUID put(Saving saving, long place, List<Held> left) {
    var held =
        left.stream()
            .filter(one ->
                one.row().arrivedAt().equals(saving.arrivedAt())
                    && Arrays.equals(one.input(), saving.input()))
            .findFirst();
    if (held.isEmpty()) {
      return backlog.insert(agentId, place, saving.input(), saving.arrivedAt(), null);
    }
    var row = held.get().row();
    left.remove(held.get());
    if (row.place() != place) {
      backlog.move(row, place);
    }
    return row.id();
  }

  private byte[] opened(Backlog.Waiting row) {
    return opened.computeIfAbsent(row.id(), _ -> row.input());
  }

  private void give(Given<I> one) {
    given.computeIfAbsent(one.item().input(), _ -> new ArrayList<>()).add(one);
  }

  private void note(UUID row, Saving saving) {
    opened.put(row, saving.input());
    if (saving.ours()) {
      written.add(row);
    }
  }

  private Saving saving(BacklogItem<I> item) {
    Objects.requireNonNull(item, "item");
    byte[] now = codec.encode(item.input());
    var unchanged =
        given.getOrDefault(item.input(), List.of()).stream()
            .filter(one -> Arrays.equals(one.read(), now))
            .toList();
    if (unchanged.isEmpty()) {
      usable.accept(codec.decode(now));
      return new Saving(now, item.arrivedAt(), true);
    }
    // Inputs that are one instance, as constants are, are told apart by the item they came in.
    var from =
        unchanged.stream()
            .filter(one -> one.item() == item)
            .findFirst()
            .orElseGet(unchanged::getFirst);
    return new Saving(from.saved(), item.arrivedAt(), from.arriving());
  }

  /** Nothing of the failure but its class, as what it says may quote the input. */
  private RuntimeException unreadable(Throwable e) {
    var message =
        "an input that waits cannot be read as "
            + inputType.getSimpleName()
            + ", so the backlog policy cannot run: "
            + e.getClass().getName();
    return Failures.mayPass(e)
        ? new DataAccessResourceFailureException(message)
        : new IllegalStateException(message);
  }
}
