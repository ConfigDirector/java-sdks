package com.configdirector.internal.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.configdirector.ConnectionMode;
import com.configdirector.ConnectionOptions;
import com.configdirector.internal.SdkIdentity;
import com.configdirector.internal.telemetry.ScheduledTelemetryCollector;
import com.configdirector.internal.telemetry.TelemetryCollectorOptions;
import com.configdirector.internal.transport.Transports;
import com.configdirector.testing.LogCapture;
import com.configdirector.testing.ManualSleeper;
import com.configdirector.testing.TestHttpServer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class ClientAfterARejectedRequestTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);
  private static final double RANDOM_FRACTION_OF_THE_SHORTEST_WAIT = 0;
  private static final double RANDOM_FRACTION_OF_THE_LONGEST_WAIT = 1 - Math.ulp(1.0);
  private static final Duration POLLING_INTERVAL = Duration.ofMinutes(1);
  private static final Duration SHORT_TELEMETRY_FLUSH_INTERVAL = Duration.ofMillis(50);
  private static final String STREAM_PATH = "/server/sse/v1";
  private static final String POLLING_PATH = "/server/polling/v1";
  private static final String TELEMETRY_PATH = "/server/telemetry/v1";
  private static final String BUNDLE =
      "{\"timestamp\":\"t1\",\"configs\":{\"greeting\":{\"id\":\"c1\",\"key\":\"greeting\","
          + "\"type\":\"string\",\"target\":{\"defaultValue\":\"hello\",\"rules\":[]}}}}";

  private final ManualSleeper sleeper = new ManualSleeper();
  private final LogCapture logs = new LogCapture(ClientAfterARejectedRequestTest.class);
  private final List<String> telemetryBodies = Collections.synchronizedList(new ArrayList<>());
  private final AtomicInteger configRequests = new AtomicInteger();

  private double randomFraction = RANDOM_FRACTION_OF_THE_SHORTEST_WAIT;
  private DefaultConfigDirectorClient client;
  private TestHttpServer server;

  @BeforeEach
  void captureLogs() {
    logs.start();
  }

  @AfterEach
  void tearDown() {
    if (client != null) {
      client.close(Duration.ZERO);
    }
    if (server != null) {
      server.close();
    }
    logs.stop();
  }

  private DefaultConfigDirectorClient clientAgainst(
      ConnectionMode mode,
      List<Consumer<TestHttpServer.Session>> configAnswers,
      int telemetryStatus) {
    server = serverAnswering(configAnswers, telemetryStatus);
    client =
        new DefaultConfigDirectorClient(
            "sdk-key",
            new SdkIdentity("some-wrapper", "1.2.3"),
            null,
            ConnectionOptions.builder()
                .mode(mode)
                .url(server.url("/"))
                .timeout(TIMEOUT)
                .pollingInterval(POLLING_INTERVAL)
                .build(),
            null,
            LoggerFactory.getLogger(ClientAfterARejectedRequestTest.class),
            (liveMode, options) ->
                Transports.create(
                    liveMode, options.withSleeperAndRandomFractions(sleeper, () -> randomFraction)),
            options -> new ScheduledTelemetryCollector(withShortFlushIntervals(options)));
    return client;
  }

  private static TelemetryCollectorOptions withShortFlushIntervals(
      TelemetryCollectorOptions options) {
    return new TelemetryCollectorOptions(
        options.serverSdkKey(),
        options.baseUrl(),
        options.identity(),
        options.metaContext(),
        options.logger(),
        options.http(),
        options.eventQueueLimit(),
        SHORT_TELEMETRY_FLUSH_INTERVAL,
        SHORT_TELEMETRY_FLUSH_INTERVAL);
  }

  private TestHttpServer serverAnswering(
      List<Consumer<TestHttpServer.Session>> configAnswers, int telemetryStatus) {
    try {
      return TestHttpServer.start(
          session -> {
            if (session.path().equals(TELEMETRY_PATH)) {
              telemetryBodies.add(session.bodyAsString());
              session.respond(telemetryStatus, "Content-Length: 0", "Connection: close");
              session.close();
              return;
            }
            if (!session.path().equals(STREAM_PATH) && !session.path().equals(POLLING_PATH)) {
              session.respond(204, "Content-Length: 0", "Connection: close");
              session.close();
              return;
            }
            int index = Math.min(configRequests.getAndIncrement(), configAnswers.size() - 1);
            configAnswers.get(index).accept(session);
          });
    } catch (IOException error) {
      throw new IllegalStateException(error);
    }
  }

  private static void rejectTheSdkKey(TestHttpServer.Session session) {
    session.respond(401, "Content-Length: 12", "Connection: close");
    session.send("Unauthorized");
    session.close();
  }

  private static void answerNotFound(TestHttpServer.Session session) {
    session.respond(404, "Content-Length: 9", "Connection: close");
    session.send("Not Found");
    session.close();
  }

  private static void openTheStream(TestHttpServer.Session session) {
    session.respondStreaming();
    session.send("data: " + BUNDLE + "\n\n");
  }

  private static void answerTheBundle(TestHttpServer.Session session) {
    byte[] body = BUNDLE.getBytes(StandardCharsets.UTF_8);
    session.respond(
        200, "Content-Type: application/json", "Content-Length: " + body.length, "Connection: close");
    session.send(BUNDLE);
    session.close();
  }

  @Nested
  @DisplayName("a streaming client whose server SDK key is rejected")
  class StreamingClient {

    private DefaultConfigDirectorClient clientRejectedOnce() {
      return clientAgainst(
          ConnectionMode.STREAMING,
          List.of(
              ClientAfterARejectedRequestTest::rejectTheSdkKey,
              ClientAfterARejectedRequestTest::openTheStream),
          200);
    }

    @Test
    void returns_from_initialize_without_waiting_for_its_timeout_when_its_server_sdk_key_is_rejected() {
      DefaultConfigDirectorClient rejected = clientRejectedOnce();

      assertTimeoutPreemptively(TIMEOUT, () -> rejected.initialize(Duration.ofHours(1)));
    }

    @Test
    void becomes_ready_on_the_retry_after_its_server_sdk_key_was_rejected() {
      DefaultConfigDirectorClient rejected = clientRejectedOnce();
      rejected.initialize();

      sleeper.letTheNextWaitElapse();

      await().atMost(TIMEOUT).until(rejected::isReady);
      assertThat(rejected.getString("greeting", "fallback")).isEqualTo("hello");
    }

    @Test
    void is_not_ready_while_the_rejection_wait_lasts() {
      DefaultConfigDirectorClient rejected = clientRejectedOnce();

      rejected.initialize();

      assertThat(rejected.isReady()).isFalse();
    }

    @Test
    void notifies_ready_once_when_a_retry_is_accepted_after_its_server_sdk_key_was_rejected() {
      DefaultConfigDirectorClient rejected = clientRejectedOnce();
      AtomicInteger readyNotifications = new AtomicInteger();
      rejected.onClientReady(event -> readyNotifications.incrementAndGet());
      rejected.initialize();

      sleeper.letTheNextWaitElapse();

      await().atMost(TIMEOUT).until(rejected::isReady);
      assertThat(readyNotifications.get()).isEqualTo(1);
    }

    @Test
    void sends_a_request_at_once_when_initialize_is_called_again_after_its_server_sdk_key_was_rejected() {
      DefaultConfigDirectorClient rejected =
          clientAgainst(
              ConnectionMode.STREAMING,
              List.of(ClientAfterARejectedRequestTest::rejectTheSdkKey),
              200);
      rejected.initialize();

      rejected.initialize();

      assertThat(configRequests.get()).isEqualTo(2);
    }

    @Test
    void logs_an_error_naming_the_status_and_the_next_wait_when_its_server_sdk_key_is_rejected() {
      DefaultConfigDirectorClient rejected = clientRejectedOnce();

      rejected.initialize();

      assertThat(logs.errors())
          .containsExactly(
              "[StreamingTransport] Connection failed with status: 401. The client will try again"
                  + " in 30 seconds.",
              "[ConfigDirectorClient] An error occurred during initialization");
      assertThat(logs.causesOfErrors())
          .containsExactly(
              "Connection failed with status: 401. The client will try again in 30 seconds.");
    }
  }

  @Nested
  @DisplayName("a polling client whose first two polls are answered with a 404")
  class PollingClient {

    private DefaultConfigDirectorClient clientRejectedTwice() {
      randomFraction = RANDOM_FRACTION_OF_THE_LONGEST_WAIT;
      return clientAgainst(
          ConnectionMode.POLLING,
          List.of(
              ClientAfterARejectedRequestTest::answerNotFound,
              ClientAfterARejectedRequestTest::answerNotFound,
              ClientAfterARejectedRequestTest::answerTheBundle),
          200);
    }

    @Test
    void waits_the_rejection_wait_longer_than_its_polling_interval_before_the_third_poll() {
      DefaultConfigDirectorClient rejected = clientRejectedTwice();
      rejected.initialize();

      sleeper.letTheNextWaitElapse();

      sleeper.awaitRequestedWaits(2);
      assertThat(sleeper.requestedWaits())
          .containsExactly(Duration.ofMinutes(1), Duration.ofMillis(119_999));
      assertThat(configRequests.get()).isEqualTo(2);
    }

    @Test
    void sends_the_third_poll_when_the_rejection_wait_is_over() {
      DefaultConfigDirectorClient rejected = clientRejectedTwice();
      rejected.initialize();

      sleeper.letTheNextWaitElapse();
      sleeper.letTheNextWaitElapse();

      await().atMost(TIMEOUT).until(() -> configRequests.get() == 3);
    }

    @Test
    void is_ready_once_the_third_poll_is_accepted() {
      DefaultConfigDirectorClient rejected = clientRejectedTwice();
      rejected.initialize();

      sleeper.letTheNextWaitElapse();
      sleeper.letTheNextWaitElapse();

      await().atMost(TIMEOUT).until(rejected::isReady);
    }

    @Test
    void serves_the_values_of_the_accepted_poll() {
      DefaultConfigDirectorClient rejected = clientRejectedTwice();
      rejected.initialize();

      sleeper.letTheNextWaitElapse();
      sleeper.letTheNextWaitElapse();

      await().atMost(TIMEOUT).until(rejected::isReady);
      assertThat(rejected.getString("greeting", "fallback")).isEqualTo("hello");
    }

    @Test
    void polls_at_once_when_initialize_is_called_again_after_a_rejected_poll() {
      DefaultConfigDirectorClient rejected = clientRejectedTwice();
      rejected.initialize();

      rejected.initialize();

      assertThat(configRequests.get()).isEqualTo(2);
    }
  }

  @Nested
  @DisplayName("telemetry and the connection")
  class TelemetryAndTheConnection {

    private DefaultConfigDirectorClient streamingClientWhoseTelemetryIsRejected() {
      return clientAgainst(
          ConnectionMode.STREAMING, List.of(ClientAfterARejectedRequestTest::openTheStream), 401);
    }

    @Test
    void stays_ready_when_a_telemetry_report_is_rejected() {
      DefaultConfigDirectorClient ready = streamingClientWhoseTelemetryIsRejected();
      ready.initialize();
      ready.getString("greeting", "fallback");

      await().atMost(TIMEOUT).until(() -> !telemetryBodies.isEmpty());

      assertThat(ready.isReady()).isTrue();
    }

    @Test
    void keeps_the_stream_it_has_when_a_telemetry_report_is_rejected() {
      DefaultConfigDirectorClient ready = streamingClientWhoseTelemetryIsRejected();
      ready.initialize();
      ready.getString("greeting", "fallback");

      await().atMost(TIMEOUT).until(() -> !telemetryBodies.isEmpty());

      await()
          .during(Duration.ofMillis(300))
          .atMost(TIMEOUT)
          .until(() -> configRequests.get() == 1);
    }

    @Test
    void logs_no_error_when_a_telemetry_report_is_rejected() {
      DefaultConfigDirectorClient ready = streamingClientWhoseTelemetryIsRejected();
      ready.initialize();
      ready.getString("greeting", "fallback");

      await().atMost(TIMEOUT).until(() -> !telemetryBodies.isEmpty());

      assertThat(logs.errors()).isEmpty();
    }

    @Test
    void reports_telemetry_after_a_rejected_poll() {
      DefaultConfigDirectorClient rejectedOnce =
          clientAgainst(
              ConnectionMode.POLLING,
              List.of(
                  ClientAfterARejectedRequestTest::rejectTheSdkKey,
                  ClientAfterARejectedRequestTest::answerTheBundle),
              200);
      rejectedOnce.initialize();
      sleeper.letTheNextWaitElapse();
      await().atMost(TIMEOUT).until(rejectedOnce::isReady);

      rejectedOnce.getString("greeting", "fallback");

      await().atMost(TIMEOUT).until(() -> !telemetryBodies.isEmpty());
      assertThat(telemetryBodies.get(0)).contains("\"key\":\"greeting\"");
    }
  }
}
