package com.configdirector.internal.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;

import com.configdirector.internal.SdkIdentity;
import com.configdirector.internal.evaluation.Config;
import com.configdirector.testing.LogCapture;
import com.configdirector.testing.ManualSleeper;
import com.configdirector.testing.TestHttpServer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class PollingTransportTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);
  private static final double RANDOM_FRACTION_OF_THE_SHORTEST_WAIT = 0;
  private static final String BUNDLE =
      "{\"timestamp\":\"t1\",\"configs\":{\"k\":{\"id\":\"c1\",\"key\":\"k\",\"type\":\"string\","
          + "\"target\":{\"defaultValue\":\"on\",\"rules\":[]}}}}";

  private final List<ConfigBundle> bundles = Collections.synchronizedList(new ArrayList<>());
  private final HttpClient http = new HttpClient();

  private Transport transport;

  @AfterEach
  void tearDown() {
    if (transport != null) {
      transport.close();
    }
    http.close();
  }

  private static <T> List<T> snapshot(List<T> shared) {
    synchronized (shared) {
      return new ArrayList<>(shared);
    }
  }

  private TransportOptions optionsFor(String baseUrl, Duration interval) {
    return new TransportOptions(
        "sdk-key",
        baseUrl,
        new SdkIdentity("some-wrapper", "1.2.3"),
        Map.of("sdkName", "java-server-sdk"),
        LoggerFactory.getLogger(PollingTransportTest.class),
        bundles::add,
        http,
        interval);
  }

  private static void respondWith(TestHttpServer.Session session, String body) {
    session.respond(
        200,
        "Content-Type: application/json",
        "Content-Length: " + body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length,
        "Connection: close");
    session.send(body);
    session.close();
  }

  private static TestHttpServer serverReturning(int status, String body) {
    return start(
        session -> {
          if (body == null) {
            session.respond(status, "Content-Length: 0", "Connection: close");
          } else {
            session.respond(
                status,
                "Content-Type: application/json",
                "Content-Length: " + body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length,
                "Connection: close");
            session.send(body);
          }
          session.close();
        });
  }

  private static TestHttpServer serverAnsweringInOrder(
      List<Consumer<TestHttpServer.Session>> answers) {
    AtomicInteger polls = new AtomicInteger();
    return start(
        session -> {
          int index = Math.min(polls.getAndIncrement(), answers.size() - 1);
          answers.get(index).accept(session);
        });
  }

  private static Consumer<TestHttpServer.Session> answerWithStatus(int status, String body) {
    return session -> {
      session.respond(status, "Content-Length: " + body.length(), "Connection: close");
      session.send(body);
      session.close();
    };
  }

  private static void answerWithTheBundle(TestHttpServer.Session session) {
    respondWith(session, BUNDLE);
  }

  private static TestHttpServer start(Consumer<TestHttpServer.Session> handler) {
    try {
      return TestHttpServer.start(handler);
    } catch (java.io.IOException error) {
      throw new IllegalStateException(error);
    }
  }

  private static String sessionIdOf(String body) {
    Matcher matcher = Pattern.compile("\"sessionId\":\"([^\"]*)\"").matcher(body);
    assertThat(matcher.find()).as("body carries a sessionId: %s", body).isTrue();
    return matcher.group(1);
  }

  @Nested
  @DisplayName("the first fetch")
  class FirstFetch {

    @Test
    void delivers_the_bundle_it_receives() throws Exception {
      try (TestHttpServer server = serverReturning(200, BUNDLE)) {
        transport = new PollingTransport(optionsFor(server.url("/"), Duration.ZERO));

        transport.connect(TIMEOUT);

        assertThat(snapshot(bundles)).hasSize(1);
        Config config = snapshot(bundles).get(0).configs().get("k");
        assertThat(config.target().defaultValue()).isEqualTo("on");
      }
    }

    @Test
    void posts_the_sdk_key_and_meta_context() throws Exception {
      List<String> bodies = Collections.synchronizedList(new ArrayList<>());
      try (TestHttpServer server =
          start(
              session -> {
                bodies.add(session.bodyAsString());
                session.respond(200, "Content-Length: " + BUNDLE.length(), "Connection: close");
                session.send(BUNDLE);
                session.close();
              })) {
        transport = new PollingTransport(optionsFor(server.url("/"), Duration.ZERO));

        transport.connect(TIMEOUT);

        assertThat(snapshot(bodies).get(0))
            .contains("\"serverSdkKey\":\"sdk-key\"")
            .contains("\"sdkName\":\"java-server-sdk\"")
            .doesNotContain("lastUpdateTimestamp");
      }
    }

    @Test
    void sends_a_uuid_session_id() throws Exception {
      List<String> bodies = Collections.synchronizedList(new ArrayList<>());
      try (TestHttpServer server =
          start(
              session -> {
                bodies.add(session.bodyAsString());
                session.respond(200, "Content-Length: " + BUNDLE.length(), "Connection: close");
                session.send(BUNDLE);
                session.close();
              })) {
        transport = new PollingTransport(optionsFor(server.url("/"), Duration.ZERO));

        transport.connect(TIMEOUT);

        String sessionId = sessionIdOf(snapshot(bodies).get(0));
        assertThat(UUID.fromString(sessionId).toString()).isEqualTo(sessionId);
      }
    }

    @Test
    void sends_the_sdk_user_agent() throws Exception {
      List<String> agents = Collections.synchronizedList(new ArrayList<>());
      try (TestHttpServer server =
          start(
              session -> {
                agents.add(session.header("User-Agent"));
                session.respond(200, "Content-Length: " + BUNDLE.length(), "Connection: close");
                session.send(BUNDLE);
                session.close();
              })) {
        transport = new PollingTransport(optionsFor(server.url("/"), Duration.ZERO));

        transport.connect(TIMEOUT);

        assertThat(snapshot(agents).get(0)).isEqualTo("some-wrapper/1.2.3");
      }
    }

    @Test
    void a_no_content_response_delivers_nothing() throws Exception {
      try (TestHttpServer server = serverReturning(204, null)) {
        transport = new PollingTransport(optionsFor(server.url("/"), Duration.ZERO));

        transport.connect(TIMEOUT);

        assertThat(snapshot(bundles)).isEmpty();
      }
    }
  }

  @Nested
  @DisplayName("failures")
  class Failures {

    @Test
    void a_5xx_is_transient_and_polling_carries_on() throws Exception {
      try (TestHttpServer server = serverReturning(503, null)) {
        transport = new PollingTransport(optionsFor(server.url("/"), Duration.ofMillis(50)));

        assertThatExceptionOfType(ConfigDirectorConnectionException.class)
            .isThrownBy(() -> transport.connect(TIMEOUT))
            .withMessageContaining("503");

        // The first fetch threw, but the transport kept polling in the background.
        await().atMost(TIMEOUT).until(() -> server.connectionCount() > 1);
        assertThat(transport.isConnected()).isTrue();
      }
    }

    @Test
    void a_429_is_transient_and_polling_carries_on() throws Exception {
      try (TestHttpServer server = serverReturning(429, null)) {
        transport = new PollingTransport(optionsFor(server.url("/"), Duration.ofMillis(50)));

        assertThatExceptionOfType(ConfigDirectorConnectionException.class)
            .isThrownBy(() -> transport.connect(TIMEOUT))
            .withMessageContaining("429")
            .withMessageNotContaining("retry attempts will be ignored");

        await().atMost(TIMEOUT).until(() -> server.connectionCount() > 1);
        assertThat(transport.isConnected()).isTrue();
      }
    }

    @Test
    void an_unparseable_body_is_reported_as_a_connection_failure() throws Exception {
      try (TestHttpServer server = serverReturning(200, "not json")) {
        transport = new PollingTransport(optionsFor(server.url("/"), Duration.ZERO));

        assertThatExceptionOfType(ConfigDirectorConnectionException.class)
            .isThrownBy(() -> transport.connect(TIMEOUT))
            .withMessageContaining("Failed to parse");
      }
    }

    @Test
    void an_unusable_url_is_unrecoverable() {
      transport = new PollingTransport(optionsFor("not-a-url", Duration.ZERO));

      assertThatExceptionOfType(ConfigDirectorConnectionException.class)
          .isThrownBy(() -> transport.connect(TIMEOUT))
          .withMessageContaining("retry attempts will be ignored");
    }

    @Test
    void a_refused_connection_is_transient() {
      transport = new PollingTransport(optionsFor("http://127.0.0.1:1/", Duration.ZERO));

      assertThatExceptionOfType(ConfigDirectorConnectionException.class)
          .isThrownBy(() -> transport.connect(TIMEOUT))
          .withMessageContaining("Connection failed with error");
    }
  }

  @Nested
  @DisplayName("after a rejected poll")
  class AfterARejectedPoll {

    private static final Duration POLLING_INTERVAL = Duration.ofSeconds(10);
    private static final String REJECTED_IN_FULL_AFTER_30_SECONDS =
        "Connection failed with status: 401 (Unauthorized). The client will try again in 30"
            + " seconds.";

    private final ManualSleeper sleeper = new ManualSleeper();
    private final LogCapture logs = new LogCapture(PollingTransportTest.class);

    @BeforeEach
    void captureLogs() {
      logs.start();
    }

    @AfterEach
    void stopCapturingLogs() {
      logs.stop();
    }

    private PollingTransport transportFor(String baseUrl, Duration interval) {
      PollingTransport created =
          new PollingTransport(
              optionsFor(baseUrl, interval)
                  .withSleeperAndRandomFractions(
                      sleeper, () -> RANDOM_FRACTION_OF_THE_SHORTEST_WAIT));
      transport = created;
      return created;
    }

    private PollingTransport transportFor(TestHttpServer server) {
      return transportFor(server.url("/"), POLLING_INTERVAL);
    }

    private void connectExpectingAFailure(PollingTransport polling) {
      assertThatExceptionOfType(ConfigDirectorConnectionException.class)
          .isThrownBy(() -> polling.connect(TIMEOUT));
    }

    private Consumer<TestHttpServer.Session> unauthorized() {
      return answerWithStatus(401, "Unauthorized");
    }

    @Test
    void names_the_status_the_servers_answer_and_the_next_wait_for_a_rejected_connect() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(unauthorized()))) {
        PollingTransport polling = transportFor(server);

        assertThatExceptionOfType(ConfigDirectorConnectionException.class)
            .isThrownBy(() -> polling.connect(TIMEOUT))
            .withMessage(REJECTED_IN_FULL_AFTER_30_SECONDS);
      }
    }

    @Test
    void carries_the_status_on_the_error_of_a_rejected_connect() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(unauthorized()))) {
        PollingTransport polling = transportFor(server);

        assertThatExceptionOfType(ConfigDirectorConnectionException.class)
            .isThrownBy(() -> polling.connect(TIMEOUT))
            .satisfies(error -> assertThat(error.status()).isEqualTo(401));
      }
    }

    @Test
    void leaves_a_blank_server_answer_out_of_the_error() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(answerWithStatus(401, "   ")))) {
        PollingTransport polling = transportFor(server);

        assertThatExceptionOfType(ConfigDirectorConnectionException.class)
            .isThrownBy(() -> polling.connect(TIMEOUT))
            .withMessage(
                "Connection failed with status: 401. The client will try again in 30 seconds.");
      }
    }

    @Test
    void sends_no_poll_while_the_rejection_wait_lasts() {
      try (TestHttpServer server =
          serverAnsweringInOrder(
              List.of(unauthorized(), PollingTransportTest::answerWithTheBundle))) {
        PollingTransport polling = transportFor(server);

        connectExpectingAFailure(polling);

        await()
            .during(Duration.ofMillis(300))
            .atMost(TIMEOUT)
            .until(() -> server.connectionCount() == 1);
      }
    }

    @Test
    void waits_the_rejection_wait_when_it_is_longer_than_its_polling_interval() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(unauthorized()))) {
        PollingTransport polling = transportFor(server);

        connectExpectingAFailure(polling);

        sleeper.awaitRequestedWaits(1);
        assertThat(sleeper.requestedWaits()).containsExactly(Duration.ofSeconds(30));
      }
    }

    @Test
    void waits_its_polling_interval_when_that_is_longer_than_the_rejection_wait() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(unauthorized()))) {
        PollingTransport polling = transportFor(server.url("/"), Duration.ofMinutes(5));

        connectExpectingAFailure(polling);

        sleeper.awaitRequestedWaits(1);
        assertThat(sleeper.requestedWaits()).containsExactly(Duration.ofMinutes(5));
      }
    }

    @Test
    void polls_again_when_the_rejection_wait_is_over() {
      try (TestHttpServer server =
          serverAnsweringInOrder(
              List.of(unauthorized(), PollingTransportTest::answerWithTheBundle))) {
        PollingTransport polling = transportFor(server);
        connectExpectingAFailure(polling);

        sleeper.letTheNextWaitElapse();

        await().atMost(TIMEOUT).until(() -> server.connectionCount() == 2);
      }
    }

    @Test
    void delivers_the_config_bundle_of_the_poll_accepted_after_a_rejection() {
      try (TestHttpServer server =
          serverAnsweringInOrder(
              List.of(unauthorized(), PollingTransportTest::answerWithTheBundle))) {
        PollingTransport polling = transportFor(server);
        connectExpectingAFailure(polling);

        sleeper.letTheNextWaitElapse();

        await().atMost(TIMEOUT).until(() -> !snapshot(bundles).isEmpty());
        assertThat(snapshot(bundles).get(0).configs()).containsKey("k");
      }
    }

    @Test
    void polls_on_its_interval_again_once_a_poll_is_accepted() {
      try (TestHttpServer server =
          serverAnsweringInOrder(
              List.of(unauthorized(), PollingTransportTest::answerWithTheBundle))) {
        PollingTransport polling = transportFor(server);
        connectExpectingAFailure(polling);

        sleeper.letTheNextWaitElapse();

        sleeper.awaitRequestedWaits(2);
        assertThat(sleeper.requestedWaits()).containsExactly(Duration.ofSeconds(30), POLLING_INTERVAL);
      }
    }

    @Test
    void waits_the_second_step_of_the_rejection_schedule_after_two_rejections_in_a_row() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(unauthorized()))) {
        PollingTransport polling = transportFor(server);
        connectExpectingAFailure(polling);

        sleeper.letTheNextWaitElapse();

        sleeper.awaitRequestedWaits(2);
        assertThat(sleeper.requestedWaits())
            .containsExactly(Duration.ofSeconds(30), Duration.ofMinutes(1));
      }
    }

    @Test
    void starts_the_rejection_schedule_over_after_an_accepted_poll() {
      try (TestHttpServer server =
          serverAnsweringInOrder(
              List.of(unauthorized(), PollingTransportTest::answerWithTheBundle, unauthorized()))) {
        PollingTransport polling = transportFor(server);
        connectExpectingAFailure(polling);

        sleeper.letTheNextWaitElapse();
        sleeper.letTheNextWaitElapse();

        sleeper.awaitRequestedWaits(3);
        assertThat(sleeper.requestedWaits())
            .containsExactly(Duration.ofSeconds(30), POLLING_INTERVAL, Duration.ofSeconds(30));
      }
    }

    @Test
    void keeps_the_count_of_rejections_in_a_row_across_a_failure_that_is_not_a_rejection() {
      try (TestHttpServer server =
          serverAnsweringInOrder(
              List.of(unauthorized(), answerWithStatus(503, ""), unauthorized()))) {
        PollingTransport polling = transportFor(server);
        connectExpectingAFailure(polling);

        sleeper.letTheNextWaitElapse();
        sleeper.letTheNextWaitElapse();

        sleeper.awaitRequestedWaits(3);
        assertThat(sleeper.requestedWaits())
            .containsExactly(Duration.ofSeconds(30), POLLING_INTERVAL, Duration.ofMinutes(1));
      }
    }

    @Test
    void polls_on_its_interval_after_a_failure_that_is_not_a_rejection() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(answerWithStatus(503, "")))) {
        PollingTransport polling = transportFor(server);

        connectExpectingAFailure(polling);

        sleeper.awaitRequestedWaits(1);
        assertThat(sleeper.requestedWaits()).containsExactly(POLLING_INTERVAL);
      }
    }

    @Test
    void sends_no_poll_after_it_is_closed_during_the_rejection_wait() {
      try (TestHttpServer server =
          serverAnsweringInOrder(
              List.of(unauthorized(), PollingTransportTest::answerWithTheBundle))) {
        PollingTransport polling = transportFor(server);
        connectExpectingAFailure(polling);
        sleeper.awaitRequestedWaits(1);

        polling.close();
        sleeper.letTheNextWaitElapse();

        await()
            .during(Duration.ofMillis(300))
            .atMost(TIMEOUT)
            .until(() -> server.connectionCount() == 1);
        assertThat(polling.isConnected()).isFalse();
      }
    }

    @Test
    void sends_no_poll_after_it_is_closed_while_its_rejected_connect_is_in_flight()
        throws Exception {
      try (TestHttpServer.Queued server = TestHttpServer.startQueued()) {
        PollingTransport polling = transportFor(server.url("/"), POLLING_INTERVAL);
        AtomicReference<RuntimeException> connectFailure = new AtomicReference<>();
        Thread connecting =
            new Thread(
                () -> {
                  try {
                    polling.connect(TIMEOUT);
                  } catch (RuntimeException failure) {
                    connectFailure.set(failure);
                  }
                },
                "connecting");
        connecting.start();

        TestHttpServer.Session session = server.next();
        polling.close();
        unauthorized().accept(session);
        connecting.join(TIMEOUT.toMillis());
        sleeper.letTheNextWaitElapse();

        assertThat(connectFailure.get()).isInstanceOf(ConfigDirectorConnectionException.class);

        await()
            .during(Duration.ofMillis(300))
            .atMost(TIMEOUT)
            .until(() -> server.connectionCount() == 1);
        assertThat(polling.isConnected()).isFalse();
      }
    }

    @Test
    void logs_an_error_when_a_poll_is_rejected_after_an_accepted_connect() {
      try (TestHttpServer server =
          serverAnsweringInOrder(
              List.of(PollingTransportTest::answerWithTheBundle, unauthorized()))) {
        PollingTransport polling = transportFor(server);
        polling.connect(TIMEOUT);

        sleeper.letTheNextWaitElapse();

        sleeper.awaitRequestedWaits(2);
        assertThat(logs.errors()).containsExactly("[PollingTransport] Error during polling");
        assertThat(logs.causesOfErrors()).containsExactly(REJECTED_IN_FULL_AFTER_30_SECONDS);
      }
    }

    @Test
    void logs_one_warning_naming_the_next_wait_for_a_later_rejection_of_the_run() {
      try (TestHttpServer server =
          serverAnsweringInOrder(
              List.of(PollingTransportTest::answerWithTheBundle, unauthorized()))) {
        PollingTransport polling = transportFor(server);
        polling.connect(TIMEOUT);

        sleeper.letTheNextWaitElapse();
        sleeper.letTheNextWaitElapse();

        sleeper.awaitRequestedWaits(3);
        assertThat(logs.warnings())
            .containsExactly(
                "[PollingTransport] Connection failed with status: 401 (Unauthorized) again. The"
                    + " client will try again in 1 minute.");
      }
    }

    @Test
    void logs_no_error_for_a_later_rejection_of_the_run() {
      try (TestHttpServer server =
          serverAnsweringInOrder(
              List.of(PollingTransportTest::answerWithTheBundle, unauthorized()))) {
        PollingTransport polling = transportFor(server);
        polling.connect(TIMEOUT);

        sleeper.letTheNextWaitElapse();
        sleeper.letTheNextWaitElapse();

        sleeper.awaitRequestedWaits(3);
        assertThat(logs.causesOfErrors()).containsExactly(REJECTED_IN_FULL_AFTER_30_SECONDS);
      }
    }

    @Test
    void logs_an_error_again_for_a_rejection_after_an_accepted_poll() {
      try (TestHttpServer server =
          serverAnsweringInOrder(
              List.of(unauthorized(), PollingTransportTest::answerWithTheBundle, unauthorized()))) {
        PollingTransport polling = transportFor(server);
        connectExpectingAFailure(polling);

        sleeper.letTheNextWaitElapse();
        sleeper.letTheNextWaitElapse();

        sleeper.awaitRequestedWaits(3);
        assertThat(logs.causesOfErrors()).containsExactly(REJECTED_IN_FULL_AFTER_30_SECONDS);
      }
    }

    @Test
    void polls_at_once_when_connect_is_called_during_the_rejection_wait() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(unauthorized()))) {
        PollingTransport polling = transportFor(server);
        connectExpectingAFailure(polling);

        connectExpectingAFailure(polling);

        assertThat(server.connectionCount()).isEqualTo(2);
      }
    }

    @Test
    void reports_a_connect_rejected_during_the_rejection_wait_in_full() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(unauthorized()))) {
        PollingTransport polling = transportFor(server);
        connectExpectingAFailure(polling);

        assertThatExceptionOfType(ConfigDirectorConnectionException.class)
            .isThrownBy(() -> polling.connect(TIMEOUT))
            .withMessage(
                "Connection failed with status: 401 (Unauthorized). The client will try again in 1"
                    + " minute.");
      }
    }

    @Test
    void leaves_one_scheduled_poll_after_connect_is_called_during_the_rejection_wait() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(unauthorized()))) {
        PollingTransport polling = transportFor(server);
        connectExpectingAFailure(polling);
        sleeper.awaitRequestedWaits(1);
        connectExpectingAFailure(polling);
        sleeper.awaitRequestedWaits(2);

        sleeper.letTheNextWaitElapse();

        sleeper.awaitRequestedWaits(3);
        await()
            .during(Duration.ofMillis(300))
            .atMost(TIMEOUT)
            .until(() -> server.connectionCount() == 3);
      }
    }
  }

  @Nested
  @DisplayName("polling")
  class Polling {

    @Test
    void keeps_fetching_on_the_interval() throws Exception {
      try (TestHttpServer server = serverReturning(200, BUNDLE)) {
        transport = new PollingTransport(optionsFor(server.url("/"), Duration.ofMillis(50)));

        transport.connect(TIMEOUT);

        await().atMost(TIMEOUT).until(() -> snapshot(bundles).size() >= 3);
        assertThat(transport.isConnected()).isTrue();
      }
    }

    @Test
    void echoes_the_last_timestamp_so_the_server_can_answer_with_a_delta() throws Exception {
      List<String> bodies = Collections.synchronizedList(new ArrayList<>());
      AtomicInteger served = new AtomicInteger();
      try (TestHttpServer server =
          start(
              session -> {
                bodies.add(session.bodyAsString());
                String body = BUNDLE.replace("\"t1\"", "\"t" + served.incrementAndGet() + "\"");
                session.respond(200, "Content-Length: " + body.length(), "Connection: close");
                session.send(body);
                session.close();
              })) {
        transport = new PollingTransport(optionsFor(server.url("/"), Duration.ofMillis(50)));

        transport.connect(TIMEOUT);

        await().atMost(TIMEOUT).until(() -> snapshot(bodies).size() >= 2);
        assertThat(snapshot(bodies).get(0)).doesNotContain("lastUpdateTimestamp");
        assertThat(snapshot(bodies).get(1)).contains("\"lastUpdateTimestamp\":\"t1\"");
      }
    }

    @Test
    void sends_the_same_session_id_on_every_poll() throws Exception {
      List<String> bodies = Collections.synchronizedList(new ArrayList<>());
      try (TestHttpServer server =
          start(
              session -> {
                bodies.add(session.bodyAsString());
                session.respond(200, "Content-Length: " + BUNDLE.length(), "Connection: close");
                session.send(BUNDLE);
                session.close();
              })) {
        transport = new PollingTransport(optionsFor(server.url("/"), Duration.ofMillis(50)));

        transport.connect(TIMEOUT);

        await().atMost(TIMEOUT).until(() -> snapshot(bodies).size() >= 2);
        List<String> seen = snapshot(bodies);
        assertThat(sessionIdOf(seen.get(1))).isEqualTo(sessionIdOf(seen.get(0)));
      }
    }

    @Test
    void close_stops_the_poller() throws Exception {
      try (TestHttpServer server = serverReturning(200, BUNDLE)) {
        transport = new PollingTransport(optionsFor(server.url("/"), Duration.ofMillis(50)));
        transport.connect(TIMEOUT);
        await().atMost(TIMEOUT).until(() -> snapshot(bundles).size() >= 2);

        transport.close();
        int afterClose = server.connectionCount();

        Thread.sleep(300);
        assertThat(server.connectionCount()).isEqualTo(afterClose);
        assertThat(transport.isConnected()).isFalse();
      }
    }

    @Test
    void close_during_the_first_fetch_leaves_no_poller_behind() throws Exception {
      try (TestHttpServer.Queued server = TestHttpServer.startQueued()) {
        transport = new PollingTransport(optionsFor(server.url("/"), Duration.ofMillis(50)));

        Thread connecting = new Thread(() -> transport.connect(TIMEOUT), "connecting");
        connecting.start();

        // next() returns once the request is fully on the wire and nothing has answered it, so
        // close() lands in the window between the first fetch and the poller it starts after.
        TestHttpServer.Session session = server.next();
        transport.close();
        respondWith(session, BUNDLE);
        connecting.join(TIMEOUT.toMillis());

        int afterClose = server.connectionCount();
        Thread.sleep(300);
        assertThat(transport.isConnected()).isFalse();
        assertThat(server.connectionCount()).isEqualTo(afterClose);
      }
    }

    @Test
    void close_stops_waiting_once_its_budget_runs_out() throws Exception {
      AtomicInteger connections = new AtomicInteger();
      java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
      // Answers the first fetch so the poller starts, then never answers another. close() then
      // has a live polling thread to join, and it is stuck in a request with 30 seconds to run.
      try (TestHttpServer server =
          start(
              session -> {
                if (connections.incrementAndGet() == 1) {
                  respondWith(session, BUNDLE);
                  return;
                }
                try {
                  release.await(30, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                }
              })) {
        transport = new PollingTransport(optionsFor(server.url("/"), Duration.ofMillis(50)));
        transport.connect(Duration.ofSeconds(30));
        await().atMost(TIMEOUT).until(() -> connections.get() > 1);

        try {
          long start = System.nanoTime();
          transport.close(Duration.ofMillis(200));
          Duration took = Duration.ofNanos(System.nanoTime() - start);

          assertThat(took).isLessThan(Duration.ofSeconds(2));
        } finally {
          release.countDown();
        }
      }
    }

    @Test
    void close_is_idempotent() throws Exception {
      try (TestHttpServer server = serverReturning(200, BUNDLE)) {
        transport = new PollingTransport(optionsFor(server.url("/"), Duration.ofMillis(50)));
        transport.connect(TIMEOUT);

        transport.close();
        transport.close();

        assertThat(transport.isConnected()).isFalse();
      }
    }
  }

  @Nested
  @DisplayName("the factory")
  class Factory {

    @Test
    void builds_the_transport_the_mode_names() {
      TransportOptions options = optionsFor("https://api.test/", Duration.ofSeconds(60));

      assertThat(Transports.create(LiveConnectionMode.STREAMING, options))
          .isInstanceOf(StreamingTransport.class);
      assertThat(Transports.create(LiveConnectionMode.POLLING, options))
          .isInstanceOf(PollingTransport.class);
    }
  }
}
