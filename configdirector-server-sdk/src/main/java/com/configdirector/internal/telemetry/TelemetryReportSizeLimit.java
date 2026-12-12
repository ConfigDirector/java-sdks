package com.configdirector.internal.telemetry;

import com.configdirector.Context;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Function;
import java.util.function.IntUnaryOperator;
import java.util.function.ToIntFunction;

final class TelemetryReportSizeLimit {

  static final int BYTES = 10_485_760;

  private static final int ENTRY_SEPARATOR_BYTES = ",".length();

  private static final FittingPrefix NO_ENTRIES = new FittingPrefix(0, 0);

  private TelemetryReportSizeLimit() {}

  interface TelemetryReportWriter {

    String evaluationJsonOf(AggregatedEvent evaluation);

    String capturedContextJsonOf(Context capturedContext);

    String bodyOf(EventReport report);
  }

  sealed interface BoundedTelemetryReport {

    String body();

    record Whole(String body) implements BoundedTelemetryReport {}

    record EntriesLeftOut(String body, int evaluationsLeftOut, int capturedContextsLeftOut)
        implements BoundedTelemetryReport {}
  }

  private record FittingPrefix(int entryCount, int byteCount) {}

  static BoundedTelemetryReport boundTelemetryReport(
      EventReport report, TelemetryReportWriter writer) {
    List<AggregatedEvent> evaluations = report.evaluations();
    List<Context> capturedContexts = report.contexts();
    int evaluationsDroppedByTheQueue = report.droppedEvaluations();
    int capturedContextsDroppedByTheQueue = report.droppedContexts();

    EventReport reportWithoutEntries =
        reportHolding(
            report,
            List.of(),
            evaluationsDroppedByTheQueue,
            List.of(),
            capturedContextsDroppedByTheQueue);
    int bytesAroundTheCounts =
        byteCountOf(writer.bodyOf(reportWithoutEntries))
            - digitsOf(evaluationsDroppedByTheQueue)
            - digitsOf(capturedContextsDroppedByTheQueue);

    FittingPrefix evaluationsFitting =
        longestPrefixFitting(
            evaluations,
            writer::evaluationJsonOf,
            AggregatedEvent::count,
            evaluationsLeftOut ->
                bytesAroundTheCounts
                    + digitsOf(evaluationsDroppedByTheQueue + evaluationsLeftOut)
                    + digitsOf(capturedContextsDroppedByTheQueue + capturedContexts.size()));
    int evaluationsLeftOut =
        totalStoodForBy(
            evaluations.subList(evaluationsFitting.entryCount(), evaluations.size()),
            AggregatedEvent::count);
    boolean everyEvaluationFits = evaluationsLeftOut == 0;
    FittingPrefix capturedContextsFitting =
        everyEvaluationFits
            ? longestPrefixFitting(
                capturedContexts,
                writer::capturedContextJsonOf,
                capturedContext -> 1,
                capturedContextsLeftOut ->
                    bytesAroundTheCounts
                        + digitsOf(evaluationsDroppedByTheQueue)
                        + digitsOf(capturedContextsDroppedByTheQueue + capturedContextsLeftOut)
                        + evaluationsFitting.byteCount())
            : NO_ENTRIES;
    int capturedContextsLeftOut = capturedContexts.size() - capturedContextsFitting.entryCount();

    if (everyEvaluationFits && capturedContextsLeftOut == 0) {
      return new BoundedTelemetryReport.Whole(writer.bodyOf(report));
    }

    EventReport boundedReport =
        reportHolding(
            report,
            evaluations.subList(0, evaluationsFitting.entryCount()),
            evaluationsDroppedByTheQueue + evaluationsLeftOut,
            capturedContexts.subList(0, capturedContextsFitting.entryCount()),
            capturedContextsDroppedByTheQueue + capturedContextsLeftOut);
    return new BoundedTelemetryReport.EntriesLeftOut(
        writer.bodyOf(boundedReport), evaluationsLeftOut, capturedContextsLeftOut);
  }

  private static <Entry> FittingPrefix longestPrefixFitting(
      List<Entry> entries,
      Function<Entry, String> jsonOf,
      ToIntFunction<Entry> eventsStoodForBy,
      IntUnaryOperator bytesAroundThePrefix) {
    int entryCount = 0;
    int prefixBytes = 0;
    int stoodForByTheRest = totalStoodForBy(entries, eventsStoodForBy);
    for (Entry entry : entries) {
      int separatorBytes = entryCount == 0 ? 0 : ENTRY_SEPARATOR_BYTES;
      int entryBytes = separatorBytes + byteCountOf(jsonOf.apply(entry));
      int stoodForByTheRestIfKept = stoodForByTheRest - eventsStoodForBy.applyAsInt(entry);
      int reportBytesIfKept =
          bytesAroundThePrefix.applyAsInt(stoodForByTheRestIfKept) + prefixBytes + entryBytes;
      if (reportBytesIfKept > BYTES) {
        break;
      }
      entryCount++;
      prefixBytes += entryBytes;
      stoodForByTheRest = stoodForByTheRestIfKept;
    }
    return new FittingPrefix(entryCount, prefixBytes);
  }

  private static EventReport reportHolding(
      EventReport report,
      List<AggregatedEvent> evaluations,
      int droppedEvaluations,
      List<Context> capturedContexts,
      int droppedCapturedContexts) {
    return new EventReport(
        evaluations,
        droppedEvaluations,
        capturedContexts,
        droppedCapturedContexts,
        report.invalidContexts(),
        report.trackedEvents());
  }

  private static <Entry> int totalStoodForBy(
      List<Entry> entries, ToIntFunction<Entry> eventsStoodForBy) {
    return entries.stream().mapToInt(eventsStoodForBy).sum();
  }

  private static int digitsOf(int count) {
    return String.valueOf(count).length();
  }

  private static int byteCountOf(String json) {
    return json.getBytes(StandardCharsets.UTF_8).length;
  }
}
