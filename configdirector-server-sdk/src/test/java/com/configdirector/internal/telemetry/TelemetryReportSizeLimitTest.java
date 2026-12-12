package com.configdirector.internal.telemetry;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.configdirector.ConfigEvaluation;
import com.configdirector.ConfigType;
import com.configdirector.Context;
import com.configdirector.EvaluationReason;
import com.configdirector.TrackOptions;
import com.configdirector.internal.SdkIdentity;
import com.configdirector.internal.transport.HttpClient;
import com.configdirector.testing.TestHttpServer;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class TelemetryReportSizeLimitTest {

  private static final AtomicInteger LOGGERS = new AtomicInteger();
  private static final Duration NEVER = Duration.ofMinutes(10);
  private static final Instant START = Instant.parse("2026-12-11T10:00:00Z");
  private static final Instant END = Instant.parse("2026-12-11T10:00:30Z");

  private static final InvalidContextEntry INVALID_CONTEXT_SUBMISSION =
      new InvalidContextEntry(START, END, 3, "invalid-context-kind", "Tenant");
  private static final TrackedEventEntry TRACKED_EVENT =
      new TrackedEventEntry("checkout-completed", null, null, null, null, START);

  private final List<String> bodies = Collections.synchronizedList(new ArrayList<>());
  private final List<Integer> bodyByteCounts = Collections.synchronizedList(new ArrayList<>());
  private final HttpClient http = new HttpClient();
  private final ch.qos.logback.classic.Logger logger =
      (ch.qos.logback.classic.Logger)
          LoggerFactory.getLogger("telemetry-report-size-limit-" + LOGGERS.incrementAndGet());
  private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

  private TestHttpServer server;

  @BeforeEach
  void attachAppender() {
    appender.start();
    logger.addAppender(appender);
  }

  @BeforeEach
  void startServer() throws IOException {
    server =
        TestHttpServer.start(
            session -> {
              String body = session.bodyAsString();
              bodies.add(body);
              bodyByteCounts.add(body.getBytes(StandardCharsets.UTF_8).length);
              session.respond(200, "Content-Length: 0", "Connection: close");
              session.close();
            });
  }

  @AfterEach
  void tearDown() {
    server.close();
    http.close();
    logger.detachAppender(appender);
  }

  private HttpEventReporter reporterWithMetaContext(Map<String, String> metaContext) {
    return new HttpEventReporter(
        "sdk-key",
        server.url("/"),
        new SdkIdentity("telemetry-tests", "1.2.3"),
        metaContext,
        logger,
        http);
  }

  private HttpEventReporter reporterWithAppName(String appName) {
    return reporterWithMetaContext(
        Map.of("sdkName", "telemetry-tests", "sdkVersion", "1.2.3", "appName", appName));
  }

  private int bodyByteCountWithoutAnAppName(EventReport report) {
    reporterWithAppName("").report(report);
    return lastBodyByteCount();
  }

  private HttpEventReporter reporterPaddingTo(int bodyByteCount, EventReport report) {
    int padding = bodyByteCount - bodyByteCountWithoutAnAppName(report);
    bodies.clear();
    bodyByteCounts.clear();
    return reporterWithAppName("a".repeat(padding));
  }

  private int lastBodyByteCount() {
    synchronized (bodyByteCounts) {
      return bodyByteCounts.get(bodyByteCounts.size() - 1);
    }
  }

  private JsonObject sentPayload() {
    synchronized (bodies) {
      return JsonParser.parseString(bodies.get(bodies.size() - 1)).getAsJsonObject();
    }
  }

  private List<String> warnings() {
    return appender.list.stream()
        .filter(event -> event.getLevel() == Level.WARN)
        .map(ILoggingEvent::getFormattedMessage)
        .toList();
  }

  private static String warningOf(int evaluationsLeftOut, int capturedContextsLeftOut) {
    return "[EventReporter] The telemetry report reached the telemetry report size limit of "
        + "10485760 bytes. "
        + evaluationsLeftOut
        + " evaluations and "
        + capturedContextsLeftOut
        + " captured contexts were not reported.";
  }

  private static AggregatedEvent evaluationOf(String key, int count) {
    return new AggregatedEvent(
        START,
        END,
        count,
        EvaluatedConfigEvent.of(
            new ConfigEvaluation(
                key, "い".repeat(500), false, EvaluationReason.FOUND_MATCH, null, null),
            "あ".repeat(500),
            ConfigType.STRING,
            null,
            null,
            null,
            null));
  }

  private static String keyOf(int index) {
    return String.format(Locale.ROOT, "config-%04d", index);
  }

  private static List<AggregatedEvent> distinctEvaluations(int count) {
    return IntStream.range(0, count).mapToObj(index -> evaluationOf(keyOf(index), 1)).toList();
  }

  private static Context contextOf(String identifier) {
    return Context.builder().id(identifier).trait("plan", "pro").build();
  }

  private static EventReport reportOf(
      List<AggregatedEvent> evaluations,
      List<Context> contexts,
      int droppedEvaluations,
      int droppedContexts) {
    return new EventReport(
        evaluations,
        droppedEvaluations,
        contexts,
        droppedContexts,
        List.of(INVALID_CONTEXT_SUBMISSION),
        List.of(TRACKED_EVENT));
  }

  private static EventReport reportOf(List<AggregatedEvent> evaluations, List<Context> contexts) {
    return reportOf(evaluations, contexts, 7, 2);
  }

  private static List<AggregatedEvent> withOneMore(
      List<AggregatedEvent> evaluations, AggregatedEvent last) {
    return Stream.concat(evaluations.stream(), Stream.of(last)).toList();
  }

  private static JsonArray evaluationsSentIn(JsonObject payload) {
    return payload.getAsJsonObject("aggregatedEvents").getAsJsonArray("evaluatedConfig");
  }

  private static List<String> keysSentIn(JsonObject payload) {
    List<String> keys = new ArrayList<>();
    for (JsonElement entry : evaluationsSentIn(payload)) {
      keys.add(entry.getAsJsonObject().getAsJsonObject("event").get("key").getAsString());
    }
    return keys;
  }

  private static List<String> capturedContextIdentifiersSentIn(JsonObject payload) {
    List<String> identifiers = new ArrayList<>();
    for (JsonElement context :
        payload.getAsJsonObject("discreteEvents").getAsJsonArray("capturedContexts")) {
      identifiers.add(context.getAsJsonObject().get("id").getAsString());
    }
    return identifiers;
  }

  private static JsonObject droppedEventsOf(int evaluations, int capturedContexts) {
    JsonObject dropped = new JsonObject();
    dropped.addProperty("evaluatedConfig", evaluations);
    dropped.addProperty("capturedContexts", capturedContexts);
    return dropped;
  }

  @Nested
  @DisplayName("a report under the limit")
  class UnderTheLimit {

    @Test
    void is_sent_byte_for_byte_as_before() {
      EvaluatedConfigEvent evaluated =
          EvaluatedConfigEvent.of(
              new ConfigEvaluation(
                  "my-config", "hello", false, EvaluationReason.FOUND_MATCH, null, null),
              "default",
              ConfigType.STRING,
              "user-a",
              "user",
              null,
              null);
      EventReport report =
          new EventReport(
              List.of(
                  new AggregatedEvent(START, END, 2, evaluated),
                  new AggregatedEvent(START, END, 1, evaluated)),
              7,
              List.of(
                  Context.builder().id("user-a").name("Zoë").trait("plan", "pro").build(),
                  Context.builder().id("user-b").build()),
              2,
              List.of(INVALID_CONTEXT_SUBMISSION),
              List.of(
                  new TrackedEventEntry(
                      "checkout-completed", "user", "user-a", 49.9, Map.of("plan", "pro"), START),
                  new TrackedEventEntry("checkout-started", null, null, null, null, END)));

      reporterWithMetaContext(Map.of("sdkName", "telemetry-tests")).report(report);

      assertThat(bodies)
          .containsExactly(
              """
              {"serverSdkKey":"sdk-key","metaContext":{"sdkName":"telemetry-tests"},\
              "discreteEvents":{"capturedContexts":[\
              {"id":"user-a","kind":"user","name":"Zoë","traits":{"plan":"pro"}},\
              {"id":"user-b","kind":"user"}],\
              "trackedEvents":[\
              {"name":"checkout-completed","contextKind":"user","contextIdentifier":"user-a",\
              "value":49.9,"details":{"plan":"pro"},"happenedAt":"2026-12-11T10:00:00.000Z"},\
              {"name":"checkout-started","happenedAt":"2026-12-11T10:00:30.000Z"}]},\
              "aggregatedEvents":{"evaluatedConfig":[\
              {"startTime":"2026-12-11T10:00:00.000Z","endTime":"2026-12-11T10:00:30.000Z",\
              "count":2,"event":{"contextId":"user-a","contextKind":"user","key":"my-config",\
              "type":"string","defaultValue":{"value":"default"},"requestedType":"String",\
              "evaluatedValue":{"value":"hello"},"usedDefault":false,\
              "evaluationReason":"found-match"}},\
              {"startTime":"2026-12-11T10:00:00.000Z","endTime":"2026-12-11T10:00:30.000Z",\
              "count":1,"event":{"contextId":"user-a","contextKind":"user","key":"my-config",\
              "type":"string","defaultValue":{"value":"default"},"requestedType":"String",\
              "evaluatedValue":{"value":"hello"},"usedDefault":false,\
              "evaluationReason":"found-match"}}],\
              "invalidContext":[\
              {"startTime":"2026-12-11T10:00:00.000Z","endTime":"2026-12-11T10:00:30.000Z",\
              "count":3,"event":{"reason":"invalid-context-kind","kindSample":"Tenant"}}]},\
              "droppedEvents":{"evaluatedConfig":7,"capturedContexts":2}}""");
      assertThat(warnings()).isEmpty();
    }
  }

  @Nested
  @DisplayName("a report at the limit")
  class AtTheLimit {

    @Test
    void of_exactly_10_485_760_bytes_is_sent_whole_without_a_warning() {
      EventReport report =
          reportOf(distinctEvaluations(2_800), List.of(contextOf("user-a"), contextOf("user-b")));
      HttpEventReporter reporter = reporterPaddingTo(10_485_760, report);

      reporter.report(report);

      assertThat(bodyByteCounts).containsExactly(10_485_760);
      JsonObject payload = sentPayload();
      assertThat(evaluationsSentIn(payload)).hasSize(2_800);
      assertThat(capturedContextIdentifiersSentIn(payload)).containsExactly("user-a", "user-b");
      assertThat(payload.getAsJsonObject("droppedEvents")).isEqualTo(droppedEventsOf(7, 2));
      assertThat(warnings()).isEmpty();
    }

    @Test
    void one_byte_over_leaves_the_last_captured_context_out_and_counts_it() {
      EventReport report =
          reportOf(distinctEvaluations(2_800), List.of(contextOf("user-a"), contextOf("user-b")));
      HttpEventReporter reporter = reporterPaddingTo(10_485_761, report);

      reporter.report(report);

      assertThat(lastBodyByteCount()).isLessThanOrEqualTo(10_485_760);
      assertThat(bodyByteCounts).hasSize(1);
      JsonObject payload = sentPayload();
      assertThat(evaluationsSentIn(payload)).hasSize(2_800);
      assertThat(capturedContextIdentifiersSentIn(payload)).containsExactly("user-a");
      assertThat(payload.getAsJsonObject("droppedEvents")).isEqualTo(droppedEventsOf(7, 3));
      assertThat(warnings()).containsExactly(warningOf(0, 1));
    }

    @Test
    void fits_one_more_evaluation_when_it_is_exactly_the_room_left_and_leaves_the_context_out() {
      List<AggregatedEvent> evaluations =
          withOneMore(distinctEvaluations(2_800), evaluationOf("config-last", 1));
      HttpEventReporter reporter = reporterPaddingTo(10_485_760, reportOf(evaluations, List.of()));

      reporter.report(reportOf(evaluations, List.of(contextOf("user-a"))));

      assertThat(bodyByteCounts).containsExactly(10_485_760);
      JsonObject payload = sentPayload();
      List<String> keys = keysSentIn(payload);
      assertThat(keys).hasSize(2_801);
      assertThat(keys.get(2_800)).isEqualTo("config-last");
      assertThat(capturedContextIdentifiersSentIn(payload)).isEmpty();
      assertThat(payload.getAsJsonObject("droppedEvents")).isEqualTo(droppedEventsOf(7, 3));
      assertThat(warnings()).containsExactly(warningOf(0, 1));
    }

    @Test
    void leaves_the_last_evaluation_out_when_a_digit_more_in_the_dropped_contexts_count_passes_the_limit() {
      List<AggregatedEvent> evaluations = distinctEvaluations(2_800);
      HttpEventReporter reporter =
          reporterPaddingTo(10_485_760, reportOf(evaluations, List.of(), 7, 9));

      reporter.report(reportOf(evaluations, List.of(contextOf("user-a")), 7, 9));

      assertThat(lastBodyByteCount()).isLessThanOrEqualTo(10_485_760);
      JsonObject payload = sentPayload();
      List<String> keys = keysSentIn(payload);
      assertThat(keys).hasSize(2_799);
      assertThat(keys.get(2_798)).isEqualTo("config-2798");
      assertThat(capturedContextIdentifiersSentIn(payload)).isEmpty();
      assertThat(payload.getAsJsonObject("droppedEvents")).isEqualTo(droppedEventsOf(8, 10));
      assertThat(warnings()).containsExactly(warningOf(1, 1));
    }

    @Test
    void leaves_a_second_evaluation_out_when_a_digit_more_in_the_dropped_evaluations_count_passes_the_limit() {
      List<AggregatedEvent> evaluations = distinctEvaluations(2_800);
      HttpEventReporter reporter =
          reporterPaddingTo(10_485_761, reportOf(evaluations, List.of(), 10, 2));

      reporter.report(
          reportOf(withOneMore(evaluations, evaluationOf("config-last", 10)), List.of(), 0, 2));

      assertThat(lastBodyByteCount()).isLessThanOrEqualTo(10_485_760);
      JsonObject payload = sentPayload();
      List<String> keys = keysSentIn(payload);
      assertThat(keys).hasSize(2_799);
      assertThat(keys.get(2_798)).isEqualTo("config-2798");
      assertThat(payload.getAsJsonObject("droppedEvents")).isEqualTo(droppedEventsOf(11, 2));
      assertThat(warnings()).containsExactly(warningOf(11, 0));
    }

    @Test
    void leaves_the_first_context_out_when_a_digit_more_in_the_dropped_contexts_count_passes_the_limit() {
      List<AggregatedEvent> evaluations = distinctEvaluations(2_800);
      HttpEventReporter reporter =
          reporterPaddingTo(10_485_760, reportOf(evaluations, List.of(contextOf("user-a")), 7, 9));

      reporter.report(
          reportOf(evaluations, List.of(contextOf("user-a"), contextOf("user-b")), 7, 9));

      assertThat(lastBodyByteCount()).isLessThanOrEqualTo(10_485_760);
      JsonObject payload = sentPayload();
      assertThat(evaluationsSentIn(payload)).hasSize(2_800);
      assertThat(capturedContextIdentifiersSentIn(payload)).isEmpty();
      assertThat(payload.getAsJsonObject("droppedEvents")).isEqualTo(droppedEventsOf(7, 11));
      assertThat(warnings()).containsExactly(warningOf(0, 2));
    }
  }

  @Nested
  @DisplayName("a report over the limit")
  class OverTheLimit {

    @Test
    void keeps_the_tracked_events_the_invalid_context_submissions_and_the_first_evaluations_drops_every_captured_context_and_counts_an_aggregated_entry_by_the_evaluations_it_stands_for() {
      List<AggregatedEvent> evaluations =
          IntStream.range(0, 3_800)
              .mapToObj(index -> evaluationOf(keyOf(index), 1_000 + index))
              .toList();
      HttpEventReporter reporter =
          reporterPaddingTo(
              10_485_760, reportOf(evaluations.subList(0, 2_800), List.of(), 4_299_507, 4));

      reporter.report(reportOf(evaluations, List.of(contextOf("user-a"), contextOf("user-b"))));

      assertThat(bodyByteCounts).containsExactly(10_485_760);
      JsonObject payload = sentPayload();
      assertThat(keysSentIn(payload))
          .isEqualTo(
              IntStream.range(0, 2_800).mapToObj(TelemetryReportSizeLimitTest::keyOf).toList());
      List<Integer> countsSent = new ArrayList<>();
      evaluationsSentIn(payload)
          .forEach(entry -> countsSent.add(entry.getAsJsonObject().get("count").getAsInt()));
      assertThat(countsSent).isEqualTo(IntStream.range(1_000, 3_800).boxed().toList());
      assertThat(payload.getAsJsonObject("discreteEvents").getAsJsonArray("trackedEvents"))
          .isEqualTo(
              JsonParser.parseString(
                  """
                  [{"name":"checkout-completed","happenedAt":"2026-12-11T10:00:00.000Z"}]"""));
      assertThat(capturedContextIdentifiersSentIn(payload)).isEmpty();
      assertThat(payload.getAsJsonObject("aggregatedEvents").getAsJsonArray("invalidContext"))
          .isEqualTo(
              JsonParser.parseString(
                  """
                  [{"startTime":"2026-12-11T10:00:00.000Z","endTime":"2026-12-11T10:00:30.000Z",
                  "count":3,"event":{"reason":"invalid-context-kind","kindSample":"Tenant"}}]"""));
      assertThat(payload.getAsJsonObject("droppedEvents"))
          .isEqualTo(droppedEventsOf(4_299_507, 4));
      assertThat(payload.get("serverSdkKey").getAsString()).isEqualTo("sdk-key");
      assertThat(warnings()).containsExactly(warningOf(4_299_500, 2));
    }
  }

  @Nested
  @DisplayName("full queues at the largest event queue limit")
  class FullQueues {

    private static final String LARGEST_VALUE = "あ".repeat(500);
    private static final Map<String, Object> LARGEST_TRAITS =
        Map.of("note", "t".repeat(65_536 - "{\"note\":\"\"}".length()));
    private static final Map<String, Object> LARGEST_DETAILS =
        Map.of("note", "d".repeat(1_024 - "{\"note\":\"\"}".length()));

    private ScheduledTelemetryCollector collector;

    @BeforeEach
    void startCollector() {
      collector =
          new ScheduledTelemetryCollector(
              new TelemetryCollectorOptions(
                  "sdk-key",
                  server.url("/"),
                  new SdkIdentity("telemetry-tests", "1.2.3"),
                  Map.of("sdkName", "telemetry-tests", "sdkVersion", "1.2.3"),
                  logger,
                  http,
                  100_000,
                  NEVER,
                  NEVER));
    }

    @AfterEach
    void closeCollector() {
      collector.close();
    }

    private void recordTheLargestEvaluation(String key, Context context) {
      collector.recordEvaluation(
          new ConfigEvaluation(
              key, LARGEST_VALUE, false, EvaluationReason.FOUND_MATCH, null, context),
          LARGEST_VALUE,
          ConfigType.STRING,
          null,
          null);
    }

    private Context largestContextOf(int index) {
      return Context.builder()
          .id(String.format(Locale.ROOT, "%0256d", index))
          .name("n".repeat(256))
          .traits(LARGEST_TRAITS)
          .build();
    }

    private int evaluationsReportedIn(JsonObject payload) {
      int sum = 0;
      for (JsonElement entry : evaluationsSentIn(payload)) {
        sum += entry.getAsJsonObject().get("count").getAsInt();
      }
      return sum;
    }

    @Test
    void sends_at_most_10_485_760_bytes_keeping_every_tracked_event_and_counting_what_was_left_out() {
      for (int index = 0; index < 1_000; index++) {
        collector.recordTrackedEvent(
            TrackedEventAdmission.of(
                "checkout-" + index,
                null,
                TrackOptions.builder().details(LARGEST_DETAILS).build(),
                START));
      }
      for (int index = 0; index < 30_000; index++) {
        recordTheLargestEvaluation("config-" + index, largestContextOf(index));
      }
      for (int index = 30_000; index < 70_000; index++) {
        recordTheLargestEvaluation("config-" + index, null);
      }

      collector.flush();

      assertThat(bodyByteCounts).hasSize(1);
      assertThat(lastBodyByteCount()).isGreaterThan(10_000_000).isLessThanOrEqualTo(10_485_760);
      JsonObject payload = sentPayload();
      JsonArray trackedEvents =
          payload.getAsJsonObject("discreteEvents").getAsJsonArray("trackedEvents");
      assertThat(trackedEvents).hasSize(1_000);
      JsonObject largestDetails = new JsonObject();
      largestDetails.addProperty("note", "d".repeat(1_013));
      assertThat(trackedEvents.get(999).getAsJsonObject().getAsJsonObject("details"))
          .isEqualTo(largestDetails);
      assertThat(capturedContextIdentifiersSentIn(payload)).isEmpty();
      List<String> keys = keysSentIn(payload);
      assertThat(keys).isNotEmpty();
      assertThat(keys)
          .isEqualTo(IntStream.range(0, keys.size()).mapToObj(index -> "config-" + index).toList());
      assertThat(
              evaluationsSentIn(payload)
                  .get(0)
                  .getAsJsonObject()
                  .getAsJsonObject("event")
                  .getAsJsonObject("evaluatedValue")
                  .get("value")
                  .getAsString())
          .isEqualTo(LARGEST_VALUE);
      int evaluationsDropped =
          payload.getAsJsonObject("droppedEvents").get("evaluatedConfig").getAsInt();
      assertThat(evaluationsReportedIn(payload) + evaluationsDropped).isEqualTo(70_000);
      assertThat(payload.getAsJsonObject("droppedEvents").get("capturedContexts").getAsInt())
          .isEqualTo(30_000);
      assertThat(warnings()).containsExactly(warningOf(evaluationsDropped, 30_000));
    }

    @Test
    void leaves_an_aggregated_entry_out_whole_and_counts_the_evaluations_it_stood_for() {
      for (int index = 0; index < 3_500; index++) {
        recordTheLargestEvaluation("config-" + index, null);
      }
      for (int index = 0; index < 5; index++) {
        recordTheLargestEvaluation("config-1", null);
      }
      recordTheLargestEvaluation("config-last", null);
      recordTheLargestEvaluation("config-last", null);
      recordTheLargestEvaluation("config-a", Context.builder().id("user-a").build());

      collector.flush();

      assertThat(lastBodyByteCount()).isLessThanOrEqualTo(10_485_760);
      JsonObject payload = sentPayload();
      List<String> keys = keysSentIn(payload);
      assertThat(keys).doesNotContain("config-last", "config-a");
      JsonObject second = evaluationsSentIn(payload).get(1).getAsJsonObject();
      assertThat(second.getAsJsonObject("event").get("key").getAsString()).isEqualTo("config-1");
      assertThat(second.get("count").getAsInt()).isEqualTo(6);
      int evaluationsDropped =
          payload.getAsJsonObject("droppedEvents").get("evaluatedConfig").getAsInt();
      assertThat(evaluationsReportedIn(payload) + evaluationsDropped).isEqualTo(3_508);
      assertThat(payload.getAsJsonObject("droppedEvents").get("capturedContexts").getAsInt())
          .isEqualTo(1);
      assertThat(warnings()).containsExactly(warningOf(evaluationsDropped, 1));
    }
  }
}
