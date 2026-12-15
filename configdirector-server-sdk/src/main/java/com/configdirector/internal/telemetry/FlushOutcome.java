package com.configdirector.internal.telemetry;

sealed interface FlushOutcome
    permits TelemetryReportOutcome, FlushOutcome.RejectedAfterClose, FlushOutcome.AnsweredAfterClose {

  record RejectedAfterClose(int status) implements FlushOutcome {}

  record AnsweredAfterClose() implements FlushOutcome {}

  static FlushOutcome of(TelemetryReportOutcome answer, boolean collectorClosed) {
    if (!collectorClosed) {
      return answer;
    }
    return answer instanceof TelemetryReportOutcome.Rejected rejected
        ? new RejectedAfterClose(rejected.status())
        : new AnsweredAfterClose();
  }
}
