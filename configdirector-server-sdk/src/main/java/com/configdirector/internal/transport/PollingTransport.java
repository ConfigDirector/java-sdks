package com.configdirector.internal.transport;

import com.configdirector.internal.transport.Retries.FailedPoll;
import com.configdirector.internal.transport.Retries.RetryOfAFailedRequest;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;

public class PollingTransport implements Transport {

  private static final String PATH = "server/polling/v1";

  // The server has nothing newer than the timestamp that was sent.
  private static final int HTTP_NO_CONTENT = 204;

  private final TransportOptions options;
  private final Logger logger;
  private final String url;
  private final Duration interval;

  private final Object lock = new Object();
  private final AtomicBoolean urlUnusable = new AtomicBoolean();
  private final AtomicReference<String> lastUpdateTimestamp = new AtomicReference<>();
  private final String sessionId = UUID.randomUUID().toString();

  private CountDownLatch stop = new CountDownLatch(0);
  private Thread poller;
  private int connectionGeneration;
  private int rejectionsInARow;
  private Duration waitBeforeTheScheduledPoll;

  public PollingTransport(TransportOptions options) {
    this.options = options;
    this.logger = options.logger();
    this.url = Transports.resolve(options.baseUrl(), PATH);
    this.interval = options.pollingInterval().isNegative() ? Duration.ZERO : options.pollingInterval();
  }

  @Override
  public void connect(Duration timeout) {
    if (urlUnusable.get()) {
      logger.warn(
          "[PollingTransport] There was a prior unrecoverable error. Ignoring attempt to reconnect.");
      return;
    }
    pollThenSchedule(beginConnection(), timeout, true);
  }

  @Override
  public boolean isConnected() {
    Thread thread;
    synchronized (lock) {
      thread = poller;
    }
    return thread != null && thread.isAlive();
  }

  // Identity is the question being asked: whether this is the very same thread, not an equal one.
  @SuppressWarnings("ReferenceEquality")
  @Override
  public void close(Duration timeout) {
    Thread thread;
    CountDownLatch signal;
    synchronized (lock) {
      connectionGeneration++;
      thread = poller;
      poller = null;
      signal = stop;
    }
    signal.countDown();
    // Joining from the polling thread itself would deadlock.
    if (thread == null || thread == Thread.currentThread()) {
      return;
    }
    // Guarded because join(0) waits forever, and a spent budget means the opposite.
    long millis = timeout.toMillis();
    if (millis <= 0L) {
      return;
    }
    try {
      thread.join(millis);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  String sessionId() {
    return sessionId;
  }

  private int beginConnection() {
    synchronized (lock) {
      stop.countDown();
      poller = null;
      return ++connectionGeneration;
    }
  }

  private void pollThenSchedule(
      int connection, Duration timeout, boolean applicationAskedForThePoll) {
    PollOutcome outcome;
    try {
      ConfigDirectorConnectionException failure = failureOfPoll(timeout);
      synchronized (lock) {
        outcome = outcomeOfPoll(connection, failure, applicationAskedForThePoll);
      }
    } catch (RuntimeException unexpected) {
      schedulePollAfter(interval, connection, timeout);
      throw unexpected;
    }

    if (outcome instanceof PollOutcome.Accepted) {
      schedulePollAfter(interval, connection, timeout);
    } else if (outcome instanceof PollOutcome.RejectionReportedInFull rejection) {
      schedulePollAfter(rejection.waitBeforeTheNextPoll(), connection, timeout);
      throw rejection.error();
    } else if (outcome instanceof PollOutcome.RejectionLoggedAsAWarning rejection) {
      schedulePollAfter(rejection.waitBeforeTheNextPoll(), connection, timeout);
      logger.warn("[PollingTransport] {}", rejection.warning());
    } else if (outcome instanceof PollOutcome.AnotherFailure failure) {
      schedulePollAfter(failure.waitBeforeTheNextPoll(), connection, timeout);
      throw failure.error();
    } else if (outcome instanceof PollOutcome.FailedForAReplacedConnection failure) {
      throw failure.error();
    } else if (outcome instanceof PollOutcome.AcceptedForAReplacedConnection) {
      return;
    }
  }

  private PollOutcome outcomeOfPoll(
      int connection, ConfigDirectorConnectionException failure, boolean applicationAskedForThePoll) {
    if (connection != connectionGeneration) {
      return failure == null
          ? new PollOutcome.AcceptedForAReplacedConnection()
          : new PollOutcome.FailedForAReplacedConnection(failure);
    }
    if (failure == null) {
      rejectionsInARow = 0;
      return new PollOutcome.Accepted();
    }

    RetryOfAFailedRequest retry =
        Retries.retryOfAFailedPoll(
            new FailedPoll(
                Retries.isRejectionStatus(failure.status()),
                rejectionsInARow,
                applicationAskedForThePoll,
                options.randomFractions().getAsDouble(),
                interval));
    rejectionsInARow = retry.rejectionsInARow();
    Duration wait = retry.waitBeforeTheNextAttempt();

    if (retry instanceof RetryOfAFailedRequest.RejectionReportedInFull) {
      return new PollOutcome.RejectionReportedInFull(
          wait,
          new ConfigDirectorConnectionException(
              failure.getMessage() + ". " + nextAttemptInWords(wait), failure.status()));
    }
    if (retry instanceof RetryOfAFailedRequest.RejectionLoggedAsAWarning) {
      return new PollOutcome.RejectionLoggedAsAWarning(
          wait, failure.getMessage() + " again. " + nextAttemptInWords(wait));
    }
    return new PollOutcome.AnotherFailure(wait, failure);
  }

  private static String nextAttemptInWords(Duration wait) {
    return "The client will try again in " + Retries.waitInWords(wait) + ".";
  }

  private void schedulePollAfter(Duration wait, int connection, Duration timeout) {
    synchronized (lock) {
      if (interval.isZero() || connection != connectionGeneration) {
        return;
      }
      waitBeforeTheScheduledPoll = wait;
      if (poller != null) {
        return;
      }
      CountDownLatch signal = new CountDownLatch(1);
      stop = signal;
      poller =
          new Thread(() -> pollOnSchedule(connection, timeout, signal), "configdirector-polling");
      poller.setDaemon(true);
      poller.start();
    }
  }

  private Optional<Duration> takeTheWaitBeforeTheScheduledPoll(int connection) {
    synchronized (lock) {
      if (connection != connectionGeneration || waitBeforeTheScheduledPoll == null) {
        return Optional.empty();
      }
      Duration wait = waitBeforeTheScheduledPoll;
      waitBeforeTheScheduledPoll = null;
      return Optional.of(wait);
    }
  }

  private void pollOnSchedule(int connection, Duration timeout, CountDownLatch signal) {
    Optional<Duration> wait = takeTheWaitBeforeTheScheduledPoll(connection);
    while (wait.isPresent() && !stopSignaledWithin(signal, wait.get())) {
      try {
        pollThenSchedule(connection, timeout, false);
      } catch (ConfigDirectorConnectionException error) {
        logger.error("[PollingTransport] Error during polling", error);
      } catch (RuntimeException error) {
        // The polling thread must not die without saying why.
        logger.error("[PollingTransport] Polling stopped unexpectedly", error);
        return;
      }
      wait = takeTheWaitBeforeTheScheduledPoll(connection);
    }
  }

  private boolean stopSignaledWithin(CountDownLatch signal, Duration wait) {
    try {
      return options.sleeper().stopSignaledWithin(signal, wait);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return true;
    }
  }

  private ConfigDirectorConnectionException failureOfPoll(Duration timeout) {
    try {
      fetch(timeout);
      return null;
    } catch (ConfigDirectorConnectionException failure) {
      return failure;
    }
  }

  private void fetch(Duration timeout) {
    HttpResponse response = post(timeout);
    if (!response.ok()) {
      throw new ConfigDirectorConnectionException(
          failedStatusInWords(response.status(), response.body()), response.status());
    }

    if (response.status() == HTTP_NO_CONTENT) {
      return;
    }

    ConfigBundle bundle;
    try {
      bundle = BundleParser.parse(response.body(), logger);
    } catch (BundleFormatException error) {
      throw new ConfigDirectorConnectionException(
          "Failed to parse the response from the server: " + error.getMessage(), null, error);
    }

    if (bundle.timestamp() != null) {
      lastUpdateTimestamp.set(bundle.timestamp());
    }
    options.onBundle().accept(bundle);
  }

  private static String failedStatusInWords(int status, String serverAnswer) {
    String headline = "Connection failed with status: " + status;
    if (!Retries.isRejectionStatus(status) || serverAnswer == null || serverAnswer.isBlank()) {
      return headline;
    }
    return headline + " (" + serverAnswer.strip() + ")";
  }

  private HttpResponse post(Duration timeout) {
    byte[] body =
        Transports.jsonBody(Transports.requestPayload(options, lastUpdateTimestamp.get(), sessionId));
    try {
      // Network-level failures -- refused, unresolved, timed out -- arrive as
      // ConfigDirectorConnectionException and are left to propagate: all are worth retrying.
      return options.http().post(url, body, options.requestHeaders(), timeout);
    } catch (UnusableUrlException error) {
      urlUnusable.set(true);
      close();
      throw new ConfigDirectorConnectionException(
          "Connection failed with an unusable URL '"
              + url
              + "': "
              + error.getMessage()
              + ". This is an unrecoverable error, retry attempts will be ignored.",
          null,
          error);
    }
  }

  private sealed interface PollOutcome {

    record Accepted() implements PollOutcome {}

    record RejectionReportedInFull(
        Duration waitBeforeTheNextPoll, ConfigDirectorConnectionException error)
        implements PollOutcome {}

    record RejectionLoggedAsAWarning(Duration waitBeforeTheNextPoll, String warning)
        implements PollOutcome {}

    record AnotherFailure(Duration waitBeforeTheNextPoll, ConfigDirectorConnectionException error)
        implements PollOutcome {}

    record AcceptedForAReplacedConnection() implements PollOutcome {}

    record FailedForAReplacedConnection(ConfigDirectorConnectionException error)
        implements PollOutcome {}
  }
}
