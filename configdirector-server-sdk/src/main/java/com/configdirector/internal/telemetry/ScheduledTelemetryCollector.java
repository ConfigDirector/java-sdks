package com.configdirector.internal.telemetry;

import com.configdirector.ConfigEvaluation;
import com.configdirector.ConfigType;
import com.configdirector.internal.transport.Retries;
import com.configdirector.internal.transport.Retries.RejectedTelemetryReport;
import com.configdirector.internal.transport.Retries.TelemetryPause;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleSupplier;
import org.slf4j.Logger;

// Collects what the client evaluated and reports it on an interval.
public final class ScheduledTelemetryCollector implements TelemetryCollector {

  // The first flush comes early, so that a process that runs briefly still reports what it
  // evaluated.
  public static final Duration INITIAL_FLUSH_DELAY = Duration.ofSeconds(5);

  private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(5);

  // The queue limit is split between the two things a report carries. Evaluations outnumber the
  // distinct contexts they were evaluated against by a wide margin, so they get the larger share.
  private static final double EVALUATION_SHARE = 0.7;

  private enum CollectionState {
    COLLECTING(true, true, false),
    PAUSED_AFTER_A_REJECTED_REPORT(false, false, false),
    ENDED_BY_AN_UNUSABLE_URL(false, false, true),
    CLOSED(false, true, true);

    private final boolean collectsTelemetry;
    private final boolean reportsWhenFlushed;
    private final boolean keepsInvalidKindsForGood;

    CollectionState(
        boolean collectsTelemetry, boolean reportsWhenFlushed, boolean keepsInvalidKindsForGood) {
      this.collectsTelemetry = collectsTelemetry;
      this.reportsWhenFlushed = reportsWhenFlushed;
      this.keepsInvalidKindsForGood = keepsInvalidKindsForGood;
    }
  }

  private final Logger logger;
  private final EventReporter reporter;
  private final EventQueue events;
  private final ContextRegistry contexts;
  private final InvalidContextSubmissions invalidContexts = new InvalidContextSubmissions();
  private final InvalidContextSubmissions invalidContextsAfterStopping =
      new InvalidContextSubmissions();
  private final TrackedEventQueue trackedEvents = new TrackedEventQueue();
  private final Duration flushInterval;
  private final ScheduledExecutorService scheduler;
  private final DoubleSupplier randomFractions;

  // Held for the whole of a flush, so a report triggered by close() cannot overtake one the
  // interval already started.
  private final Object flushLock = new Object();

  private final Object stateLock = new Object();

  private volatile CollectionState state = CollectionState.COLLECTING;
  private int rejectedReportsInARow;
  private ScheduledFuture<?> flushLoopTask;

  public ScheduledTelemetryCollector(TelemetryCollectorOptions options) {
    this(
        options,
        new HttpEventReporter(
            options.serverSdkKey(),
            options.baseUrl(),
            options.identity(),
            options.metaContext(),
            options.logger(),
            options.http()));
  }

  ScheduledTelemetryCollector(TelemetryCollectorOptions options, EventReporter reporter) {
    this(
        options,
        reporter,
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "configdirector-telemetry");
              thread.setDaemon(true);
              return thread;
            }),
        Retries.RANDOM_FRACTIONS);
  }

  ScheduledTelemetryCollector(
      TelemetryCollectorOptions options,
      EventReporter reporter,
      ScheduledExecutorService scheduler,
      DoubleSupplier randomFractions) {
    this.logger = options.logger();
    this.reporter = reporter;
    this.flushInterval = options.flushInterval();
    this.scheduler = scheduler;
    this.randomFractions = randomFractions;

    int evaluationLimit = (int) Math.round(options.eventQueueLimit() * EVALUATION_SHARE);
    this.events = new EventQueue(evaluationLimit);
    this.contexts = new ContextRegistry(options.eventQueueLimit() - evaluationLimit);

    synchronized (stateLock) {
      scheduleFlushAfter(options.initialFlushDelay());
    }
  }

  @Override
  public void recordEvaluation(
      ConfigEvaluation evaluation,
      Object defaultValue,
      ConfigType type,
      String ruleId,
      String shareId) {
    if (!state.collectsTelemetry) {
      return;
    }

    ReportedContext reportedContext = ReportedContext.of(evaluation.context());
    if (reportedContext.identifier() != null) {
      ContextSizeLimitReason sizeLimitReason =
          ContextSizeLimits.firstSizeLimitPassedBy(evaluation.context());
      if (sizeLimitReason == null) {
        contexts.add(reportedContext.kind(), reportedContext.identifier(), evaluation.context());
      } else {
        invalidContexts.recordOverSizeLimit(sizeLimitReason);
      }
    }

    events.push(
        EvaluatedConfigEvent.of(
            evaluation,
            defaultValue,
            type,
            reportedContext.identifier(),
            reportedContext.kind(),
            ruleId,
            shareId));
  }

  @Override
  public InvalidContextRecording recordInvalidContext(String kindSample) {
    InvalidContextSubmissions submissions =
        state.keepsInvalidKindsForGood ? invalidContextsAfterStopping : invalidContexts;
    return submissions.record(kindSample);
  }

  @Override
  public void recordTrackedEvent(TrackedEventAdmission admission) {
    if (!state.collectsTelemetry) {
      return;
    }

    for (TrackedEventWarning warning : trackedEvents.add(admission)) {
      logger.warn(
          "{} Further tracked events like it are not logged until the next telemetry batch is sent.",
          warning.message());
    }
  }

  public void flush() {
    synchronized (flushLock) {
      if (!state.reportsWhenFlushed) {
        return;
      }
      TelemetryReportOutcome answer = outcomeOfReporting(takeHeldTelemetry());
      synchronized (stateLock) {
        FlushOutcome outcome = FlushOutcome.of(answer, state == CollectionState.CLOSED);
        if (outcome instanceof TelemetryReportOutcome.Accepted) {
          rejectedReportsInARow = 0;
          scheduleFlushAfter(flushInterval);
        } else if (outcome instanceof TelemetryReportOutcome.NothingToReport
            || outcome instanceof TelemetryReportOutcome.AnotherFailure) {
          scheduleFlushAfter(flushInterval);
        } else if (outcome instanceof TelemetryReportOutcome.Rejected rejected) {
          pauseAfterARejectedReport(rejected.status());
        } else if (outcome instanceof TelemetryReportOutcome.UrlUnusable) {
          endCollecting();
        } else if (outcome instanceof FlushOutcome.RejectedAfterClose rejected) {
          logger.warn(
              "[TelemetryCollector] A telemetry report was rejected with status {}.",
              rejected.status());
        } else if (outcome instanceof FlushOutcome.AnsweredAfterClose) {
          return;
        }
      }
    }
  }

  private EventReport takeHeldTelemetry() {
    EventQueue.Snapshot evaluations = events.takeSnapshot();
    ContextRegistry.Snapshot captured = contexts.takeSnapshot();
    return new EventReport(
        AggregatedEvent.aggregate(compacted(evaluations)),
        evaluations.droppedCount(),
        captured.contexts(),
        captured.droppedCount(),
        invalidContexts.takeSnapshot(),
        trackedEvents.takeBatch());
  }

  private TelemetryReportOutcome outcomeOfReporting(EventReport report) {
    if (report.isEmpty()) {
      return new TelemetryReportOutcome.NothingToReport();
    }
    try {
      return reporter.report(report);
    } catch (RuntimeException error) {
      // A failed report must not take the flush thread down with it.
      logger.warn("[TelemetryCollector] Error reporting telemetry data", error);
      return new TelemetryReportOutcome.AnotherFailure();
    }
  }

  private void pauseAfterARejectedReport(int status) {
    TelemetryPause pause =
        Retries.telemetryPauseAfterARejectedReport(
            new RejectedTelemetryReport(rejectedReportsInARow, randomFractions.getAsDouble()));
    rejectedReportsInARow = pause.rejectedReportsInARow();
    state = CollectionState.PAUSED_AFTER_A_REJECTED_REPORT;
    discardHeldTelemetry();
    logger.warn(
        "[TelemetryCollector] A telemetry report was rejected with status {}. Telemetry is paused "
            + "for {}.",
        status,
        Retries.waitInWords(pause.length()));
    scheduleOnTheFlushLoop(this::collectAgainAfterThePause, pause.length());
  }

  private void collectAgainAfterThePause() {
    synchronized (stateLock) {
      if (state != CollectionState.PAUSED_AFTER_A_REJECTED_REPORT) {
        return;
      }
      state = CollectionState.COLLECTING;
      discardHeldTelemetry();
      scheduleFlushAfter(flushInterval);
    }
  }

  private void endCollecting() {
    state = CollectionState.ENDED_BY_AN_UNUSABLE_URL;
    discardHeldTelemetry();
    logger.warn(
        "[TelemetryCollector] Received a fatal error while reporting telemetry. No longer "
            + "collecting events.");
  }

  // Reports whatever is left and stops collecting. Safe to call more than once.
  @Override
  public void close() {
    close(SHUTDOWN_TIMEOUT);
  }

  // The same, waiting no longer than `timeout` for the last report. That report is best effort:
  // a caller with no time to spare abandons it, on a daemon thread that will not hold the
  // process open.
  @Override
  public void close(Duration timeout) {
    CollectionState before;
    synchronized (stateLock) {
      before = state;
      if (before == CollectionState.CLOSED) {
        return;
      }
      state = CollectionState.CLOSED;
      cancelTheFlushLoopTask();
    }
    // On the scheduler rather than inline, so the await below is the only wait close() does.
    if (before.collectsTelemetry) {
      submitFinalReport();
    }
    scheduler.shutdown();
    try {
      scheduler.awaitTermination(Math.max(timeout.toMillis(), 0L), TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
    discardHeldTelemetry();
  }

  private void discardHeldTelemetry() {
    events.clear();
    contexts.clear();
    invalidContexts.clear();
    trackedEvents.clear();
  }

  private void submitFinalReport() {
    try {
      scheduler.execute(this::flush);
    } catch (RejectedExecutionException alreadyStopping) {
      logger.debug("[TelemetryCollector] The scheduler was already stopping; no final report");
    }
  }

  private static EventQueue.Snapshot compacted(EventQueue.Snapshot snapshot) {
    return new EventQueue.Snapshot(
        snapshot.startTime(),
        snapshot.endTime(),
        snapshot.events().stream().map(EvaluatedConfigEvent::compacted).toList(),
        snapshot.droppedCount());
  }

  private void scheduleFlushAfter(Duration delay) {
    scheduleOnTheFlushLoop(this::flushOnTheInterval, delay);
  }

  private void scheduleOnTheFlushLoop(Runnable task, Duration delay) {
    cancelTheFlushLoopTask();
    try {
      flushLoopTask = scheduler.schedule(task, delay.toMillis(), TimeUnit.MILLISECONDS);
    } catch (RejectedExecutionException closing) {
      // close() got there first; whatever is left is reported by close() itself.
    }
  }

  private void cancelTheFlushLoopTask() {
    ScheduledFuture<?> pending = flushLoopTask;
    if (pending != null) {
      // Not an interrupt: a report already in flight is left to finish.
      pending.cancel(false);
    }
    flushLoopTask = null;
  }

  private void flushOnTheInterval() {
    try {
      flush();
    } catch (RuntimeException error) {
      // A scheduled task that throws is never run again, which would end telemetry silently.
      logger.warn("[TelemetryCollector] The telemetry flush failed unexpectedly", error);
      synchronized (stateLock) {
        if (state.collectsTelemetry) {
          scheduleFlushAfter(flushInterval);
        }
      }
    }
  }
}
