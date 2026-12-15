package com.configdirector.internal.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.configdirector.internal.SdkIdentity;
import com.configdirector.testing.LogCapture;
import com.configdirector.testing.ManualSleeper;
import com.configdirector.testing.TestHttpServer;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class StreamingTransportTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(10);
  private static final double RANDOM_FRACTION_OF_THE_SHORTEST_WAIT = 0;
  private static final double RANDOM_FRACTION_OF_THE_LONGEST_WAIT = 1 - Math.ulp(1.0);

  // What the server promises: axum's KeepAlive::default() sends a comment every 15 seconds, so a
  // stream that has been silent for meaningfully longer than that is not idle, it is broken.
  private static final Duration SERVER_KEEPALIVE = Duration.ofSeconds(15);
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

  private TransportOptions optionsFor(String baseUrl) {
    return new TransportOptions(
        "sdk-key",
        baseUrl,
        new SdkIdentity("some-wrapper", "1.2.3"),
        Map.of("sdkName", "java-server-sdk"),
        LoggerFactory.getLogger(StreamingTransportTest.class),
        bundles::add,
        http,
        Duration.ofSeconds(60));
  }

  private static TestHttpServer start(Consumer<TestHttpServer.Session> handler) {
    try {
      return TestHttpServer.start(handler);
    } catch (IOException error) {
      throw new IllegalStateException(error);
    }
  }

  private static TestHttpServer serverAnsweringInOrder(
      List<Consumer<TestHttpServer.Session>> answers) {
    AtomicInteger streamRequests = new AtomicInteger();
    return start(
        session -> {
          if (session.path().equals("/server/heartbeat/v1")) {
            session.respond(204, "Content-Length: 0", "Connection: close");
            session.close();
            return;
          }
          int index = Math.min(streamRequests.getAndIncrement(), answers.size() - 1);
          answers.get(index).accept(session);
        });
  }

  private static Consumer<TestHttpServer.Session> answerWithStatus(int status) {
    return session -> {
      session.respond(status, "Content-Length: 0", "Connection: close");
      session.close();
    };
  }

  private static void openTheStream(TestHttpServer.Session session) {
    session.respondStreaming();
    session.send("data: " + BUNDLE + "\n\n");
  }

  private static void openTheStreamThenEndIt(TestHttpServer.Session session) {
    openTheStream(session);
    session.close();
  }

  private static String sessionIdOf(String body) {
    Matcher matcher = Pattern.compile("\"sessionId\":\"([^\"]*)\"").matcher(body);
    assertThat(matcher.find()).as("body carries a sessionId: %s", body).isTrue();
    return matcher.group(1);
  }

  @Nested
  @DisplayName("a live stream")
  class Live {

    @Test
    void connect_returns_once_the_stream_opens() throws Exception {
      BlockingQueue<TestHttpServer.Session> live = new LinkedBlockingQueue<>();
      try (TestHttpServer server =
          start(
              session -> {
                session.respondStreaming();
                live.add(session);
              })) {
        transport = new StreamingTransport(optionsFor(server.url("/")));

        transport.connect(TIMEOUT);

        assertThat(transport.isConnected()).isTrue();
        assertThat(live.poll(5, TimeUnit.SECONDS)).isNotNull();
      }
    }

    @Test
    void delivers_a_bundle_pushed_as_an_event() throws Exception {
      BlockingQueue<TestHttpServer.Session> live = new LinkedBlockingQueue<>();
      try (TestHttpServer server =
          start(
              session -> {
                session.respondStreaming();
                live.add(session);
              })) {
        transport = new StreamingTransport(optionsFor(server.url("/")));
        transport.connect(TIMEOUT);

        TestHttpServer.Session session = live.poll(5, TimeUnit.SECONDS);
        assertThat(session).isNotNull();
        session.send("data: " + BUNDLE + "\n\n");

        await().atMost(TIMEOUT).until(() -> !snapshot(bundles).isEmpty());
        assertThat(snapshot(bundles).get(0).configs()).containsKey("k");
      }
    }

    @Test
    void an_unparseable_event_is_skipped_without_dropping_the_stream() throws Exception {
      BlockingQueue<TestHttpServer.Session> live = new LinkedBlockingQueue<>();
      try (TestHttpServer server =
          start(
              session -> {
                session.respondStreaming();
                live.add(session);
              })) {
        transport = new StreamingTransport(optionsFor(server.url("/")));
        transport.connect(TIMEOUT);

        TestHttpServer.Session session = live.poll(5, TimeUnit.SECONDS);
        assertThat(session).isNotNull();
        session.send("data: not json\n\n");
        session.send("data: " + BUNDLE + "\n\n");

        await().atMost(TIMEOUT).until(() -> !snapshot(bundles).isEmpty());
        assertThat(snapshot(bundles)).hasSize(1);
        assertThat(transport.isConnected()).isTrue();
      }
    }

    @Test
    void posts_the_sdk_key_and_accepts_an_event_stream() throws Exception {
      BlockingQueue<String> bodies = new LinkedBlockingQueue<>();
      BlockingQueue<String> accepts = new LinkedBlockingQueue<>();
      try (TestHttpServer server =
          start(
              session -> {
                bodies.add(session.bodyAsString());
                accepts.add(session.header("Accept"));
                session.respondStreaming();
              })) {
        transport = new StreamingTransport(optionsFor(server.url("/")));
        transport.connect(TIMEOUT);

        assertThat(bodies.poll(5, TimeUnit.SECONDS)).contains("\"serverSdkKey\":\"sdk-key\"");
        assertThat(accepts.poll(5, TimeUnit.SECONDS)).isEqualTo("text/event-stream");
      }
    }

    @Test
    void sends_the_sdk_user_agent() throws Exception {
      BlockingQueue<String> agents = new LinkedBlockingQueue<>();
      try (TestHttpServer server =
          start(
              session -> {
                agents.add(session.header("User-Agent"));
                session.respondStreaming();
              })) {
        transport = new StreamingTransport(optionsFor(server.url("/")));
        transport.connect(TIMEOUT);

        assertThat(agents.poll(5, TimeUnit.SECONDS)).isEqualTo("some-wrapper/1.2.3");
      }
    }

    @Test
    void sends_a_uuid_session_id() throws Exception {
      BlockingQueue<String> bodies = new LinkedBlockingQueue<>();
      try (TestHttpServer server =
          start(
              session -> {
                bodies.add(session.bodyAsString());
                session.respondStreaming();
              })) {
        transport = new StreamingTransport(optionsFor(server.url("/")));
        transport.connect(TIMEOUT);

        String body = bodies.poll(5, TimeUnit.SECONDS);
        assertThat(body).isNotNull();
        String sessionId = sessionIdOf(body);
        assertThat(UUID.fromString(sessionId).toString()).isEqualTo(sessionId);
      }
    }
  }

  @Nested
  @DisplayName("failures")
  class Failures {

    @Test
    void a_5xx_keeps_retrying_and_connect_returns_on_the_timeout() throws Exception {
      try (TestHttpServer server =
          start(
              session -> {
                session.respond(503, "Content-Length: 0", "Connection: close");
                session.close();
              })) {
        transport = new StreamingTransport(optionsFor(server.url("/")));

        // Not a failure: the stream keeps retrying and the caller is told it is not connected.
        transport.connect(Duration.ofMillis(300));

        assertThat(transport.isConnected()).isFalse();
        await().atMost(TIMEOUT).until(() -> server.connectionCount() >= 2);
      }
    }

    @Test
    void a_429_keeps_retrying_and_connect_returns_on_the_timeout() throws Exception {
      try (TestHttpServer server =
          start(
              session -> {
                session.respond(429, "Content-Length: 0", "Connection: close");
                session.close();
              })) {
        transport = new StreamingTransport(optionsFor(server.url("/")));

        transport.connect(Duration.ofMillis(300));

        assertThat(transport.isConnected()).isFalse();
        await().atMost(TIMEOUT).until(() -> server.connectionCount() >= 2);
      }
    }
  }

  @Nested
  @DisplayName("lifecycle")
  class Lifecycle {

    @Test
    void close_drops_the_stream() throws Exception {
      try (TestHttpServer server = start(TestHttpServer.Session::respondStreaming)) {
        transport = new StreamingTransport(optionsFor(server.url("/")));
        transport.connect(TIMEOUT);
        assertThat(transport.isConnected()).isTrue();

        transport.close();

        assertThat(transport.isConnected()).isFalse();
      }
    }

    @Test
    void connect_after_close_opens_a_fresh_stream() throws Exception {
      try (TestHttpServer server = start(TestHttpServer.Session::respondStreaming)) {
        transport = new StreamingTransport(optionsFor(server.url("/")));
        transport.connect(TIMEOUT);
        transport.close();

        transport.connect(TIMEOUT);

        assertThat(transport.isConnected()).isTrue();
        assertThat(server.connectionCount()).isEqualTo(2);
      }
    }

    @Test
    void close_is_idempotent() throws Exception {
      try (TestHttpServer server = start(TestHttpServer.Session::respondStreaming)) {
        transport = new StreamingTransport(optionsFor(server.url("/")));
        transport.connect(TIMEOUT);

        transport.close();
        transport.close();

        assertThat(transport.isConnected()).isFalse();
      }
    }

    @Test
    void close_before_connect_is_harmless() {
      transport = new StreamingTransport(optionsFor("https://example.test/"));

      transport.close();

      assertThat(transport.isConnected()).isFalse();
    }
  }

  @Nested
  @DisplayName("a stream that goes silent")
  class Stalled {

    @Test
    void is_given_up_on_and_reconnected() throws Exception {
      // The stream opens, delivers once, and then says nothing at all: no events, and no keepalive
      // comments either. Nothing closes the socket, so only a read timeout can notice.
      try (TestHttpServer server =
          start(
              session -> {
                session.respondStreaming();
                session.send("data: " + BUNDLE + "\n\n");
              })) {
        transport = new StreamingTransport(optionsFor(server.url("/")), Duration.ofMillis(300));

        transport.connect(TIMEOUT);
        await().atMost(TIMEOUT).until(() -> !snapshot(bundles).isEmpty());

        await()
            .atMost(TIMEOUT)
            .untilAsserted(() -> assertThat(server.connectionCount()).isGreaterThan(1));
      }
    }

    @Test
    void is_reconnected_with_a_fresh_session_id() throws Exception {
      BlockingQueue<String> bodies = new LinkedBlockingQueue<>();
      try (TestHttpServer server =
          start(
              session -> {
                bodies.add(session.bodyAsString());
                session.respondStreaming();
                session.send("data: " + BUNDLE + "\n\n");
              })) {
        transport = new StreamingTransport(optionsFor(server.url("/")), Duration.ofMillis(300));
        transport.connect(TIMEOUT);

        String first = bodies.poll(5, TimeUnit.SECONDS);
        String second = bodies.poll(10, TimeUnit.SECONDS);
        assertThat(first).isNotNull();
        assertThat(second).isNotNull();
        assertThat(sessionIdOf(second)).isNotEqualTo(sessionIdOf(first));
      }
    }

    @Test
    void is_allowed_to_miss_a_keepalive_or_two_before_that() {
      Duration readTimeout =
          new StreamingTransport(optionsFor("https://api.test/")).readTimeout();

      // Zero would mean waiting forever, which is how a half-open connection goes unnoticed.
      assertThat(readTimeout).isPositive();
      assertThat(readTimeout).isGreaterThan(SERVER_KEEPALIVE.multipliedBy(2));
    }
  }

  @Nested
  @DisplayName("heartbeat")
  class Heartbeat {

    private static final Duration READ_TIMEOUT = Duration.ofSeconds(45);
    private static final Duration FAST_HEARTBEAT = Duration.ofMillis(50);

    private TestHttpServer heartbeatServer(BlockingQueue<String> sseBodies, BlockingQueue<String> heartbeats) {
      return start(
          session -> {
            if (session.path().equals("/server/heartbeat/v1")) {
              heartbeats.add(session.bodyAsString());
              session.respond(204, "Content-Length: 0", "Connection: close");
              session.close();
              return;
            }
            sseBodies.add(session.bodyAsString());
            session.respondStreaming();
          });
    }

    @Test
    void sends_the_current_session_id_on_the_heartbeat_interval() throws Exception {
      BlockingQueue<String> sseBodies = new LinkedBlockingQueue<>();
      BlockingQueue<String> heartbeats = new LinkedBlockingQueue<>();
      try (TestHttpServer server = heartbeatServer(sseBodies, heartbeats)) {
        transport = new StreamingTransport(optionsFor(server.url("/")), READ_TIMEOUT, FAST_HEARTBEAT);
        transport.connect(TIMEOUT);

        String sse = sseBodies.poll(5, TimeUnit.SECONDS);
        String heartbeat = heartbeats.poll(5, TimeUnit.SECONDS);
        assertThat(sse).isNotNull();
        assertThat(heartbeat).isNotNull();
        assertThat(heartbeat).contains("\"serverSdkKey\":\"sdk-key\"");
        assertThat(sessionIdOf(heartbeat)).isEqualTo(sessionIdOf(sse));
      }
    }

    @Test
    void sends_the_sdk_user_agent_with_the_heartbeat() throws Exception {
      BlockingQueue<String> agents = new LinkedBlockingQueue<>();
      try (TestHttpServer server =
          start(
              session -> {
                if (session.path().equals("/server/heartbeat/v1")) {
                  agents.add(session.header("User-Agent"));
                  session.respond(204, "Content-Length: 0", "Connection: close");
                  session.close();
                  return;
                }
                session.respondStreaming();
              })) {
        transport = new StreamingTransport(optionsFor(server.url("/")), READ_TIMEOUT, FAST_HEARTBEAT);
        transport.connect(TIMEOUT);

        assertThat(agents.poll(5, TimeUnit.SECONDS)).isEqualTo("some-wrapper/1.2.3");
      }
    }

    @Test
    void close_stops_the_heartbeat() throws Exception {
      BlockingQueue<String> sseBodies = new LinkedBlockingQueue<>();
      BlockingQueue<String> heartbeats = new LinkedBlockingQueue<>();
      try (TestHttpServer server = heartbeatServer(sseBodies, heartbeats)) {
        transport = new StreamingTransport(optionsFor(server.url("/")), READ_TIMEOUT, FAST_HEARTBEAT);
        transport.connect(TIMEOUT);
        assertThat(heartbeats.poll(5, TimeUnit.SECONDS)).isNotNull();

        transport.close();
        heartbeats.clear();

        Thread.sleep(300);
        assertThat(heartbeats).isEmpty();
      }
    }

    @Test
    void beats_every_90_seconds() {
      Duration interval = new StreamingTransport(optionsFor("https://api.test/")).heartbeatInterval();

      assertThat(interval).isEqualTo(Duration.ofSeconds(90));
    }
  }

  abstract class TransportRetryingOnAManualSleeper {

    final ManualSleeper sleeper = new ManualSleeper();
    final LogCapture logs = new LogCapture(StreamingTransportTest.class);

    double randomFraction = RANDOM_FRACTION_OF_THE_SHORTEST_WAIT;

    @BeforeEach
    void captureLogs() {
      logs.start();
    }

    @AfterEach
    void stopCapturingLogs() {
      logs.stop();
    }

    StreamingTransport transportFor(TestHttpServer server) {
      return transportFor(server.url("/"));
    }

    StreamingTransport transportFor(String baseUrl) {
      StreamingTransport created =
          new StreamingTransport(
              optionsFor(baseUrl).withSleeperAndRandomFractions(sleeper, () -> randomFraction));
      transport = created;
      return created;
    }
  }

  @Nested
  @DisplayName("after a rejected connection")
  class AfterARejectedConnection extends TransportRetryingOnAManualSleeper {

    private void connectExpectingARejection(StreamingTransport streaming) {
      assertThatExceptionOfType(ConfigDirectorConnectionException.class)
          .isThrownBy(() -> streaming.connect(TIMEOUT));
    }

    @Test
    void throws_the_rejection_from_connect_without_waiting_for_its_timeout() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(answerWithStatus(401)))) {
        StreamingTransport streaming = transportFor(server);

        assertTimeoutPreemptively(
            TIMEOUT,
            () ->
                assertThatExceptionOfType(ConfigDirectorConnectionException.class)
                    .isThrownBy(() -> streaming.connect(Duration.ofHours(1))));
      }
    }

    @Test
    void connects_on_the_retry_once_the_rejection_wait_has_passed() {
      try (TestHttpServer server =
          serverAnsweringInOrder(
              List.of(answerWithStatus(401), StreamingTransportTest::openTheStream))) {
        StreamingTransport streaming = transportFor(server);
        connectExpectingARejection(streaming);

        sleeper.letTheNextWaitElapse();

        await().atMost(TIMEOUT).until(() -> !snapshot(bundles).isEmpty());
        assertThat(streaming.isConnected()).isTrue();
      }
    }

    @Test
    void sends_no_retry_until_the_rejection_wait_has_passed() {
      try (TestHttpServer server =
          serverAnsweringInOrder(
              List.of(answerWithStatus(401), StreamingTransportTest::openTheStream))) {
        StreamingTransport streaming = transportFor(server);

        connectExpectingARejection(streaming);

        await()
            .during(Duration.ofMillis(300))
            .atMost(TIMEOUT)
            .until(() -> server.connectionCount() == 1);
      }
    }

    @Test
    void waits_the_shortest_wait_of_the_first_step() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(answerWithStatus(401)))) {
        StreamingTransport streaming = transportFor(server);

        connectExpectingARejection(streaming);

        sleeper.awaitRequestedWaits(1);
        assertThat(sleeper.requestedWaits()).containsExactly(Duration.ofSeconds(30));
      }
    }

    @Test
    void waits_the_longest_wait_of_the_first_step_when_the_spread_lands_there() {
      randomFraction = RANDOM_FRACTION_OF_THE_LONGEST_WAIT;
      try (TestHttpServer server = serverAnsweringInOrder(List.of(answerWithStatus(401)))) {
        StreamingTransport streaming = transportFor(server);

        connectExpectingARejection(streaming);

        sleeper.awaitRequestedWaits(1);
        assertThat(sleeper.requestedWaits()).containsExactly(Duration.ofMillis(59_999));
      }
    }

    @Test
    void waits_the_second_step_after_a_second_rejection_in_a_row() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(answerWithStatus(401)))) {
        StreamingTransport streaming = transportFor(server);
        connectExpectingARejection(streaming);

        sleeper.letTheNextWaitElapse();

        sleeper.awaitRequestedWaits(2);
        assertThat(sleeper.requestedWaits())
            .containsExactly(Duration.ofSeconds(30), Duration.ofMinutes(1));
      }
    }

    @Test
    void names_the_status_and_the_next_wait_in_the_error() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(answerWithStatus(401)))) {
        StreamingTransport streaming = transportFor(server);

        assertThatExceptionOfType(ConfigDirectorConnectionException.class)
            .isThrownBy(() -> streaming.connect(TIMEOUT))
            .withMessage("Connection failed with status: 401. The client will try again in 30 seconds.")
            .satisfies(error -> assertThat(error.status()).isEqualTo(401));
      }
    }

    @Test
    void logs_one_error_for_a_run_of_rejections() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(answerWithStatus(401)))) {
        StreamingTransport streaming = transportFor(server);
        connectExpectingARejection(streaming);

        sleeper.letTheNextWaitElapse();

        sleeper.awaitRequestedWaits(2);
        assertThat(logs.errors())
            .containsExactly(
                "[StreamingTransport] Connection failed with status: 401. The client will try again"
                    + " in 30 seconds.");
      }
    }

    @Test
    void logs_one_warning_naming_the_status_and_the_next_wait_for_a_later_rejection_of_the_run() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(answerWithStatus(401)))) {
        StreamingTransport streaming = transportFor(server);
        connectExpectingARejection(streaming);

        sleeper.letTheNextWaitElapse();

        sleeper.awaitRequestedWaits(2);
        assertThat(logs.warnings())
            .containsExactly(
                "[StreamingTransport] Connection failed with status: 401 again. The client will try"
                    + " again in 1 minute.");
      }
    }

    @Test
    void logs_an_error_again_for_a_rejection_that_follows_a_connection() {
      try (TestHttpServer server =
          serverAnsweringInOrder(
              List.of(
                  answerWithStatus(401),
                  StreamingTransportTest::openTheStreamThenEndIt,
                  answerWithStatus(401)))) {
        StreamingTransport streaming = transportFor(server);
        connectExpectingARejection(streaming);

        sleeper.letTheNextWaitElapse();
        sleeper.letTheNextWaitElapse();

        sleeper.awaitRequestedWaits(3);
        assertThat(logs.errors())
            .containsExactly(
                "[StreamingTransport] Connection failed with status: 401. The client will try again"
                    + " in 30 seconds.",
                "[StreamingTransport] Connection failed with status: 401. The client will try again"
                    + " in 30 seconds.");
      }
    }

    @Test
    void starts_at_the_first_step_again_for_a_rejection_that_follows_a_connection() {
      try (TestHttpServer server =
          serverAnsweringInOrder(
              List.of(
                  answerWithStatus(401),
                  StreamingTransportTest::openTheStreamThenEndIt,
                  answerWithStatus(401)))) {
        StreamingTransport streaming = transportFor(server);
        connectExpectingARejection(streaming);

        sleeper.letTheNextWaitElapse();
        sleeper.letTheNextWaitElapse();

        sleeper.awaitRequestedWaits(3);
        assertThat(sleeper.requestedWaits())
            .containsExactly(Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(30));
      }
    }

    @Test
    void sends_a_request_at_once_when_connect_is_called_during_the_wait() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(answerWithStatus(401)))) {
        StreamingTransport streaming = transportFor(server);
        connectExpectingARejection(streaming);

        connectExpectingARejection(streaming);

        assertThat(server.connectionCount()).isEqualTo(2);
      }
    }

    @Test
    void reports_in_full_a_rejected_connect_that_was_called_during_the_wait() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(answerWithStatus(401)))) {
        StreamingTransport streaming = transportFor(server);
        connectExpectingARejection(streaming);

        assertThatExceptionOfType(ConfigDirectorConnectionException.class)
            .isThrownBy(() -> streaming.connect(TIMEOUT))
            .withMessage("Connection failed with status: 401. The client will try again in 1 minute.");
      }
    }

    @Test
    void counts_a_rejected_connect_called_during_the_wait_as_the_next_rejection_of_the_run() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(answerWithStatus(401)))) {
        StreamingTransport streaming = transportFor(server);
        connectExpectingARejection(streaming);

        connectExpectingARejection(streaming);

        sleeper.awaitRequestedWaits(2);
        assertThat(sleeper.requestedWaits())
            .containsExactly(Duration.ofSeconds(30), Duration.ofMinutes(1));
      }
    }

    @Test
    void sends_no_further_request_once_it_is_closed_during_the_wait() {
      try (TestHttpServer server =
          serverAnsweringInOrder(
              List.of(answerWithStatus(401), StreamingTransportTest::openTheStream))) {
        StreamingTransport streaming = transportFor(server);
        connectExpectingARejection(streaming);
        sleeper.awaitRequestedWaits(1);

        streaming.close();
        sleeper.letTheNextWaitElapse();

        await()
            .during(Duration.ofMillis(300))
            .atMost(TIMEOUT)
            .until(() -> server.connectionCount() == 1);
      }
    }

    @Test
    void logs_in_full_a_rejected_connect_whose_answer_arrives_after_the_connect_timeout()
        throws Exception {
      try (TestHttpServer.Queued server = TestHttpServer.startQueued()) {
        StreamingTransport streaming =
            new StreamingTransport(
                optionsFor(server.url("/"))
                    .withSleeperAndRandomFractions(sleeper, () -> randomFraction));
        transport = streaming;
        streaming.connect(Duration.ofMillis(300));

        TestHttpServer.Session session = server.next();
        session.respond(401, "Content-Length: 0", "Connection: close");
        session.close();

        sleeper.awaitRequestedWaits(1);
        assertThat(logs.errors())
            .containsExactly(
                "[StreamingTransport] Connection failed with status: 401. The client will try again"
                    + " in 30 seconds.");
      }
    }
  }

  @Nested
  @DisplayName("after a failure that is not a rejection")
  class AfterAnotherFailure extends TransportRetryingOnAManualSleeper {

    @Test
    void waits_the_shortest_wait_of_the_first_step_after_a_network_failure() throws IOException {
      String unreachableUrl;
      try (TestHttpServer closed = TestHttpServer.start(TestHttpServer.Session::close)) {
        unreachableUrl = closed.url("/");
      }
      transportFor(unreachableUrl).connect(Duration.ofMillis(300));

      sleeper.awaitRequestedWaits(1);

      assertThat(sleeper.requestedWaits()).containsExactly(Duration.ofSeconds(1));
    }

    @Test
    void waits_the_shortest_wait_of_the_first_step_after_a_503() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(answerWithStatus(503)))) {
        transportFor(server).connect(Duration.ofMillis(300));

        sleeper.awaitRequestedWaits(1);
        assertThat(sleeper.requestedWaits()).containsExactly(Duration.ofSeconds(1));
      }
    }

    @Test
    void waits_the_longest_wait_of_the_first_step_after_a_503_when_the_spread_lands_there() {
      randomFraction = RANDOM_FRACTION_OF_THE_LONGEST_WAIT;
      try (TestHttpServer server = serverAnsweringInOrder(List.of(answerWithStatus(503)))) {
        transportFor(server).connect(Duration.ofMillis(300));

        sleeper.awaitRequestedWaits(1);
        assertThat(sleeper.requestedWaits()).containsExactly(Duration.ofMillis(1_999));
      }
    }

    @Test
    void waits_the_second_step_after_a_second_failure_in_a_row() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(answerWithStatus(503)))) {
        transportFor(server).connect(Duration.ofMillis(300));

        sleeper.letTheNextWaitElapse();

        sleeper.awaitRequestedWaits(2);
        assertThat(sleeper.requestedWaits())
            .containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2));
      }
    }

    @Test
    void waits_the_reconnect_schedule_after_a_429() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(answerWithStatus(429)))) {
        transportFor(server).connect(Duration.ofMillis(300));

        sleeper.awaitRequestedWaits(1);
        assertThat(sleeper.requestedWaits()).containsExactly(Duration.ofSeconds(1));
      }
    }

    @Test
    void logs_no_error_after_a_503() {
      try (TestHttpServer server = serverAnsweringInOrder(List.of(answerWithStatus(503)))) {
        transportFor(server).connect(Duration.ofMillis(300));

        sleeper.awaitRequestedWaits(1);
        assertThat(logs.errors()).isEmpty();
      }
    }

    @Test
    void leaves_two_rejections_with_a_503_between_them_two_rejections_in_a_row() {
      try (TestHttpServer server =
          serverAnsweringInOrder(
              List.of(answerWithStatus(401), answerWithStatus(503), answerWithStatus(401)))) {
        StreamingTransport streaming = transportFor(server);
        assertThatExceptionOfType(ConfigDirectorConnectionException.class)
            .isThrownBy(() -> streaming.connect(TIMEOUT));

        sleeper.letTheNextWaitElapse();
        sleeper.letTheNextWaitElapse();

        sleeper.awaitRequestedWaits(3);
        assertThat(sleeper.requestedWaits())
            .containsExactly(Duration.ofSeconds(30), Duration.ofSeconds(2), Duration.ofMinutes(1));
      }
    }
  }
}
