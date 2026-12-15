package com.configdirector.internal.telemetry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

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
import com.configdirector.testing.LogCapture;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class ScheduledTelemetryCollectorTest {

  // Long enough that nothing flushes on its own unless a test asks for it.
  private static final Duration NEVER = Duration.ofMinutes(10);

  private final FakeEventReporter reporter = new FakeEventReporter();
  private final HttpClient http = new HttpClient();

  private ScheduledTelemetryCollector collector;

  @AfterEach
  void tearDown() {
    if (collector != null) {
      collector.close();
    }
    http.close();
  }

  private ScheduledTelemetryCollector collectorWith(int queueLimit, Duration initialDelay) {
    collector =
        new ScheduledTelemetryCollector(
            new TelemetryCollectorOptions(
                "sdk-key",
                "https://api.test",
                SdkIdentity.SERVER_SDK,
                Map.of(),
                LoggerFactory.getLogger(ScheduledTelemetryCollectorTest.class),
                http,
                queueLimit,
                NEVER,
                initialDelay),
            reporter);
    return collector;
  }

  private ScheduledTelemetryCollector collector() {
    return collectorWith(1_000, NEVER);
  }

  private static ConfigEvaluation evaluation(String key, Object value, Context context) {
    return new ConfigEvaluation(key, value, false, EvaluationReason.FOUND_MATCH, null, context);
  }

  private static void record(ScheduledTelemetryCollector collector, String key) {
    collector.recordEvaluation(
        evaluation(key, "hello", null), "fallback", ConfigType.STRING, null, null);
  }

  private static List<String> keysOf(EventReport report) {
    return report.evaluations().stream().map(entry -> entry.event().key()).toList();
  }

  @Nested
  @DisplayName("recording evaluations")
  class Recording {

    @Test
    void reports_what_was_recorded_on_flush() {
      ScheduledTelemetryCollector collector = collector();
      record(collector, "a");

      collector.flush();

      assertThat(keysOf(reporter.lastReport())).containsExactly("a");
    }

    @Test
    void collapses_identical_evaluations_into_a_count() {
      ScheduledTelemetryCollector collector = collector();
      record(collector, "a");
      record(collector, "a");

      collector.flush();

      assertThat(reporter.lastReport().evaluations())
          .singleElement()
          .extracting(AggregatedEvent::count)
          .isEqualTo(2);
    }

    @Test
    void keeps_evaluations_of_different_configs_apart() {
      ScheduledTelemetryCollector collector = collector();
      record(collector, "a");
      record(collector, "b");

      collector.flush();

      assertThat(keysOf(reporter.lastReport())).containsExactly("a", "b");
    }

    @Test
    void a_flush_does_not_resend_what_was_already_reported() {
      ScheduledTelemetryCollector collector = collector();
      record(collector, "a");
      collector.flush();

      record(collector, "b");
      collector.flush();

      assertThat(keysOf(reporter.lastReport())).containsExactly("b");
    }

    @Test
    void sends_nothing_when_there_is_nothing_to_report() {
      collector().flush();

      assertThat(reporter.reportCount()).isZero();
    }

    @Test
    void reports_a_value_too_large_to_send_inline_by_its_id() {
      String oversized = "x".repeat(TelemetryValue.CONFIG_VALUE_MAX_LENGTH + 1);
      ScheduledTelemetryCollector collector = collector();
      collector.recordEvaluation(
          evaluation("a", oversized, null), "fallback", ConfigType.STRING, null, null);

      collector.flush();

      TelemetryValue reported = reporter.lastReport().evaluations().get(0).event().evaluatedValue();
      assertThat(reported.value()).isNull();
      assertThat(reported.valueId()).isEqualTo(ValueIds.generate(oversized));
    }

    @Test
    void reports_how_many_evaluations_were_dropped() {
      // 70% of the queue limit belongs to evaluations, the rest to the contexts they were made
      // against.
      ScheduledTelemetryCollector collector = collectorWith(100, NEVER);
      for (int index = 0; index < 72; index++) {
        record(collector, "a");
      }

      collector.flush();

      assertThat(reporter.lastReport().droppedEvaluations()).isEqualTo(2);
      assertThat(reporter.lastReport().evaluations().get(0).count()).isEqualTo(70);
    }
  }

  @Nested
  @DisplayName("capturing contexts")
  class Contexts {

    private final Context user = Context.builder().id("user-1").name("Ada").build();

    @Test
    void captures_the_context_an_evaluation_was_made_against() {
      ScheduledTelemetryCollector collector = collector();
      collector.recordEvaluation(
          evaluation("a", "hello", user), "fallback", ConfigType.STRING, null, null);

      collector.flush();

      assertThat(reporter.lastReport().contexts()).containsExactly(user);
      assertThat(reporter.lastReport().evaluations().get(0).event().contextId()).isEqualTo("user-1");
    }

    @Test
    void captures_each_distinct_context_once() {
      ScheduledTelemetryCollector collector = collector();
      Context other = Context.builder().id("user-2").build();
      collector.recordEvaluation(
          evaluation("a", "hello", user), "fallback", ConfigType.STRING, null, null);
      collector.recordEvaluation(
          evaluation("a", "hello", user), "fallback", ConfigType.STRING, null, null);
      collector.recordEvaluation(
          evaluation("a", "hello", other), "fallback", ConfigType.STRING, null, null);

      collector.flush();

      assertThat(reporter.lastReport().contexts()).containsExactly(user, other);
    }

    @Test
    void ignores_a_context_without_an_id() {
      ScheduledTelemetryCollector collector = collector();
      Context unidentified = Context.builder().name("Ada").build();
      collector.recordEvaluation(
          evaluation("a", "hello", unidentified), "fallback", ConfigType.STRING, null, null);

      collector.flush();

      assertThat(reporter.lastReport().contexts()).isEmpty();
      assertThat(reporter.lastReport().evaluations().get(0).event().contextId()).isNull();
    }

    @Test
    void an_anonymous_context_is_neither_captured_nor_identified() {
      // It still targets rules, but it is not persisted and must not be identifiable in what is
      // reported.
      ScheduledTelemetryCollector collector = collector();
      Context anonymous = Context.builder().id("user-1").anonymous(true).build();
      collector.recordEvaluation(
          evaluation("a", "hello", anonymous), "fallback", ConfigType.STRING, null, null);

      collector.flush();

      assertThat(reporter.lastReport().contexts()).isEmpty();
      assertThat(reporter.lastReport().evaluations().get(0).event().contextId()).isNull();
    }

    @Test
    void a_flush_does_not_resend_contexts() {
      ScheduledTelemetryCollector collector = collector();
      collector.recordEvaluation(
          evaluation("a", "hello", user), "fallback", ConfigType.STRING, null, null);
      collector.flush();

      record(collector, "b");
      collector.flush();

      assertThat(reporter.lastReport().contexts()).isEmpty();
    }

    @Test
    void reports_how_many_contexts_were_dropped() {
      // 30% of the queue limit belongs to contexts.
      ScheduledTelemetryCollector collector = collectorWith(100, NEVER);
      for (int index = 0; index < 32; index++) {
        Context each = Context.builder().id("user-" + index).build();
        collector.recordEvaluation(
            evaluation("a", "hello", each), "fallback", ConfigType.STRING, null, null);
      }

      collector.flush();

      assertThat(reporter.lastReport().droppedContexts()).isEqualTo(2);
      assertThat(reporter.lastReport().contexts()).hasSize(30);
    }
  }

  @Nested
  @DisplayName("captured contexts over the context size limits")
  class ContextsOverTheSizeLimits {

    private Map<String, Object> traitsOfJsonBytes(int bytes) {
      return Map.of("note", "a".repeat(bytes - "{\"note\":\"\"}".length()));
    }

    private void recordEvaluationFor(ScheduledTelemetryCollector collector, Context context) {
      collector.recordEvaluation(
          evaluation("a", "hello", context), "fallback", ConfigType.STRING, null, null);
    }

    @Test
    void captures_a_context_at_the_identifier_name_and_traits_limits_whole() {
      ScheduledTelemetryCollector collector = collector();
      Context context =
          Context.builder()
              .id("i".repeat(256))
              .name("n".repeat(256))
              .traits(traitsOfJsonBytes(65_536))
              .build();
      recordEvaluationFor(collector, context);

      collector.flush();

      assertThat(reporter.lastReport().contexts()).containsExactly(context);
      assertThat(reporter.lastReport().invalidContexts()).isEmpty();
    }

    @Test
    void leaves_a_context_with_an_identifier_of_257_characters_out_records_identifier_too_long_once_per_evaluation_and_keeps_the_evaluations() {
      ScheduledTelemetryCollector collector = collector();
      String identifier = "i".repeat(257);
      recordEvaluationFor(collector, Context.builder().id(identifier).build());
      recordEvaluationFor(collector, Context.builder().id(identifier).build());

      collector.flush();

      EventReport report = reporter.lastReport();
      assertThat(report.contexts()).isEmpty();
      assertThat(report.droppedContexts()).isZero();
      assertThat(report.invalidContexts())
          .extracting(
              InvalidContextEntry::reason,
              InvalidContextEntry::count,
              InvalidContextEntry::kindSample)
          .containsExactly(tuple("identifier-too-long", 2L, null));
      assertThat(report.evaluations())
          .singleElement()
          .satisfies(
              entry -> {
                assertThat(entry.count()).isEqualTo(2);
                assertThat(entry.event().contextId()).isEqualTo(identifier);
                assertThat(entry.event().contextKind()).isEqualTo("user");
              });
    }

    @Test
    void leaves_a_context_with_a_name_of_257_characters_out_and_records_name_too_long() {
      ScheduledTelemetryCollector collector = collector();
      recordEvaluationFor(collector, Context.builder().id("42").name("n".repeat(257)).build());

      collector.flush();

      EventReport report = reporter.lastReport();
      assertThat(report.contexts()).isEmpty();
      assertThat(report.invalidContexts())
          .extracting(InvalidContextEntry::reason, InvalidContextEntry::count)
          .containsExactly(tuple("name-too-long", 1L));
      assertThat(report.evaluations().get(0).event().contextId()).isEqualTo("42");
    }

    @Test
    void leaves_a_context_with_traits_of_65_537_bytes_of_json_out_and_records_traits_too_large() {
      ScheduledTelemetryCollector collector = collector();
      Context context = Context.builder().id("42").traits(traitsOfJsonBytes(65_537)).build();
      recordEvaluationFor(collector, context);

      collector.flush();

      EventReport report = reporter.lastReport();
      assertThat(report.contexts()).isEmpty();
      assertThat(report.invalidContexts())
          .extracting(InvalidContextEntry::reason, InvalidContextEntry::count)
          .containsExactly(tuple("traits-too-large", 1L));
      assertThat(report.evaluations().get(0).event().contextId()).isEqualTo("42");
    }

    @Test
    void records_identifier_too_long_for_a_context_over_the_identifier_and_the_traits_limits() {
      ScheduledTelemetryCollector collector = collector();
      recordEvaluationFor(
          collector,
          Context.builder().id("i".repeat(257)).traits(traitsOfJsonBytes(65_537)).build());

      collector.flush();

      assertThat(reporter.lastReport().invalidContexts())
          .extracting(InvalidContextEntry::reason, InvalidContextEntry::count)
          .containsExactly(tuple("identifier-too-long", 1L));
    }

    @Test
    void counts_an_identifier_of_256_characters_outside_the_basic_multilingual_plane_as_256_characters() {
      ScheduledTelemetryCollector collector = collector();
      Context context = Context.builder().id("😀".repeat(256)).build();
      recordEvaluationFor(collector, context);

      collector.flush();

      assertThat(reporter.lastReport().contexts()).containsExactly(context);
      assertThat(reporter.lastReport().invalidContexts()).isEmpty();
    }

    @Test
    void measures_the_traits_in_utf_8_bytes() {
      ScheduledTelemetryCollector collector = collector();
      Context context = Context.builder().id("42").trait("note", "あ".repeat(21_843)).build();
      recordEvaluationFor(collector, context);

      collector.flush();

      assertThat(reporter.lastReport().contexts()).isEmpty();
      assertThat(reporter.lastReport().invalidContexts())
          .extracting(InvalidContextEntry::reason)
          .containsExactly("traits-too-large");
    }

    @Test
    void measures_the_traits_as_the_report_writes_them_with_a_whole_double_written_without_a_fraction() {
      ScheduledTelemetryCollector collector = collector();
      Context context =
          Context.builder()
              .id("42")
              .trait("note", "a".repeat(65_536 - "{\"note\":\"\",\"seats\":3}".length()))
              .trait("seats", 3.0)
              .build();
      recordEvaluationFor(collector, context);

      collector.flush();

      assertThat(reporter.lastReport().contexts()).containsExactly(context);
      assertThat(reporter.lastReport().invalidContexts()).isEmpty();
    }

    @Test
    void treats_traits_that_cannot_be_written_as_json_as_within_the_traits_limit() {
      ScheduledTelemetryCollector collector = collector();
      Object withoutATextForm =
          new Object() {
            @Override
            public String toString() {
              throw new IllegalStateException("no text form");
            }
          };
      Context context = Context.builder().id("42").trait("note", withoutATextForm).build();
      recordEvaluationFor(collector, context);

      collector.flush();

      assertThat(reporter.lastReport().contexts()).containsExactly(context);
      assertThat(reporter.lastReport().invalidContexts()).isEmpty();
      assertThat(reporter.lastReport().evaluations().get(0).event().contextId()).isEqualTo("42");
    }

    @Test
    void a_flush_starts_the_counts_of_contexts_over_the_size_limits_over() {
      ScheduledTelemetryCollector collector = collector();
      recordEvaluationFor(collector, Context.builder().id("i".repeat(257)).build());
      collector.flush();

      recordEvaluationFor(collector, Context.builder().id("i".repeat(257)).build());
      collector.flush();

      assertThat(reporter.lastReport().invalidContexts())
          .extracting(InvalidContextEntry::reason, InvalidContextEntry::count)
          .containsExactly(tuple("identifier-too-long", 1L));
    }
  }

  @Nested
  @DisplayName("the flush interval")
  class Interval {

    @Test
    void flushes_on_its_own_without_being_asked() {
      ScheduledTelemetryCollector collector = collectorWith(1_000, Duration.ofMillis(50));
      record(collector, "a");

      await().atMost(Duration.ofSeconds(5)).until(() -> reporter.reportCount() >= 1);
      assertThat(keysOf(reporter.lastReport())).containsExactly("a");
    }

    @Test
    void keeps_flushing_after_the_first_report() {
      collector =
          new ScheduledTelemetryCollector(
              new TelemetryCollectorOptions(
                  "sdk-key",
                  "https://api.test",
                  SdkIdentity.SERVER_SDK,
                  Map.of(),
                  LoggerFactory.getLogger(ScheduledTelemetryCollectorTest.class),
                  http,
                  1_000,
                  Duration.ofMillis(50),
                  Duration.ofMillis(50)),
              reporter);
      record(collector, "a");
      await().atMost(Duration.ofSeconds(5)).until(() -> reporter.reportCount() >= 1);

      record(collector, "b");

      await().atMost(Duration.ofSeconds(5)).until(() -> reporter.reportCount() >= 2);
      assertThat(keysOf(reporter.lastReport())).containsExactly("b");
    }

    @Test
    void an_idle_collector_makes_no_requests() {
      collectorWith(1_000, Duration.ofMillis(50));

      await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2)).until(() -> reporter.reportCount() == 0);
    }
  }

  @Nested
  @DisplayName("a telemetry URL that cannot be used")
  class UnusableUrl {

    @Test
    void stops_collection_for_good() {
      ScheduledTelemetryCollector collector = collector();
      reporter.answerInOrder(new TelemetryReportOutcome.UrlUnusable());
      record(collector, "a");
      collector.flush();

      record(collector, "b");
      collector.flush();

      assertThat(reporter.reportCount()).isEqualTo(1);
    }

    @Test
    void discards_what_was_already_collected() {
      ScheduledTelemetryCollector collector = collector();
      record(collector, "a");
      reporter.answerInOrder(new TelemetryReportOutcome.UrlUnusable());
      collector.flush();
      reporter.answerInOrder(new TelemetryReportOutcome.Accepted());

      collector.close();

      assertThat(reporter.reportCount()).isEqualTo(1);
    }

    @Test
    void the_flush_schedule_stops_itself() {
      reporter.answerInOrder(new TelemetryReportOutcome.UrlUnusable());
      collector =
          new ScheduledTelemetryCollector(
              new TelemetryCollectorOptions(
                  "sdk-key",
                  "https://api.test",
                  SdkIdentity.SERVER_SDK,
                  Map.of(),
                  LoggerFactory.getLogger(ScheduledTelemetryCollectorTest.class),
                  http,
                  1_000,
                  Duration.ofMillis(50),
                  Duration.ofMillis(50)),
              reporter);
      record(collector, "a");

      await().atMost(Duration.ofSeconds(5)).until(() -> reporter.reportCount() >= 1);
      record(collector, "b");
      await()
          .during(Duration.ofMillis(300))
          .atMost(Duration.ofSeconds(2))
          .until(() -> reporter.reportCount() == 1);
    }
  }

  @Nested
  @DisplayName("a report that fails another way")
  class AnotherFailure {

    @Test
    void leaves_collection_running() {
      ScheduledTelemetryCollector collector = collector();
      reporter.answerInOrder(new TelemetryReportOutcome.AnotherFailure());
      record(collector, "a");
      collector.flush();

      record(collector, "b");
      collector.flush();

      assertThat(reporter.reportCount()).isEqualTo(2);
    }

    @Test
    void a_reporter_that_raises_does_not_stop_collection() {
      ScheduledTelemetryCollector collector = collector();
      reporter.throwOnReport(new IllegalStateException("boom"));
      record(collector, "a");
      collector.flush();

      record(collector, "b");
      collector.flush();

      assertThat(reporter.reportCount()).isEqualTo(2);
    }
  }

  @Nested
  @DisplayName("after a rejected report")
  class AfterARejectedReport {

    private static final double RANDOM_FRACTION_OF_THE_SHORTEST_PAUSE = 0;
    private static final double RANDOM_FRACTION_OF_THE_LONGEST_PAUSE = 1 - Math.ulp(1.0);
    private static final Duration INITIAL_FLUSH_DELAY = Duration.ofMillis(100);
    private static final Duration FLUSH_INTERVAL = Duration.ofSeconds(1);
    private static final Duration SHORTEST_FIRST_PAUSE = Duration.ofSeconds(30);
    private static final Duration SHORTEST_SECOND_PAUSE = Duration.ofMinutes(1);
    private static final Duration LONGEST_FIRST_PAUSE = Duration.ofMillis(59_999);
    private static final Duration ONE_MILLISECOND = Duration.ofMillis(1);
    private static final TelemetryReportOutcome REJECTED =
        new TelemetryReportOutcome.Rejected(401);
    private static final TelemetryReportOutcome ACCEPTED = new TelemetryReportOutcome.Accepted();
    private static final TelemetryReportOutcome ANOTHER_FAILURE =
        new TelemetryReportOutcome.AnotherFailure();
    private static final String PAUSE_WARNING_OF_30_SECONDS =
        "[TelemetryCollector] A telemetry report was rejected with status 401. Telemetry is paused"
            + " for 30 seconds.";
    private static final String PAUSE_WARNING_OF_1_MINUTE =
        "[TelemetryCollector] A telemetry report was rejected with status 401. Telemetry is paused"
            + " for 1 minute.";

    private final ManualScheduler scheduler = new ManualScheduler();
    private final LogCapture logs = new LogCapture(ScheduledTelemetryCollectorTest.class);

    private double randomFraction = RANDOM_FRACTION_OF_THE_SHORTEST_PAUSE;

    @BeforeEach
    void captureLogs() {
      logs.start();
    }

    @AfterEach
    void stopCapturingLogs() {
      logs.stop();
    }

    private ScheduledTelemetryCollector startCollector(TelemetryReportOutcome... outcomes) {
      return startCollectorWith(1_000, outcomes);
    }

    private ScheduledTelemetryCollector startCollectorWith(
        int queueLimit, TelemetryReportOutcome... outcomes) {
      reporter.answerInOrder(outcomes);
      collector =
          new ScheduledTelemetryCollector(
              new TelemetryCollectorOptions(
                  "sdk-key",
                  "https://api.test",
                  SdkIdentity.SERVER_SDK,
                  Map.of(),
                  LoggerFactory.getLogger(ScheduledTelemetryCollectorTest.class),
                  http,
                  queueLimit,
                  FLUSH_INTERVAL,
                  INITIAL_FLUSH_DELAY),
              reporter,
              scheduler,
              () -> randomFraction);
      return collector;
    }

    private List<List<String>> evaluatedKeysOfReports() {
      return reporter.reports().stream().map(ScheduledTelemetryCollectorTest::keysOf).toList();
    }

    @Test
    void sends_no_report_during_the_pause() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY);
      record(collector, "evaluated-during-the-pause");

      scheduler.advanceBy(SHORTEST_FIRST_PAUSE.plus(FLUSH_INTERVAL).minus(ONE_MILLISECOND));

      assertThat(reporter.reportCount()).isEqualTo(1);
    }

    @Test
    void sends_the_next_report_one_flush_interval_after_the_pause() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY.plus(SHORTEST_FIRST_PAUSE));
      record(collector, "evaluated-after-the-pause");

      scheduler.advanceBy(FLUSH_INTERVAL);

      assertThat(evaluatedKeysOfReports())
          .containsExactly(List.of("rejected"), List.of("evaluated-after-the-pause"));
    }

    @Test
    void sends_no_report_before_the_next_flush_interval_after_the_pause() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY.plus(SHORTEST_FIRST_PAUSE));
      record(collector, "evaluated-after-the-pause");

      scheduler.advanceBy(FLUSH_INTERVAL.minus(ONE_MILLISECOND));

      assertThat(reporter.reportCount()).isEqualTo(1);
    }

    @Test
    void pauses_at_least_the_shortest_wait_of_the_first_step() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY.plus(SHORTEST_FIRST_PAUSE).minus(ONE_MILLISECOND));
      record(collector, "evaluated-just-before-the-pause-ends");

      scheduler.advanceBy(ONE_MILLISECOND.plus(FLUSH_INTERVAL));

      assertThat(reporter.reportCount()).isEqualTo(1);
    }

    @Test
    void pauses_at_least_the_longest_wait_of_the_first_step_when_the_spread_lands_there() {
      randomFraction = RANDOM_FRACTION_OF_THE_LONGEST_PAUSE;
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY.plus(LONGEST_FIRST_PAUSE).minus(ONE_MILLISECOND));
      record(collector, "evaluated-just-before-the-pause-ends");

      scheduler.advanceBy(ONE_MILLISECOND.plus(FLUSH_INTERVAL));

      assertThat(reporter.reportCount()).isEqualTo(1);
    }

    @Test
    void sends_the_next_report_one_flush_interval_after_the_longest_wait_of_the_first_step() {
      randomFraction = RANDOM_FRACTION_OF_THE_LONGEST_PAUSE;
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY.plus(LONGEST_FIRST_PAUSE));
      record(collector, "evaluated-after-the-pause");

      scheduler.advanceBy(FLUSH_INTERVAL);

      assertThat(evaluatedKeysOfReports())
          .containsExactly(List.of("rejected"), List.of("evaluated-after-the-pause"));
    }

    @Test
    void goes_back_to_the_flush_interval_once_a_report_is_accepted() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY.plus(SHORTEST_FIRST_PAUSE));
      record(collector, "accepted");
      scheduler.advanceBy(FLUSH_INTERVAL);

      record(collector, "one-interval-later");
      scheduler.advanceBy(FLUSH_INTERVAL);

      assertThat(evaluatedKeysOfReports())
          .containsExactly(
              List.of("rejected"), List.of("accepted"), List.of("one-interval-later"));
    }

    @Test
    void logs_one_warning_naming_the_rejection_and_the_pause() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      record(collector, "rejected");

      scheduler.advanceBy(INITIAL_FLUSH_DELAY);

      assertThat(logs.warnings()).containsExactly(PAUSE_WARNING_OF_30_SECONDS);
    }

    @Test
    void pauses_longer_after_a_second_rejected_report_in_a_row() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY.plus(SHORTEST_FIRST_PAUSE));
      record(collector, "rejected-again");

      scheduler.advanceBy(FLUSH_INTERVAL);

      assertThat(logs.warnings())
          .containsExactly(PAUSE_WARNING_OF_30_SECONDS, PAUSE_WARNING_OF_1_MINUTE);
    }

    @Test
    void sends_no_report_during_the_longer_pause_after_a_second_rejected_report_in_a_row() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY.plus(SHORTEST_FIRST_PAUSE));
      record(collector, "rejected-again");
      scheduler.advanceBy(FLUSH_INTERVAL);
      scheduler.advanceBy(SHORTEST_SECOND_PAUSE.minus(ONE_MILLISECOND));
      record(collector, "evaluated-just-before-the-pause-ends");

      scheduler.advanceBy(ONE_MILLISECOND.plus(FLUSH_INTERVAL));

      assertThat(reporter.reportCount()).isEqualTo(2);
    }

    @Test
    void starts_the_count_of_rejected_reports_over_after_an_accepted_report() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED, REJECTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY.plus(SHORTEST_FIRST_PAUSE));
      record(collector, "accepted");
      scheduler.advanceBy(FLUSH_INTERVAL);
      record(collector, "rejected-after-an-accepted-report");

      scheduler.advanceBy(FLUSH_INTERVAL);

      assertThat(logs.warnings())
          .containsExactly(PAUSE_WARNING_OF_30_SECONDS, PAUSE_WARNING_OF_30_SECONDS);
    }

    @Test
    void keeps_the_count_of_rejected_reports_across_a_report_that_fails_another_way() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ANOTHER_FAILURE, REJECTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY.plus(SHORTEST_FIRST_PAUSE));
      record(collector, "failed-another-way");
      scheduler.advanceBy(FLUSH_INTERVAL);
      record(collector, "rejected-after-another-failure");

      scheduler.advanceBy(FLUSH_INTERVAL);

      assertThat(logs.warnings())
          .containsExactly(PAUSE_WARNING_OF_30_SECONDS, PAUSE_WARNING_OF_1_MINUTE);
    }

    @Test
    void keeps_the_count_of_rejected_reports_across_a_flush_with_nothing_to_report() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY.plus(SHORTEST_FIRST_PAUSE));
      scheduler.advanceBy(FLUSH_INTERVAL);
      record(collector, "rejected-after-a-flush-with-nothing-to-report");

      scheduler.advanceBy(FLUSH_INTERVAL);

      assertThat(logs.warnings())
          .containsExactly(PAUSE_WARNING_OF_30_SECONDS, PAUSE_WARNING_OF_1_MINUTE);
    }

    @Test
    void reports_nothing_evaluated_while_the_rejected_report_was_in_flight() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      reporter.duringTheNextReport(() -> record(collector, "evaluated-while-in-flight"));
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY.plus(SHORTEST_FIRST_PAUSE));
      record(collector, "evaluated-after-the-pause");

      scheduler.advanceBy(FLUSH_INTERVAL);

      assertThat(evaluatedKeysOfReports())
          .containsExactly(List.of("rejected"), List.of("evaluated-after-the-pause"));
    }

    @Test
    void reports_no_context_captured_during_the_pause() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY);
      collector.recordEvaluation(
          evaluation("a", "hello", Context.builder().id("user-during-the-pause").build()),
          "fallback",
          ConfigType.STRING,
          null,
          null);
      scheduler.advanceBy(SHORTEST_FIRST_PAUSE);
      record(collector, "evaluated-after-the-pause");

      scheduler.advanceBy(FLUSH_INTERVAL);

      assertThat(reporter.lastReport().contexts()).isEmpty();
    }

    @Test
    void reports_no_invalid_context_kind_recorded_during_the_pause() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY);
      collector.recordInvalidContext("Tenant");
      scheduler.advanceBy(SHORTEST_FIRST_PAUSE);
      record(collector, "evaluated-after-the-pause");

      scheduler.advanceBy(FLUSH_INTERVAL);

      assertThat(reporter.lastReport().invalidContexts()).isEmpty();
    }

    @Test
    void sends_no_report_for_an_invalid_context_kind_recorded_during_the_pause() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY);
      collector.recordInvalidContext("Tenant");

      scheduler.advanceBy(SHORTEST_FIRST_PAUSE.plus(FLUSH_INTERVAL));

      assertThat(reporter.reportCount()).isEqualTo(1);
    }

    @Test
    void reports_no_tracked_event_from_the_pause() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY);
      collector.recordTrackedEvent(
          TrackedEventAdmission.of(
              "tracked-during-the-pause", null, TrackOptions.builder().build(), Instant.EPOCH));
      scheduler.advanceBy(SHORTEST_FIRST_PAUSE);
      record(collector, "evaluated-after-the-pause");

      scheduler.advanceBy(FLUSH_INTERVAL);

      assertThat(reporter.lastReport().trackedEvents()).isEmpty();
    }

    @Test
    void counts_nothing_evaluated_during_the_pause_as_dropped() {
      ScheduledTelemetryCollector collector =
          startCollectorWith(10, REJECTED, ACCEPTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY);
      for (int index = 0; index < 20; index++) {
        record(collector, "evaluated-during-the-pause");
      }
      scheduler.advanceBy(SHORTEST_FIRST_PAUSE);
      record(collector, "evaluated-after-the-pause");

      scheduler.advanceBy(FLUSH_INTERVAL);

      assertThat(reporter.lastReport().droppedEvaluations()).isZero();
    }

    @Test
    void recognizes_a_repeated_invalid_kind_during_the_pause() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY);
      collector.recordInvalidContext("Tenant");

      InvalidContextRecording repeated = collector.recordInvalidContext("Tenant");

      assertThat(repeated).isEqualTo(InvalidContextRecording.KNOWN_KIND_SAMPLE);
    }

    @Test
    void treats_an_invalid_kind_from_the_pause_as_new_once_the_pause_is_over() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY);
      collector.recordInvalidContext("Tenant");
      scheduler.advanceBy(SHORTEST_FIRST_PAUSE);

      InvalidContextRecording afterThePause = collector.recordInvalidContext("Tenant");

      assertThat(afterThePause).isEqualTo(InvalidContextRecording.NEW_KIND_SAMPLE);
    }

    @Test
    void sends_no_report_for_a_flush_asked_for_during_the_pause() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY);
      collector.recordInvalidContext("Tenant");

      collector.flush();

      assertThat(reporter.reportCount()).isEqualTo(1);
    }

    @Test
    void keeps_the_pause_when_a_flush_is_asked_for_during_it() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY);
      collector.flush();
      scheduler.advanceBy(SHORTEST_FIRST_PAUSE);
      record(collector, "evaluated-after-the-pause");

      scheduler.advanceBy(FLUSH_INTERVAL);

      assertThat(evaluatedKeysOfReports())
          .containsExactly(List.of("rejected"), List.of("evaluated-after-the-pause"));
    }

    @Test
    void sends_no_report_when_it_is_closed_during_the_pause() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY);
      collector.recordInvalidContext("Tenant");

      collector.close();

      assertThat(reporter.reportCount()).isEqualTo(1);
    }

    @Test
    void never_collects_again_once_it_is_closed_during_the_pause() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      record(collector, "rejected");
      scheduler.advanceBy(INITIAL_FLUSH_DELAY);

      collector.close();

      assertThat(scheduler.pendingTaskCount()).isZero();
    }

    @Test
    void logs_a_warning_naming_the_rejection_without_a_pause_when_the_report_sent_on_close_is_rejected() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED);
      record(collector, "reported-on-close");

      collector.close();

      assertThat(logs.warnings())
          .containsExactly("[TelemetryCollector] A telemetry report was rejected with status 401.");
    }

    @Test
    void logs_a_warning_naming_the_rejection_without_a_pause_when_the_rejection_arrives_after_close() {
      ScheduledTelemetryCollector collector = startCollector(REJECTED, ACCEPTED);
      reporter.duringTheNextReport(collector::close);
      record(collector, "in-flight-when-closed");

      scheduler.advanceBy(INITIAL_FLUSH_DELAY);

      assertThat(logs.warnings())
          .containsExactly("[TelemetryCollector] A telemetry report was rejected with status 401.");
    }
  }

  @Nested
  @DisplayName("invalid contexts")
  class InvalidContexts {

    @Test
    void recognises_a_kind_already_seen_until_the_next_flush() {
      ScheduledTelemetryCollector collector = collector();

      assertThat(collector.recordInvalidContext("Tenant"))
          .isEqualTo(InvalidContextRecording.NEW_KIND_SAMPLE);
      assertThat(collector.recordInvalidContext("Tenant"))
          .isEqualTo(InvalidContextRecording.KNOWN_KIND_SAMPLE);
      collector.flush();

      assertThat(collector.recordInvalidContext("Tenant"))
          .isEqualTo(InvalidContextRecording.NEW_KIND_SAMPLE);
      assertThat(reporter.lastReport().invalidContexts())
          .singleElement()
          .satisfies(
              entry -> {
                assertThat(entry.kindSample()).isEqualTo("Tenant");
                assertThat(entry.count()).isEqualTo(2);
              });
    }

    @Test
    void marks_the_first_kind_beyond_twenty_samples_and_none_after_it() {
      ScheduledTelemetryCollector collector = collector();
      for (int i = 0; i < 20; i++) {
        assertThat(collector.recordInvalidContext("Kind" + i))
            .isEqualTo(InvalidContextRecording.NEW_KIND_SAMPLE);
      }

      assertThat(collector.recordInvalidContext("Kind20"))
          .isEqualTo(InvalidContextRecording.FIRST_BEYOND_SAMPLE_LIMIT);
      assertThat(collector.recordInvalidContext("Kind21"))
          .isEqualTo(InvalidContextRecording.BEYOND_SAMPLE_LIMIT);
      assertThat(collector.recordInvalidContext("Kind0"))
          .isEqualTo(InvalidContextRecording.KNOWN_KIND_SAMPLE);
    }

    @Test
    void after_an_unusable_url_ended_collection_a_kind_is_never_forgotten_or_reported() {
      ScheduledTelemetryCollector collector = collector();
      reporter.answerInOrder(new TelemetryReportOutcome.UrlUnusable());
      record(collector, "a");
      collector.flush();

      assertThat(collector.recordInvalidContext("Tenant"))
          .isEqualTo(InvalidContextRecording.NEW_KIND_SAMPLE);
      collector.flush();

      assertThat(collector.recordInvalidContext("Tenant"))
          .isEqualTo(InvalidContextRecording.KNOWN_KIND_SAMPLE);
      assertThat(reporter.reportCount()).isEqualTo(1);
    }

    @Test
    void after_closing_a_kind_is_never_forgotten_or_reported() {
      ScheduledTelemetryCollector collector = collector();
      collector.close();

      assertThat(collector.recordInvalidContext("Tenant"))
          .isEqualTo(InvalidContextRecording.NEW_KIND_SAMPLE);
      collector.flush();

      assertThat(collector.recordInvalidContext("Tenant"))
          .isEqualTo(InvalidContextRecording.KNOWN_KIND_SAMPLE);
      assertThat(reporter.reportCount()).isZero();
    }
  }

  @Nested
  @DisplayName("closing")
  class Closing {

    @Test
    void reports_what_is_left() {
      ScheduledTelemetryCollector collector = collector();
      record(collector, "a");

      collector.close();

      assertThat(keysOf(reporter.lastReport())).containsExactly("a");
    }

    @Test
    void stops_collecting() {
      ScheduledTelemetryCollector collector = collector();
      collector.close();

      record(collector, "a");
      collector.flush();

      assertThat(reporter.reportCount()).isZero();
    }

    @Test
    void closing_twice_reports_once() {
      ScheduledTelemetryCollector collector = collector();
      record(collector, "a");

      collector.close();
      collector.close();

      assertThat(reporter.reportCount()).isEqualTo(1);
    }

    @Test
    void survives_the_closing_report_failing() {
      ScheduledTelemetryCollector collector = collector();
      reporter.throwOnReport(new IllegalStateException("boom"));
      record(collector, "a");

      collector.close();

      assertThat(reporter.reportCount()).isEqualTo(1);
    }

    @Test
    void an_evaluation_of_a_json_value_survives_the_round_trip() {
      ScheduledTelemetryCollector collector = collector();
      collector.recordEvaluation(
          evaluation("a", Map.of("on", true), null),
          Map.of("on", false),
          ConfigType.JSON,
          null,
          null);

      collector.close();

      EvaluatedConfigEvent reported = reporter.lastReport().evaluations().get(0).event();
      assertThat(reported.evaluatedValue().valueId()).isEqualTo(ValueIds.generate("{\"on\":true}"));
      assertThat(reported.defaultValue().valueId()).isEqualTo(ValueIds.generate("{\"on\":false}"));
    }
  }

  @Nested
  @DisplayName("recording tracked events")
  class RecordingTrackedEvents {

    private final ch.qos.logback.classic.Logger logger =
        (ch.qos.logback.classic.Logger)
            LoggerFactory.getLogger(ScheduledTelemetryCollectorTest.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void attachAppender() {
      appender.start();
      logger.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
      logger.detachAppender(appender);
    }

    private TrackedEventAdmission admissionNamed(String name) {
      return TrackedEventAdmission.of(name, null, TrackOptions.builder().build(), Instant.EPOCH);
    }

    private List<String> warnings() {
      return appender.list.stream()
          .filter(event -> event.getLevel() == Level.WARN)
          .map(ILoggingEvent::getFormattedMessage)
          .toList();
    }

    private List<List<String>> trackedEventNamesPerReport() {
      return reporter.reports().stream()
          .map(report -> report.trackedEvents().stream().map(TrackedEventEntry::name).toList())
          .toList();
    }

    @Test
    void reports_an_event_once_on_the_flush_after_it_was_tracked() {
      ScheduledTelemetryCollector collector = collector();

      collector.recordTrackedEvent(admissionNamed("first"));
      collector.flush();
      collector.recordTrackedEvent(admissionNamed("second"));
      collector.flush();

      assertThat(trackedEventNamesPerReport())
          .containsExactly(List.of("first"), List.of("second"));
    }

    @Test
    void logs_a_repeated_cause_once_until_the_telemetry_batch_is_sent_and_again_in_the_following_batch() {
      ScheduledTelemetryCollector collector = collector();

      collector.recordTrackedEvent(admissionNamed(""));
      collector.recordTrackedEvent(admissionNamed(""));

      assertThat(warnings()).hasSize(1);

      collector.flush();
      collector.recordTrackedEvent(admissionNamed(""));

      assertThat(warnings()).hasSize(2);
    }

    @Test
    void keeps_nothing_and_logs_no_warning_for_an_event_tracked_after_collection_stopped() {
      ScheduledTelemetryCollector collector = collector();
      reporter.answerInOrder(new TelemetryReportOutcome.UrlUnusable());
      collector.recordTrackedEvent(admissionNamed("checkout-completed"));
      collector.flush();
      appender.list.clear();

      collector.recordTrackedEvent(admissionNamed(""));
      collector.recordTrackedEvent(admissionNamed("late"));
      collector.flush();

      assertThat(warnings()).isEmpty();
      assertThat(reporter.reportCount()).isEqualTo(1);
    }
  }
}
