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
package org.jwcarman.nessy.harness.observation;

import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.handler.TracingObservationHandler;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Writes the span of a turn that is over, from when the turn started to when it ended, with its
 * numbers and flags as what they are. Micrometer's own handlers would make a span of the moment the
 * turn was reported, with everything on it as text.
 *
 * <p>Register it ahead of Micrometer's tracing handlers, in the same {@link
 * ObservationHandler.FirstMatchingCompositeObservationHandler}. It leaves every observation that is
 * not Nessy's to them.
 */
public final class NessyTracing implements TracingObservationHandler<Observation.Context> {

  private final Tracer tracer;

  public NessyTracing(Tracer tracer) {
    this.tracer = Objects.requireNonNull(tracer, "tracer");
  }

  @Override
  public Tracer getTracer() {
    return tracer;
  }

  @Override
  public boolean supportsContext(Observation.Context context) {
    return TurnContext.isTurn(context);
  }

  /** A span with no kind is an internal one. */
  @Override
  public void onStart(Observation.Context context) {
    Span.Builder span = tracer.spanBuilder();
    Span parent = getParentSpan(context);
    if (parent != null) {
      span.setParent(parent.context());
    }
    span.startTimestamp(nanos(TurnContext.started(context)), TimeUnit.NANOSECONDS);
    getTracingContext(context).setSpan(span.start());
  }

  @Override
  public void onStop(Observation.Context context) {
    Span span = getRequiredSpan(context);
    span.name(getSpanName(context));
    tagSpan(context, span);
    // Micrometer sets the status of an error only when it is given a throwable.
    if (context.getLowCardinalityKeyValue("error.type") != null) {
      span.error(new UnansweredTurnException());
    }
    endSpan(context, span);
  }

  @Override
  public void tagSpan(Observation.Context context, Span span) {
    for (KeyValue told : context.getAllKeyValues()) {
      String name = told.getKey();
      switch (context.<Object>get(name)) {
        case Long it -> span.tag(name, it.longValue());
        case Boolean it -> span.tag(name, it.booleanValue());
        case null, default -> span.tag(name, told.getValue());
      }
    }
  }

  @Override
  public void endSpan(Observation.Context context, Span span) {
    span.end(nanos(TurnContext.ended(context)), TimeUnit.NANOSECONDS);
  }

  /** Marks the span of a turn that did not answer. It says nothing, and is never thrown. */
  private static final class UnansweredTurnException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    UnansweredTurnException() {
      super(null, null, false, false);
    }
  }

  private static long nanos(Instant at) {
    return ChronoUnit.NANOS.between(Instant.EPOCH, at);
  }
}
