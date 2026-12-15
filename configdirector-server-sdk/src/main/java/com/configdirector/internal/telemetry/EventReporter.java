package com.configdirector.internal.telemetry;

@FunctionalInterface
public interface EventReporter {

  TelemetryReportOutcome report(EventReport report);
}
