package com.configdirector.internal.telemetry;

public sealed interface TelemetryReportOutcome extends FlushOutcome {

  record Accepted() implements TelemetryReportOutcome {}

  record NothingToReport() implements TelemetryReportOutcome {}

  record Rejected(int status) implements TelemetryReportOutcome {}

  record AnotherFailure() implements TelemetryReportOutcome {}

  record UrlUnusable() implements TelemetryReportOutcome {}
}
