package com.configdirector.internal.telemetry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class FakeEventReporter implements EventReporter {

  private final List<EventReport> reports = Collections.synchronizedList(new ArrayList<>());

  private List<TelemetryReportOutcome> outcomesInOrder = List.of(new TelemetryReportOutcome.Accepted());
  private Runnable duringTheNextReport = () -> {};
  private volatile RuntimeException failure;

  @Override
  public TelemetryReportOutcome report(EventReport report) {
    reports.add(report);
    takeWhatHappensDuringThisReport().run();
    RuntimeException thrown = failure;
    if (thrown != null) {
      throw thrown;
    }
    return takeTheNextOutcome();
  }

  synchronized void answerInOrder(TelemetryReportOutcome... outcomes) {
    this.outcomesInOrder = new ArrayList<>(List.of(outcomes));
  }

  synchronized void duringTheNextReport(Runnable action) {
    this.duringTheNextReport = action;
  }

  void throwOnReport(RuntimeException failure) {
    this.failure = failure;
  }

  List<EventReport> reports() {
    synchronized (reports) {
      return new ArrayList<>(reports);
    }
  }

  int reportCount() {
    return reports().size();
  }

  EventReport lastReport() {
    List<EventReport> snapshot = reports();
    return snapshot.isEmpty() ? null : snapshot.get(snapshot.size() - 1);
  }

  List<AggregatedEvent> evaluations() {
    return reports().stream().flatMap(report -> report.evaluations().stream()).toList();
  }

  private synchronized Runnable takeWhatHappensDuringThisReport() {
    Runnable action = duringTheNextReport;
    duringTheNextReport = () -> {};
    return action;
  }

  private synchronized TelemetryReportOutcome takeTheNextOutcome() {
    if (outcomesInOrder.size() == 1) {
      return outcomesInOrder.get(0);
    }
    return outcomesInOrder.remove(0);
  }
}
