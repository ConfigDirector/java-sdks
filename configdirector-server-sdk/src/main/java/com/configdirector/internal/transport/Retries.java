package com.configdirector.internal.transport;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

public final class Retries {

  public static final DoubleSupplier RANDOM_FRACTIONS = () -> ThreadLocalRandom.current().nextDouble();

  private static final long MILLISECONDS_PER_SECOND = 1_000;
  private static final long MILLISECONDS_PER_MINUTE = 60_000;
  private static final long SECONDS_PER_MINUTE = 60;
  private static final List<Long> DOUBLING_REJECTION_STEPS_MINUTES = List.of(1L, 2L, 4L, 8L, 16L, 32L);
  private static final long LONGEST_REJECTION_STEP_MINUTES = 60;
  private static final int LARGEST_RECONNECT_STEP_EXPONENT = 9;

  private Retries() {}

  sealed interface RetryOfAFailedRequest {

    int rejectionsInARow();

    Duration waitBeforeTheNextAttempt();

    record RejectionReportedInFull(int rejectionsInARow, Duration waitBeforeTheNextAttempt)
        implements RetryOfAFailedRequest {}

    record RejectionLoggedAsAWarning(int rejectionsInARow, Duration waitBeforeTheNextAttempt)
        implements RetryOfAFailedRequest {}

    record AnotherFailure(int rejectionsInARow, Duration waitBeforeTheNextAttempt)
        implements RetryOfAFailedRequest {}
  }

  record FailedRequest(
      boolean requestRejected,
      int rejectionsInARowBefore,
      int failedAttemptsInARow,
      boolean applicationAskedForTheRequest,
      double randomFraction) {}

  record FailedPoll(
      boolean pollRejected,
      int rejectionsInARowBefore,
      boolean applicationAskedForThePoll,
      double randomFraction,
      Duration pollingInterval) {}

  public record RejectedTelemetryReport(int rejectedReportsInARowBefore, double randomFraction) {}

  public record TelemetryPause(int rejectedReportsInARow, Duration length) {}

  public static boolean isRejectionStatus(Integer status) {
    return status != null && status >= 400 && status < 500 && status != 429;
  }

  static RetryOfAFailedRequest retryOfAFailedRequest(FailedRequest failedRequest) {
    if (!failedRequest.requestRejected()) {
      return new RetryOfAFailedRequest.AnotherFailure(
          failedRequest.rejectionsInARowBefore(),
          waitSpreadOverStep(
              reconnectStepMilliseconds(failedRequest.failedAttemptsInARow()),
              failedRequest.randomFraction()));
    }

    int rejectionsInARow = failedRequest.rejectionsInARowBefore() + 1;
    return retryOfARejectedRequest(
        rejectionsInARow,
        isReportedInFull(
            failedRequest.rejectionsInARowBefore(), failedRequest.applicationAskedForTheRequest()),
        waitSpreadOverStep(
            rejectionStepMilliseconds(rejectionsInARow), failedRequest.randomFraction()));
  }

  static RetryOfAFailedRequest retryOfAFailedPoll(FailedPoll failedPoll) {
    if (!failedPoll.pollRejected()) {
      return new RetryOfAFailedRequest.AnotherFailure(
          failedPoll.rejectionsInARowBefore(), failedPoll.pollingInterval());
    }

    int rejectionsInARow = failedPoll.rejectionsInARowBefore() + 1;
    Duration rejectionWait =
        waitSpreadOverStep(
            rejectionStepMilliseconds(rejectionsInARow), failedPoll.randomFraction());
    Duration longerWait =
        rejectionWait.compareTo(failedPoll.pollingInterval()) > 0
            ? rejectionWait
            : failedPoll.pollingInterval();
    return retryOfARejectedRequest(
        rejectionsInARow,
        isReportedInFull(failedPoll.rejectionsInARowBefore(), failedPoll.applicationAskedForThePoll()),
        longerWait);
  }

  public static TelemetryPause telemetryPauseAfterARejectedReport(
      RejectedTelemetryReport rejectedReport) {
    int rejectedReportsInARow = rejectedReport.rejectedReportsInARowBefore() + 1;
    return new TelemetryPause(
        rejectedReportsInARow,
        waitSpreadOverStep(
            rejectionStepMilliseconds(rejectedReportsInARow), rejectedReport.randomFraction()));
  }

  public static String waitInWords(Duration wait) {
    long wholeSeconds = Math.round((double) wait.toMillis() / MILLISECONDS_PER_SECOND);
    if (wholeSeconds < SECONDS_PER_MINUTE) {
      return countInWords(wholeSeconds, "second");
    }
    return countInWords(Math.round((double) wait.toMillis() / MILLISECONDS_PER_MINUTE), "minute");
  }

  private static boolean isReportedInFull(
      int rejectionsInARowBefore, boolean applicationAskedForTheRequest) {
    boolean firstRejectionOfTheRun = rejectionsInARowBefore == 0;
    return firstRejectionOfTheRun || applicationAskedForTheRequest;
  }

  private static RetryOfAFailedRequest retryOfARejectedRequest(
      int rejectionsInARow, boolean reportedInFull, Duration waitBeforeTheNextAttempt) {
    if (reportedInFull) {
      return new RetryOfAFailedRequest.RejectionReportedInFull(
          rejectionsInARow, waitBeforeTheNextAttempt);
    }
    return new RetryOfAFailedRequest.RejectionLoggedAsAWarning(
        rejectionsInARow, waitBeforeTheNextAttempt);
  }

  private static long rejectionStepMilliseconds(int rejectionsInARow) {
    long stepMinutes =
        rejectionsInARow <= DOUBLING_REJECTION_STEPS_MINUTES.size()
            ? DOUBLING_REJECTION_STEPS_MINUTES.get(rejectionsInARow - 1)
            : LONGEST_REJECTION_STEP_MINUTES;
    return stepMinutes * MILLISECONDS_PER_MINUTE;
  }

  private static long reconnectStepMilliseconds(int failedAttemptsInARow) {
    int exponent = Math.min(failedAttemptsInARow, LARGEST_RECONNECT_STEP_EXPONENT);
    return (1L << exponent) * MILLISECONDS_PER_SECOND;
  }

  private static Duration waitSpreadOverStep(long stepMilliseconds, double randomFraction) {
    double fixedHalf = stepMilliseconds / 2.0;
    return Duration.ofMillis((long) Math.floor(fixedHalf + randomFraction * fixedHalf));
  }

  private static String countInWords(long count, String unit) {
    return count == 1 ? count + " " + unit : count + " " + unit + "s";
  }
}
