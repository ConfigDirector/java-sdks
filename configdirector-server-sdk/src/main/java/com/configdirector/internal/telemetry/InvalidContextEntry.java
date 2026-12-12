package com.configdirector.internal.telemetry;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

public record InvalidContextEntry(
    Instant startTime, Instant endTime, long count, String reason, String kindSample) {

  private static final String INVALID_CONTEXT_KIND_REASON = "invalid-context-kind";

  static InvalidContextEntry ofInvalidKind(
      Instant startTime, Instant endTime, long count, String kindSample) {
    return new InvalidContextEntry(startTime, endTime, count, INVALID_CONTEXT_KIND_REASON, kindSample);
  }

  static InvalidContextEntry ofOverSizeLimit(
      Instant startTime, Instant endTime, long count, ContextSizeLimitReason reason) {
    return new InvalidContextEntry(startTime, endTime, count, reason.wireName(), null);
  }

  public Map<String, Object> toWire() {
    Map<String, Object> event = new LinkedHashMap<>();
    event.put("reason", reason);
    if (kindSample != null) {
      event.put("kindSample", kindSample);
    }

    Map<String, Object> wire = new LinkedHashMap<>();
    wire.put("startTime", Timestamps.format(startTime));
    wire.put("endTime", Timestamps.format(endTime));
    wire.put("count", count);
    wire.put("event", event);
    return wire;
  }
}
