package com.configdirector.internal.telemetry;

import static org.assertj.core.api.Assertions.assertThat;

import com.configdirector.ConfigEvaluation;
import com.configdirector.ConfigType;
import com.configdirector.Context;
import com.configdirector.EvaluationReason;
import com.configdirector.internal.SdkIdentity;
import com.configdirector.internal.transport.HttpClient;
import com.configdirector.testing.LogCapture;
import com.configdirector.testing.TestHttpServer;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class HttpEventReporterTest {

  private static final Instant START = Instant.parse("2026-08-21T10:00:00Z");
  private static final Instant END = Instant.parse("2026-08-21T10:00:30Z");

  private final List<TestHttpServer.Session> requests = Collections.synchronizedList(new ArrayList<>());
  private final List<String> bodies = Collections.synchronizedList(new ArrayList<>());
  private final HttpClient http = new HttpClient();

  private TestHttpServer server;

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.close();
    }
    http.close();
  }

  private HttpEventReporter reporterAgainst(int status) {
    return reporterAgainst(status, "");
  }

  private HttpEventReporter reporterAgainst(int status, String body) {
    server =
        start(
            session -> {
              requests.add(session);
              bodies.add(session.bodyAsString());
              session.respond(status, "Content-Length: " + body.length(), "Connection: close");
              session.send(body);
              session.close();
            });
    return reporterFor(server.url("/"));
  }

  private HttpEventReporter reporterFor(String baseUrl) {
    return reporterFor(baseUrl, Map.of("sdkName", "some-wrapper", "sdkVersion", "1.2.3"));
  }

  private HttpEventReporter reporterFor(String baseUrl, Map<String, String> metaContext) {
    return new HttpEventReporter(
        "sdk-key",
        baseUrl,
        new SdkIdentity("some-wrapper", "1.2.3"),
        metaContext,
        LoggerFactory.getLogger(HttpEventReporterTest.class),
        http);
  }

  private static TestHttpServer start(Consumer<TestHttpServer.Session> handler) {
    try {
      return TestHttpServer.start(handler);
    } catch (IOException error) {
      throw new IllegalStateException(error);
    }
  }

  private static EvaluatedConfigEvent event(String key, Context context) {
    return EvaluatedConfigEvent.of(
        new ConfigEvaluation(key, "hello", false, EvaluationReason.FOUND_MATCH, "server-id", context),
        "fallback",
        ConfigType.STRING,
        context == null ? null : context.id(),
        context == null ? null : "user",
        null,
        null);
  }

  private static EventReport reportOf(EvaluatedConfigEvent... events) {
    return new EventReport(
        AggregatedEvent.aggregate(new EventQueue.Snapshot(START, END, List.of(events), 0)),
        0,
        List.of(),
        0,
        List.of(),
        List.of());
  }

  private JsonObject sentPayload() {
    synchronized (bodies) {
      return JsonParser.parseString(bodies.get(bodies.size() - 1)).getAsJsonObject();
    }
  }

  private static <T> List<T> snapshot(List<T> shared) {
    synchronized (shared) {
      return new ArrayList<>(shared);
    }
  }

  @Nested
  @DisplayName("the request")
  class Request {

    @Test
    void posts_to_the_telemetry_endpoint() {
      reporterAgainst(200).report(reportOf(event("a", null)));

      TestHttpServer.Session request = snapshot(requests).get(0);
      assertThat(request.method()).isEqualTo("POST");
      assertThat(request.path()).isEqualTo("/server/telemetry/v1");
    }

    @Test
    void keeps_every_segment_of_a_proxy_base_url() {
      server =
          start(
              session -> {
                requests.add(session);
                session.respond(200, "Content-Length: 0", "Connection: close");
                session.close();
              });

      reporterFor(server.url("/configdirector")).report(reportOf(event("a", null)));

      assertThat(snapshot(requests).get(0).path())
          .isEqualTo("/configdirector/server/telemetry/v1");
    }

    @Test
    void identifies_the_sdk_and_sends_json() {
      reporterAgainst(200).report(reportOf(event("a", null)));

      TestHttpServer.Session request = snapshot(requests).get(0);
      assertThat(request.header("User-Agent")).isEqualTo("some-wrapper/1.2.3");
      assertThat(request.header("Content-Type")).isEqualTo("application/json");
    }
  }

  @Nested
  @DisplayName("the payload")
  class Payload {

    @Test
    void carries_the_sdk_key_and_the_sdk_identity() {
      reporterAgainst(200).report(reportOf(event("a", null)));

      JsonObject payload = sentPayload();
      assertThat(payload.get("serverSdkKey").getAsString()).isEqualTo("sdk-key");
      JsonObject metaContext = payload.getAsJsonObject("metaContext");
      assertThat(metaContext.get("sdkName").getAsString()).isEqualTo("some-wrapper");
      assertThat(metaContext.get("sdkVersion").getAsString()).isEqualTo("1.2.3");
    }

    @Test
    void carries_the_application_in_the_same_meta_context_the_transport_sends() {
      server =
          start(
              session -> {
                bodies.add(session.bodyAsString());
                session.respond(200, "Content-Length: 0", "Connection: close");
                session.close();
              });
      Map<String, String> metaContext =
          Map.of(
              "sdkName", "some-wrapper",
              "sdkVersion", "1.2.3",
              "appName", "checkout",
              "appVersion", "4.5.6");

      reporterFor(server.url("/"), metaContext).report(reportOf(event("a", null)));

      JsonObject sent = sentPayload().getAsJsonObject("metaContext");
      assertThat(sent.get("appName").getAsString()).isEqualTo("checkout");
      assertThat(sent.get("appVersion").getAsString()).isEqualTo("4.5.6");
    }

    @Test
    void sends_no_application_fields_it_was_not_given() {
      reporterAgainst(200).report(reportOf(event("a", null)));

      assertThat(sentPayload().getAsJsonObject("metaContext").keySet())
          .containsExactlyInAnyOrder("sdkName", "sdkVersion");
    }

    @Test
    void sends_each_aggregated_evaluation_with_its_window_and_count() {
      reporterAgainst(200).report(reportOf(event("a", null), event("a", null)));

      JsonObject aggregated =
          sentPayload()
              .getAsJsonObject("aggregatedEvents")
              .getAsJsonArray("evaluatedConfig")
              .get(0)
              .getAsJsonObject();
      assertThat(aggregated.get("count").getAsInt()).isEqualTo(2);
      assertThat(aggregated.get("startTime").getAsString()).isEqualTo("2026-08-21T10:00:00.000Z");
      assertThat(aggregated.get("endTime").getAsString()).isEqualTo("2026-08-21T10:00:30.000Z");
      assertThat(aggregated.getAsJsonObject("event").get("key").getAsString()).isEqualTo("a");
    }

    @Test
    void sends_the_captured_contexts() {
      Context user =
          Context.builder().id("user-1").name("Ada").trait("plan", "pro").trait("seats", 3).build();
      EventReport report = new EventReport(List.of(), 0, List.of(user), 0, List.of(), List.of());

      reporterAgainst(200).report(report);

      JsonObject captured =
          sentPayload()
              .getAsJsonObject("discreteEvents")
              .getAsJsonArray("capturedContexts")
              .get(0)
              .getAsJsonObject();
      assertThat(captured.get("id").getAsString()).isEqualTo("user-1");
      assertThat(captured.get("name").getAsString()).isEqualTo("Ada");
      assertThat(captured.getAsJsonObject("traits").get("plan").getAsString()).isEqualTo("pro");
      assertThat(captured.getAsJsonObject("traits").get("seats").getAsInt()).isEqualTo(3);
    }

    @Test
    void omits_context_fields_that_were_not_supplied() {
      EventReport report =
          new EventReport(
              List.of(), 0, List.of(Context.builder().id("user-1").build()), 0, List.of(), List.of());

      reporterAgainst(200).report(report);

      JsonObject captured =
          sentPayload()
              .getAsJsonObject("discreteEvents")
              .getAsJsonArray("capturedContexts")
              .get(0)
              .getAsJsonObject();
      assertThat(captured.keySet()).containsExactly("id", "kind");
      assertThat(captured.get("kind").getAsString()).isEqualTo("user");
    }

    @Test
    void always_sends_both_dropped_counts() {
      reporterAgainst(200).report(reportOf(event("a", null)));

      JsonObject dropped = sentPayload().getAsJsonObject("droppedEvents");
      assertThat(dropped.get("evaluatedConfig").getAsInt()).isZero();
      assertThat(dropped.get("capturedContexts").getAsInt()).isZero();
    }

    @Test
    void reports_what_was_dropped() {
      reporterAgainst(200).report(new EventReport(List.of(), 7, List.of(), 3, List.of(), List.of()));

      JsonObject dropped = sentPayload().getAsJsonObject("droppedEvents");
      assertThat(dropped.get("evaluatedConfig").getAsInt()).isEqualTo(7);
      assertThat(dropped.get("capturedContexts").getAsInt()).isEqualTo(3);
    }
  }

  @Nested
  @DisplayName("an empty report")
  class Empty {

    @Test
    void is_not_worth_a_request() {
      HttpEventReporter reporter = reporterAgainst(200);

      TelemetryReportOutcome outcome =
          reporter.report(new EventReport(List.of(), 0, List.of(), 0, List.of(), List.of()));

      assertThat(outcome).isEqualTo(new TelemetryReportOutcome.NothingToReport());
      assertThat(server.connectionCount()).isZero();
    }

    @Test
    void a_report_holding_only_dropped_counts_is_still_sent() {
      reporterAgainst(200).report(new EventReport(List.of(), 5, List.of(), 0, List.of(), List.of()));

      assertThat(snapshot(bodies)).hasSize(1);
    }
  }

  @Nested
  @DisplayName("failures")
  class Failures {

    private final LogCapture logs = new LogCapture(HttpEventReporterTest.class);

    @BeforeEach
    void captureLogs() {
      logs.start();
    }

    @AfterEach
    void stopCapturingLogs() {
      logs.stop();
    }

    @Test
    void a_successful_status_is_accepted() {
      TelemetryReportOutcome outcome = reporterAgainst(200).report(reportOf(event("a", null)));

      assertThat(outcome).isEqualTo(new TelemetryReportOutcome.Accepted());
    }

    @Test
    void a_401_is_a_rejection_named_by_its_status() {
      TelemetryReportOutcome outcome = reporterAgainst(401).report(reportOf(event("a", null)));

      assertThat(outcome)
          .isEqualTo(new TelemetryReportOutcome.Rejected(401));
    }

    @Test
    void a_404_is_a_rejection_named_by_its_status() {
      TelemetryReportOutcome outcome = reporterAgainst(404).report(reportOf(event("a", null)));

      assertThat(outcome)
          .isEqualTo(new TelemetryReportOutcome.Rejected(404));
    }

    @Test
    void leaves_the_warning_about_a_rejected_report_to_the_collector() {
      HttpEventReporter reporter = reporterAgainst(401);

      reporter.report(reportOf(event("a", null)));

      assertThat(logs.warnings()).isEmpty();
    }

    @Test
    void keeps_sending_after_a_rejected_report() {
      HttpEventReporter reporter = reporterAgainst(401);
      reporter.report(reportOf(event("a", null)));

      reporter.report(reportOf(event("b", null)));

      assertThat(snapshot(bodies)).hasSize(2);
    }

    @Test
    void a_report_too_large_for_the_server_is_discarded_and_the_next_one_still_goes_out() {
      HttpEventReporter reporter = reporterAgainst(413);

      TelemetryReportOutcome outcome = reporter.report(reportOf(event("a", null)));
      reporter.report(reportOf(event("b", null)));

      assertThat(outcome).isEqualTo(new TelemetryReportOutcome.AnotherFailure());
      assertThat(snapshot(bodies)).hasSize(2);
    }

    @Test
    void logs_a_warning_for_a_report_too_large_for_the_server() {
      HttpEventReporter reporter = reporterAgainst(413);

      reporter.report(reportOf(event("a", null)));

      assertThat(logs.warnings())
          .containsExactly(
              "[EventReporter] The telemetry endpoint responded with status 413. The events in this"
                  + " report were discarded.");
    }

    @Test
    void a_rate_limit_is_another_failure() {
      TelemetryReportOutcome outcome = reporterAgainst(429).report(reportOf(event("a", null)));

      assertThat(outcome).isEqualTo(new TelemetryReportOutcome.AnotherFailure());
    }

    @Test
    void a_server_error_is_another_failure() {
      TelemetryReportOutcome outcome = reporterAgainst(503).report(reportOf(event("a", null)));

      assertThat(outcome).isEqualTo(new TelemetryReportOutcome.AnotherFailure());
    }

    @Test
    void a_connection_error_is_another_failure() {
      server = start(TestHttpServer.Session::close);

      TelemetryReportOutcome outcome =
          reporterFor(server.url("/")).report(reportOf(event("a", null)));

      assertThat(outcome).isEqualTo(new TelemetryReportOutcome.AnotherFailure());
    }

    @Test
    void an_unusable_url_ends_telemetry() {
      TelemetryReportOutcome outcome = reporterFor("not-a-url").report(reportOf(event("a", null)));

      assertThat(outcome).isEqualTo(new TelemetryReportOutcome.UrlUnusable());
    }

    @Test
    void gives_up_on_a_request_sooner_than_the_transport_does() {
      assertThat(HttpEventReporter.REQUEST_TIMEOUT).isLessThanOrEqualTo(Duration.ofSeconds(5));
    }
  }

  @Nested
  @DisplayName("the value the server reads back")
  class Values {

    @Test
    void a_json_document_is_reported_by_id_rather_than_inline() {
      EvaluatedConfigEvent json =
          EvaluatedConfigEvent.of(
                  new ConfigEvaluation(
                      "a", Map.of("on", true), false, EvaluationReason.FOUND_MATCH, null, null),
                  Map.of("on", false),
                  ConfigType.JSON,
                  null,
                  null,
                  null,
                  null)
              .compacted();

      reporterAgainst(200).report(reportOf(json));

      JsonObject reported =
          sentPayload()
              .getAsJsonObject("aggregatedEvents")
              .getAsJsonArray("evaluatedConfig")
              .get(0)
              .getAsJsonObject()
              .getAsJsonObject("event");
      assertThat(reported.getAsJsonObject("evaluatedValue").get("valueId").getAsString())
          .isEqualTo(ValueIds.generate("{\"on\":true}"));
      assertThat(reported.getAsJsonObject("defaultValue").has("value")).isFalse();
    }
  }
}
