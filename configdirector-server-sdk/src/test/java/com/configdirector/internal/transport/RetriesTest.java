package com.configdirector.internal.transport;

import static org.assertj.core.api.Assertions.assertThat;

import com.configdirector.internal.transport.Retries.FailedPoll;
import com.configdirector.internal.transport.Retries.FailedRequest;
import com.configdirector.internal.transport.Retries.RejectedTelemetryReport;
import com.configdirector.internal.transport.Retries.RetryOfAFailedRequest;
import com.configdirector.internal.transport.Retries.TelemetryPause;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class RetriesTest {

  private static final double RANDOM_FRACTION_OF_THE_SHORTEST_WAIT = 0;
  private static final double RANDOM_FRACTION_OF_THE_LONGEST_WAIT = 1 - Math.ulp(1.0);

  private static RetryOfAFailedRequest retryAfterARejection(
      int rejectionsInARowBefore, double randomFraction) {
    return Retries.retryOfAFailedRequest(
        new FailedRequest(
            true, rejectionsInARowBefore, rejectionsInARowBefore + 1, false, randomFraction));
  }

  private static RetryOfAFailedRequest retryAfterAnotherFailure(
      int failedAttemptsInARow, double randomFraction) {
    return Retries.retryOfAFailedRequest(
        new FailedRequest(false, 0, failedAttemptsInARow, false, randomFraction));
  }

  @Nested
  @DisplayName("isRejectionStatus")
  class IsRejectionStatus {

    @Test
    void a_400_is_a_rejection() {
      assertThat(Retries.isRejectionStatus(400)).isTrue();
    }

    @Test
    void a_401_is_a_rejection() {
      assertThat(Retries.isRejectionStatus(401)).isTrue();
    }

    @Test
    void a_404_is_a_rejection() {
      assertThat(Retries.isRejectionStatus(404)).isTrue();
    }

    @Test
    void a_499_is_a_rejection() {
      assertThat(Retries.isRejectionStatus(499)).isTrue();
    }

    @Test
    void a_429_is_not_a_rejection() {
      assertThat(Retries.isRejectionStatus(429)).isFalse();
    }

    @Test
    void a_500_is_not_a_rejection() {
      assertThat(Retries.isRejectionStatus(500)).isFalse();
    }

    @Test
    void a_200_is_not_a_rejection() {
      assertThat(Retries.isRejectionStatus(200)).isFalse();
    }

    @Test
    void an_attempt_without_a_status_is_not_a_rejection() {
      assertThat(Retries.isRejectionStatus(null)).isFalse();
    }
  }

  @Nested
  @DisplayName("the wait after a rejected request")
  class WaitAfterARejectedRequest {

    @Test
    void is_at_least_30_seconds_after_the_first_rejection() {
      assertThat(retryAfterARejection(0, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void is_under_1_minute_after_the_first_rejection() {
      assertThat(retryAfterARejection(0, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofMillis(59_999));
    }

    @Test
    void is_at_least_1_minute_after_the_second_rejection_in_a_row() {
      assertThat(retryAfterARejection(1, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofMinutes(1));
    }

    @Test
    void is_under_2_minutes_after_the_second_rejection_in_a_row() {
      assertThat(retryAfterARejection(1, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofMillis(119_999));
    }

    @Test
    void is_at_least_2_minutes_after_the_third_rejection_in_a_row() {
      assertThat(retryAfterARejection(2, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofMinutes(2));
    }

    @Test
    void is_under_4_minutes_after_the_third_rejection_in_a_row() {
      assertThat(retryAfterARejection(2, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofMillis(239_999));
    }

    @Test
    void is_at_least_4_minutes_after_the_fourth_rejection_in_a_row() {
      assertThat(retryAfterARejection(3, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofMinutes(4));
    }

    @Test
    void is_under_8_minutes_after_the_fourth_rejection_in_a_row() {
      assertThat(retryAfterARejection(3, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofMillis(479_999));
    }

    @Test
    void is_at_least_8_minutes_after_the_fifth_rejection_in_a_row() {
      assertThat(retryAfterARejection(4, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofMinutes(8));
    }

    @Test
    void is_under_16_minutes_after_the_fifth_rejection_in_a_row() {
      assertThat(retryAfterARejection(4, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofMillis(959_999));
    }

    @Test
    void is_at_least_16_minutes_after_the_sixth_rejection_in_a_row() {
      assertThat(retryAfterARejection(5, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofMinutes(16));
    }

    @Test
    void is_under_32_minutes_after_the_sixth_rejection_in_a_row() {
      assertThat(retryAfterARejection(5, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofMillis(1_919_999));
    }

    @Test
    void is_at_least_30_minutes_after_the_seventh_rejection_in_a_row() {
      assertThat(retryAfterARejection(6, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofMinutes(30));
    }

    @Test
    void is_under_60_minutes_after_the_seventh_rejection_in_a_row() {
      assertThat(retryAfterARejection(6, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofMillis(3_599_999));
    }

    @Test
    void is_at_least_30_minutes_after_the_twentieth_rejection_in_a_row() {
      assertThat(retryAfterARejection(19, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofMinutes(30));
    }

    @Test
    void is_under_60_minutes_after_the_twentieth_rejection_in_a_row() {
      assertThat(retryAfterARejection(19, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofMillis(3_599_999));
    }

    @Test
    void counts_the_rejection_in_the_run() {
      assertThat(retryAfterARejection(3, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).rejectionsInARow()).isEqualTo(4);
    }
  }

  @Nested
  @DisplayName("how a rejected request is reported")
  class HowARejectedRequestIsReported {

    @Test
    void the_first_rejection_of_a_run_is_reported_in_full() {
      assertThat(retryAfterARejection(0, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT))
          .isInstanceOf(RetryOfAFailedRequest.RejectionReportedInFull.class);
    }

    @Test
    void a_later_rejection_of_a_run_is_logged_as_a_warning() {
      assertThat(retryAfterARejection(1, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT))
          .isInstanceOf(RetryOfAFailedRequest.RejectionLoggedAsAWarning.class);
    }

    @Test
    void a_later_rejection_of_a_request_the_application_asked_for_is_reported_in_full() {
      RetryOfAFailedRequest retry =
          Retries.retryOfAFailedRequest(
              new FailedRequest(true, 2, 1, true, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT));

      assertThat(retry).isInstanceOf(RetryOfAFailedRequest.RejectionReportedInFull.class);
      assertThat(retry.rejectionsInARow()).isEqualTo(3);
      assertThat(retry.waitBeforeTheNextAttempt()).isEqualTo(Duration.ofMinutes(2));
    }
  }

  @Nested
  @DisplayName("the wait after another failure")
  class WaitAfterAnotherFailure {

    @Test
    void is_at_least_1_second_after_the_first_failed_attempt() {
      assertThat(retryAfterAnotherFailure(1, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void is_under_2_seconds_after_the_first_failed_attempt() {
      assertThat(retryAfterAnotherFailure(1, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofMillis(1_999));
    }

    @Test
    void is_at_least_4_seconds_after_the_third_failed_attempt_in_a_row() {
      assertThat(retryAfterAnotherFailure(3, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofSeconds(4));
    }

    @Test
    void is_under_8_seconds_after_the_third_failed_attempt_in_a_row() {
      assertThat(retryAfterAnotherFailure(3, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofMillis(7_999));
    }

    @Test
    void is_at_least_256_seconds_after_the_ninth_failed_attempt_in_a_row() {
      assertThat(retryAfterAnotherFailure(9, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofSeconds(256));
    }

    @Test
    void is_under_512_seconds_after_the_ninth_failed_attempt_in_a_row() {
      assertThat(retryAfterAnotherFailure(9, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofMillis(511_999));
    }

    @Test
    void is_at_least_256_seconds_after_the_thirtieth_failed_attempt_in_a_row() {
      assertThat(retryAfterAnotherFailure(30, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofSeconds(256));
    }

    @Test
    void is_under_512_seconds_after_the_thirtieth_failed_attempt_in_a_row() {
      assertThat(retryAfterAnotherFailure(30, RANDOM_FRACTION_OF_THE_LONGEST_WAIT).waitBeforeTheNextAttempt())
          .isEqualTo(Duration.ofMillis(511_999));
    }

    @Test
    void is_not_a_rejection() {
      assertThat(retryAfterAnotherFailure(1, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT))
          .isInstanceOf(RetryOfAFailedRequest.AnotherFailure.class);
    }

    @Test
    void leaves_the_count_of_rejections_in_a_row_as_it_was() {
      RetryOfAFailedRequest retry =
          Retries.retryOfAFailedRequest(
              new FailedRequest(false, 3, 4, false, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT));

      assertThat(retry.rejectionsInARow()).isEqualTo(3);
    }
  }

  @Nested
  @DisplayName("the wait after a failed poll")
  class WaitAfterAFailedPoll {

    @Test
    void the_second_rejected_poll_in_a_row_waits_out_the_rejection_wait_when_it_is_longer_than_the_polling_interval() {
      RetryOfAFailedRequest retry =
          Retries.retryOfAFailedPoll(
              new FailedPoll(
                  true, 1, false, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT, Duration.ofSeconds(30)));

      assertThat(retry.waitBeforeTheNextAttempt()).isEqualTo(Duration.ofMinutes(1));
    }

    @Test
    void a_rejected_poll_waits_out_the_polling_interval_when_it_is_longer_than_the_rejection_wait() {
      RetryOfAFailedRequest retry =
          Retries.retryOfAFailedPoll(
              new FailedPoll(
                  true, 0, false, RANDOM_FRACTION_OF_THE_LONGEST_WAIT, Duration.ofMinutes(5)));

      assertThat(retry.waitBeforeTheNextAttempt()).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void the_seventh_rejected_poll_in_a_row_waits_up_to_60_minutes() {
      RetryOfAFailedRequest retry =
          Retries.retryOfAFailedPoll(
              new FailedPoll(
                  true, 6, false, RANDOM_FRACTION_OF_THE_LONGEST_WAIT, Duration.ofMinutes(5)));

      assertThat(retry.waitBeforeTheNextAttempt()).isEqualTo(Duration.ofMillis(3_599_999));
    }

    @Test
    void a_rejected_poll_adds_one_to_the_rejections_in_a_row() {
      RetryOfAFailedRequest retry =
          Retries.retryOfAFailedPoll(
              new FailedPoll(
                  true, 2, false, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT, Duration.ofSeconds(30)));

      assertThat(retry.rejectionsInARow()).isEqualTo(3);
    }

    @Test
    void the_first_rejected_poll_of_a_run_is_reported_in_full() {
      RetryOfAFailedRequest retry =
          Retries.retryOfAFailedPoll(
              new FailedPoll(
                  true, 0, false, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT, Duration.ofSeconds(30)));

      assertThat(retry).isInstanceOf(RetryOfAFailedRequest.RejectionReportedInFull.class);
    }

    @Test
    void a_later_rejected_poll_of_a_run_is_logged_as_a_warning() {
      RetryOfAFailedRequest retry =
          Retries.retryOfAFailedPoll(
              new FailedPoll(
                  true, 1, false, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT, Duration.ofSeconds(30)));

      assertThat(retry).isInstanceOf(RetryOfAFailedRequest.RejectionLoggedAsAWarning.class);
    }

    @Test
    void a_later_rejected_poll_the_application_asked_for_is_reported_in_full() {
      RetryOfAFailedRequest retry =
          Retries.retryOfAFailedPoll(
              new FailedPoll(
                  true, 1, true, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT, Duration.ofSeconds(30)));

      assertThat(retry).isInstanceOf(RetryOfAFailedRequest.RejectionReportedInFull.class);
    }

    @Test
    void a_poll_that_failed_without_being_rejected_is_another_failure() {
      RetryOfAFailedRequest retry =
          Retries.retryOfAFailedPoll(
              new FailedPoll(
                  false, 0, false, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT, Duration.ofSeconds(30)));

      assertThat(retry).isInstanceOf(RetryOfAFailedRequest.AnotherFailure.class);
    }

    @Test
    void a_poll_that_failed_without_being_rejected_waits_out_the_polling_interval() {
      RetryOfAFailedRequest retry =
          Retries.retryOfAFailedPoll(
              new FailedPoll(
                  false, 2, false, RANDOM_FRACTION_OF_THE_LONGEST_WAIT, Duration.ofSeconds(30)));

      assertThat(retry.waitBeforeTheNextAttempt()).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void a_poll_that_failed_without_being_rejected_leaves_the_rejections_in_a_row_as_they_were() {
      RetryOfAFailedRequest retry =
          Retries.retryOfAFailedPoll(
              new FailedPoll(
                  false, 3, false, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT, Duration.ofSeconds(30)));

      assertThat(retry.rejectionsInARow()).isEqualTo(3);
    }
  }

  @Nested
  @DisplayName("the telemetry pause after a rejected report")
  class TelemetryPauseAfterARejectedReport {

    @Test
    void is_at_least_30_seconds_after_the_first_rejected_report() {
      TelemetryPause pause =
          Retries.telemetryPauseAfterARejectedReport(
              new RejectedTelemetryReport(0, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT));

      assertThat(pause.length()).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void is_under_1_minute_after_the_first_rejected_report() {
      TelemetryPause pause =
          Retries.telemetryPauseAfterARejectedReport(
              new RejectedTelemetryReport(0, RANDOM_FRACTION_OF_THE_LONGEST_WAIT));

      assertThat(pause.length()).isEqualTo(Duration.ofMillis(59_999));
    }

    @Test
    void is_at_least_2_minutes_after_the_third_rejected_report_in_a_row() {
      TelemetryPause pause =
          Retries.telemetryPauseAfterARejectedReport(
              new RejectedTelemetryReport(2, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT));

      assertThat(pause.length()).isEqualTo(Duration.ofMinutes(2));
    }

    @Test
    void is_under_60_minutes_after_the_twentieth_rejected_report_in_a_row() {
      TelemetryPause pause =
          Retries.telemetryPauseAfterARejectedReport(
              new RejectedTelemetryReport(19, RANDOM_FRACTION_OF_THE_LONGEST_WAIT));

      assertThat(pause.length()).isEqualTo(Duration.ofMillis(3_599_999));
    }

    @Test
    void counts_the_rejected_report_in_the_run() {
      TelemetryPause pause =
          Retries.telemetryPauseAfterARejectedReport(
              new RejectedTelemetryReport(2, RANDOM_FRACTION_OF_THE_SHORTEST_WAIT));

      assertThat(pause.rejectedReportsInARow()).isEqualTo(3);
    }
  }

  @Nested
  @DisplayName("waitInWords")
  class WaitInWords {

    @Test
    void names_a_wait_under_a_minute_in_whole_seconds() {
      assertThat(Retries.waitInWords(Duration.ofMillis(43_200))).isEqualTo("43 seconds");
    }

    @Test
    void names_a_wait_of_one_second_in_the_singular() {
      assertThat(Retries.waitInWords(Duration.ofSeconds(1))).isEqualTo("1 second");
    }

    @Test
    void names_a_wait_that_rounds_up_to_sixty_seconds_as_a_minute() {
      assertThat(Retries.waitInWords(Duration.ofMillis(59_999))).isEqualTo("1 minute");
    }

    @Test
    void names_a_wait_of_a_minute_in_the_singular() {
      assertThat(Retries.waitInWords(Duration.ofMinutes(1))).isEqualTo("1 minute");
    }

    @Test
    void names_a_longer_wait_in_whole_minutes() {
      assertThat(Retries.waitInWords(Duration.ofMinutes(45))).isEqualTo("45 minutes");
    }
  }
}
