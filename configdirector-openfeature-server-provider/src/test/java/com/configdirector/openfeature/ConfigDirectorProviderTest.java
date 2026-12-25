package com.configdirector.openfeature;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.configdirector.ClientOptions;
import com.configdirector.ConfigDirectorClient;
import com.configdirector.ConnectionMode;
import com.configdirector.ConnectionOptions;
import com.configdirector.internal.Sleeper;
import com.configdirector.internal.client.ProviderTestClients;
import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.ErrorCode;
import dev.openfeature.sdk.EvaluationContext;
import dev.openfeature.sdk.EventDetails;
import dev.openfeature.sdk.FlagEvaluationDetails;
import dev.openfeature.sdk.Hook;
import dev.openfeature.sdk.HookContext;
import dev.openfeature.sdk.ImmutableContext;
import dev.openfeature.sdk.ImmutableStructure;
import dev.openfeature.sdk.ImmutableTrackingEventDetails;
import dev.openfeature.sdk.MutableTrackingEventDetails;
import dev.openfeature.sdk.OpenFeatureAPI;
import dev.openfeature.sdk.ProviderState;
import dev.openfeature.sdk.Reason;
import dev.openfeature.sdk.Value;
import dev.openfeature.sdk.exceptions.OpenFeatureError;
import dev.openfeature.sdk.exceptions.ProviderNotReadyError;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class ConfigDirectorProviderTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);
  private static final Duration WINDOW_FOR_AN_EARLY_READY = Duration.ofMillis(300);
  private static final double RANDOM_FRACTION_OF_THE_SHORTEST_WAIT = 0;

  private FakeConfigDirectorServer server;
  private OpenFeatureAPI api;

  @BeforeEach
  void setUp() {
    server = FakeConfigDirectorServer.start();
    api = OpenFeatureAPI.createIsolated();
  }

  @AfterEach
  void tearDown() {
    api.shutdown();
    server.close();
  }

  private static String quote(String text) {
    return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
  }

  private static String bundleOf(String... configs) {
    return "{\"timestamp\":\"t1\",\"configs\":{" + String.join(",", configs) + "}}";
  }

  private static String deltaOf(String... configs) {
    return "{\"kind\":\"delta\",\"timestamp\":\"t2\",\"configs\":{" + String.join(",", configs) + "}}";
  }

  private static String config(String key, String type, String value) {
    return config(key, type, value, "");
  }

  private static String config(String key, String type, String value, String rules) {
    return quote(key)
        + ":{\"id\":"
        + quote("id-" + key)
        + ",\"key\":"
        + quote(key)
        + ",\"type\":"
        + quote(type)
        + ",\"target\":{\"defaultValue\":"
        + quote(value)
        + ",\"defaultValueId\":"
        + quote("dv-" + key)
        + ",\"rules\":["
        + rules
        + "]}}";
  }

  private static String experiment(String key, String rules) {
    return quote(key)
        + ":{\"id\":"
        + quote("id-" + key)
        + ",\"key\":"
        + quote(key)
        + ",\"type\":\"string\",\"variations\":["
        + "{\"id\":\"control-id\",\"name\":\"control\",\"value\":\"Start\"},"
        + "{\"id\":\"treatment-id\",\"name\":\"treatment\",\"value\":\"Try\"},"
        + "{\"id\":\"unnamed-id\",\"name\":null,\"value\":\"Go\"}],"
        + "\"target\":{\"defaultValue\":\"Start\",\"defaultValueId\":\"value-id-start\","
        + "\"defaultVariationId\":\"control-id\",\"rules\":["
        + rules
        + "]}}";
  }

  private static String everyoneServed(String variationId, String value, String valueId) {
    return "{\"id\":\"rollout-rule\",\"type\":\"percentage\",\"order\":1,\"percentages\":["
        + "{\"id\":\"everyone-share\",\"percentage\":100,\"value\":"
        + quote(value)
        + ",\"valueId\":"
        + quote(valueId)
        + ",\"variationId\":"
        + quote(variationId)
        + "}]}";
  }

  private static String rule(String attribute, String trait, String target, String value) {
    return "{\"id\":\"r1\",\"type\":\"conditional\",\"order\":1,\"target\":\"value\",\"value\":"
        + quote(value)
        + ",\"valueId\":\"rule-value\",\"conditions\":[{\"id\":\"c1\",\"attribute\":"
        + quote(attribute)
        + ",\"operator\":\"=\",\"targetType\":\"text\",\"targetValues\":["
        + quote(target)
        + "],\"trait\":"
        + (trait == null ? "null" : quote(trait))
        + "}]}";
  }

  private static String newCheckoutForAna() {
    return config("new-checkout", "boolean", "false", rule("identifier", null, "ana", "true"));
  }

  private static String expressPayRequiringNewCheckout() {
    return "\"express-pay\":{\"id\":\"id-express-pay\",\"key\":\"express-pay\",\"type\":\"boolean\","
        + "\"variations\":[],\"target\":{\"defaultValue\":\"true\","
        + "\"defaultValueId\":\"value-id-express-pay-enabled\",\"prerequisites\":["
        + "{\"configId\":\"id-new-checkout\",\"operator\":\"is one of\",\"targetValues\":[\"true\"]}],"
        + "\"prerequisitesNotMetValue\":\"false\","
        + "\"prerequisitesNotMetValueId\":\"value-id-express-pay-not-met\",\"rules\":[]}}";
  }

  private Consumer<ClientOptions> connectingToTheServer(Duration timeout) {
    String url = server.url();
    return options -> options.connection(connection -> connection.url(url).timeout(timeout));
  }

  private ConfigDirectorProvider provider(Duration timeout) {
    return new ConfigDirectorProvider("sdk-key", connectingToTheServer(timeout));
  }

  private ConfigDirectorProvider provider(Duration timeout, Executor readinessCheckExecutor) {
    return new ConfigDirectorProvider(
        "sdk-key", connectingToTheServer(timeout), readinessCheckExecutor);
  }

  private ConfigDirectorProvider providerWaitingOn(Sleeper sleeper) {
    ConfigDirectorClient client =
        ProviderTestClients.clientWaitingOn(
            sleeper,
            RANDOM_FRACTION_OF_THE_SHORTEST_WAIT,
            ConnectionOptions.builder().url(server.url()).timeout(TIMEOUT).build(),
            LoggerFactory.getLogger(ConfigDirectorProviderTest.class));
    return new ConfigDirectorProvider(client, readinessCheck -> new Thread(readinessCheck).start());
  }

  private Client clientServing(String bundle) {
    server.send(bundle);
    api.setProviderAndWait(provider(TIMEOUT));
    return api.getClient();
  }

  private static boolean countedDownWithin(CountDownLatch latch, Duration timeout) {
    try {
      return latch.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  @Test
  void resolves_each_flag_type_once_the_provider_is_ready() throws InterruptedException {
    Client client =
        clientServing(
            bundleOf(
                config("show-banner", "boolean", "true"),
                config("greeting", "string", "Bye"),
                config("max-items", "integer", "42"),
                config("rate", "float", "1.5"),
                config("settings", "json", "{\"theme\":\"dark\",\"sizes\":[1,2.5],\"extra\":null}"),
                config("tags", "json", "[\"a\",\"b\"]")));

    assertThat(client.getBooleanValue("show-banner", false)).isTrue();
    assertThat(client.getStringValue("greeting", "Hello")).isEqualTo("Bye");
    assertThat(client.getIntegerValue("max-items", 0)).isEqualTo(42);
    assertThat(client.getDoubleValue("rate", 0.0)).isEqualTo(1.5);

    Value settings = client.getObjectValue("settings", new Value(new ImmutableStructure()));
    assertThat(settings.asStructure().getValue("theme").asString()).isEqualTo("dark");
    assertThat(settings.asStructure().getValue("sizes").asList())
        .containsExactly(new Value(1), new Value(2.5));
    assertThat(settings.asStructure().getValue("extra").isNull()).isTrue();

    Value tags = client.getObjectValue("tags", new Value(List.<Value>of()));
    assertThat(tags.asList()).containsExactly(new Value("a"), new Value("b"));

    assertThat(server.nextStreamRequest().body()).contains("\"serverSdkKey\":\"sdk-key\"");
  }

  @Test
  void reports_a_match_with_the_value_id_as_the_variant() {
    Client client = clientServing(bundleOf(config("greeting", "string", "Bye")));

    FlagEvaluationDetails<String> details = client.getStringDetails("greeting", "Hello");

    assertThat(details.getValue()).isEqualTo("Bye");
    assertThat(details.getReason()).isEqualTo(Reason.TARGETING_MATCH.toString());
    assertThat(details.getVariant()).isEqualTo("dv-greeting");
    assertThat(details.getErrorCode()).isNull();
  }

  @Test
  void reports_the_variation_name_as_the_variant_on_an_experiment() {
    Client client =
        clientServing(
            bundleOf(experiment("checkout", everyoneServed("treatment-id", "Try", "value-id-try"))));

    FlagEvaluationDetails<String> details =
        client.getStringDetails("checkout", "Hello", new ImmutableContext("user-1"));

    assertThat(details.getValue()).isEqualTo("Try");
    assertThat(details.getVariant()).isEqualTo("treatment");
    assertThat(details.getReason()).isEqualTo(Reason.TARGETING_MATCH.toString());
    assertThat(details.getErrorCode()).isNull();
  }

  @Test
  void reports_the_value_id_as_the_variant_for_an_unnamed_variation() {
    Client client =
        clientServing(
            bundleOf(experiment("checkout", everyoneServed("unnamed-id", "Go", "value-id-go"))));

    FlagEvaluationDetails<String> details =
        client.getStringDetails("checkout", "Hello", new ImmutableContext("user-1"));

    assertThat(details.getValue()).isEqualTo("Go");
    assertThat(details.getVariant()).isEqualTo("value-id-go");
    assertThat(details.getReason()).isEqualTo(Reason.TARGETING_MATCH.toString());
  }

  @Test
  void resolves_a_skipped_rollout_as_default_with_the_default_targeting_rule_variation_name() {
    Client client =
        clientServing(
            bundleOf(experiment("checkout", everyoneServed("treatment-id", "Try", "value-id-try"))));

    FlagEvaluationDetails<String> details =
        client.getStringDetails("checkout", "Hello", new ImmutableContext());

    assertThat(details.getValue()).isEqualTo("Start");
    assertThat(details.getVariant()).isEqualTo("control");
    assertThat(details.getReason()).isEqualTo(Reason.DEFAULT.toString());
    assertThat(details.getErrorCode()).isNull();
  }

  @Test
  void resolves_a_skipped_flag_rollout_as_default_with_the_value_id_as_the_variant() {
    String flagWithARollout =
        config(
            "new-checkout",
            "boolean",
            "false",
            "{\"id\":\"rollout-rule\",\"type\":\"percentage\",\"order\":1,\"percentages\":["
                + "{\"id\":\"on-share\",\"percentage\":100,\"value\":\"true\","
                + "\"valueId\":\"value-id-true\"}]}");
    Client client = clientServing(bundleOf(flagWithARollout));

    FlagEvaluationDetails<Boolean> details =
        client.getBooleanDetails("new-checkout", true, new ImmutableContext());

    assertThat(details.getValue()).isFalse();
    assertThat(details.getVariant()).isEqualTo("dv-new-checkout");
    assertThat(details.getReason()).isEqualTo(Reason.DEFAULT.toString());
  }

  @Test
  void resolves_a_context_that_fails_a_prerequisite_to_the_not_met_value_as_default() {
    Client client =
        clientServing(bundleOf(newCheckoutForAna(), expressPayRequiringNewCheckout()));

    FlagEvaluationDetails<Boolean> details =
        client.getBooleanDetails("express-pay", true, new ImmutableContext("cleo"));

    assertThat(details.getValue()).isFalse();
    assertThat(details.getVariant()).isEqualTo("value-id-express-pay-not-met");
    assertThat(details.getReason()).isEqualTo(Reason.DEFAULT.toString());
    assertThat(details.getErrorCode()).isNull();
  }

  @Test
  void resolves_a_context_that_meets_a_prerequisite_to_the_value_the_targeting_rules_serve() {
    Client client =
        clientServing(bundleOf(newCheckoutForAna(), expressPayRequiringNewCheckout()));

    FlagEvaluationDetails<Boolean> details =
        client.getBooleanDetails("express-pay", false, new ImmutableContext("ana"));

    assertThat(details.getValue()).isTrue();
    assertThat(details.getVariant()).isEqualTo("value-id-express-pay-enabled");
    assertThat(details.getReason()).isEqualTo(Reason.TARGETING_MATCH.toString());
    assertThat(details.getErrorCode()).isNull();
  }

  @Test
  void reports_the_rule_share_and_variation_of_a_rollout_on_the_evaluation_events()
      throws InterruptedException {
    Client client =
        clientServing(
            bundleOf(experiment("checkout", everyoneServed("treatment-id", "Try", "value-id-try"))));

    client.getStringValue("checkout", "Hello", new ImmutableContext("user-1"));
    api.shutdown();

    assertThat(server.nextTelemetryRequest().body())
        .contains("\"ruleId\":\"rollout-rule\"")
        .contains("\"shareId\":\"everyone-share\"")
        .contains("\"variationId\":\"treatment-id\"");
  }

  @Test
  void returns_the_default_with_flag_not_found_for_a_config_the_server_did_not_send() {
    Client client = clientServing(bundleOf());

    FlagEvaluationDetails<Boolean> details = client.getBooleanDetails("missing-flag", true);

    assertThat(details.getValue()).isTrue();
    assertThat(details.getReason()).isEqualTo(Reason.ERROR.toString());
    assertThat(details.getErrorCode()).isEqualTo(ErrorCode.FLAG_NOT_FOUND);
    assertThat(client.getStringValue("missing-flag", "fallback")).isEqualTo("fallback");
    assertThat(client.getIntegerValue("missing-flag", 7)).isEqualTo(7);
  }

  @Test
  void returns_the_default_with_type_mismatch_for_a_value_of_another_type() {
    Client client = clientServing(bundleOf(config("greeting", "string", "Bye")));

    FlagEvaluationDetails<Integer> number = client.getIntegerDetails("greeting", 7);
    FlagEvaluationDetails<Value> object =
        client.getObjectDetails("greeting", new Value(new ImmutableStructure()));

    assertThat(number.getValue()).isEqualTo(7);
    assertThat(number.getErrorCode()).isEqualTo(ErrorCode.TYPE_MISMATCH);
    assertThat(number.getErrorMessage()).contains("greeting").contains("invalid-number");
    assertThat(object.getErrorCode()).isEqualTo(ErrorCode.TYPE_MISMATCH);
  }

  @Test
  void runs_an_after_hook_that_sees_targeting_match_and_the_value_id_for_a_served_value() {
    Client client = clientServing(bundleOf(config("show-banner", "boolean", "true")));
    RecordingHook hook = new RecordingHook();
    client.addHooks(hook);

    client.getBooleanValue("show-banner", false);

    assertThat(hook.afterDetails)
        .singleElement()
        .satisfies(
            details -> {
              assertThat(details.getReason()).isEqualTo(Reason.TARGETING_MATCH.toString());
              assertThat(details.getVariant()).isEqualTo("dv-show-banner");
            });
  }

  @Test
  void runs_an_error_hook_that_sees_flag_not_found_for_a_config_that_does_not_exist() {
    Client client = clientServing(bundleOf());
    RecordingHook hook = new RecordingHook();
    client.addHooks(hook);

    client.getBooleanValue("missing-flag", false);

    assertThat(hook.errors)
        .singleElement()
        .isInstanceOfSatisfying(
            OpenFeatureError.class,
            error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.FLAG_NOT_FOUND));
  }

  @Test
  void returns_the_same_object_default_it_was_given() {
    server.send(bundleOf());
    ConfigDirectorProvider provider = provider(TIMEOUT);
    api.setProviderAndWait(provider);
    Value defaultValue =
        new Value(new ImmutableStructure(Map.of("since", new Value(Instant.parse("2026-01-01T00:00:00Z")))));

    assertThat(provider.getObjectEvaluation("missing-flag", defaultValue, null).getValue())
        .isSameAs(defaultValue);
  }

  @Test
  void resolves_long_values_beyond_the_range_a_double_holds_exactly() {
    Client client = clientServing(bundleOf(config("big", "integer", "9007199254740993")));

    assertThat(client.getLongValue("big", 0L)).isEqualTo(9007199254740993L);
  }

  @Test
  void keeps_a_whole_number_too_large_for_an_integer_as_a_long_inside_an_object() {
    Client client = clientServing(bundleOf(config("limits", "json", "{\"max\":9007199254740993}")));

    Value limits = client.getObjectValue("limits", new Value(new ImmutableStructure()));

    assertThat(limits.asStructure().getValue("max").asObject()).isEqualTo(9007199254740993L);
  }

  @Test
  void maps_the_targeting_key_name_and_traits_onto_the_context_rules_are_evaluated_against() {
    Client client =
        clientServing(
            bundleOf(
                config("by-id", "string", "default", rule("identifier", null, "user-1", "matched")),
                config("by-name", "string", "default", rule("name", null, "Ada Lovelace", "matched")),
                config("by-trait", "string", "default", rule("traits", "/region", "EU", "matched"))));

    EvaluationContext matching =
        new ImmutableContext(
            "user-1",
            Map.of(
                "name", new Value("Ada Lovelace"),
                "traits", new Value(new ImmutableStructure(Map.of("region", new Value("EU"))))));
    EvaluationContext other = new ImmutableContext("user-2");

    assertThat(client.getStringValue("by-id", "x", matching)).isEqualTo("matched");
    assertThat(client.getStringValue("by-name", "x", matching)).isEqualTo("matched");
    assertThat(client.getStringValue("by-trait", "x", matching)).isEqualTo("matched");
    assertThat(client.getStringDetails("by-id", "x", matching).getVariant()).isEqualTo("rule-value");
    assertThat(client.getStringValue("by-id", "x", other)).isEqualTo("default");
    assertThat(client.getStringValue("by-name", "x", other)).isEqualTo("default");
    assertThat(client.getStringValue("by-trait", "x", other)).isEqualTo("default");
  }

  @Test
  void falls_back_to_the_id_attribute_when_there_is_no_targeting_key() {
    Client client =
        clientServing(
            bundleOf(config("by-id", "string", "default", rule("identifier", null, "42", "matched"))));

    EvaluationContext withId = new ImmutableContext(Map.of("id", new Value(42)));
    EvaluationContext withBoth = new ImmutableContext("user-1", Map.of("id", new Value(42)));

    assertThat(client.getStringValue("by-id", "x", withId)).isEqualTo("matched");
    assertThat(client.getStringValue("by-id", "x", withBoth)).isEqualTo("default");
  }

  @Test
  void maps_a_top_level_kind_onto_the_context_kind() {
    Client client =
        clientServing(
            bundleOf(config("by-kind", "string", "default", rule("kind", null, "device", "matched"))));

    EvaluationContext device = new ImmutableContext("42", Map.of("kind", new Value("device")));
    EvaluationContext user = new ImmutableContext("42", Map.of("kind", new Value("user")));
    EvaluationContext omitted = new ImmutableContext("42");

    assertThat(client.getStringValue("by-kind", "x", device)).isEqualTo("matched");
    assertThat(client.getStringValue("by-kind", "x", user)).isEqualTo("default");
    assertThat(client.getStringValue("by-kind", "x", omitted)).isEqualTo("default");
  }

  @Test
  void treats_a_kind_inside_traits_as_an_ordinary_trait() {
    Client client =
        clientServing(
            bundleOf(
                config("by-kind", "string", "default", rule("kind", null, "device", "matched")),
                config("by-trait", "string", "default", rule("traits", "/kind", "device", "matched"))));

    EvaluationContext traitOnly =
        new ImmutableContext(
            "42",
            Map.of("traits", new Value(new ImmutableStructure(Map.of("kind", new Value("device"))))));

    assertThat(client.getStringValue("by-kind", "x", traitOnly)).isEqualTo("default");
    assertThat(client.getStringValue("by-trait", "x", traitOnly)).isEqualTo("matched");
  }

  @Test
  void resolves_a_context_with_an_invalid_kind_successfully_to_the_value_for_no_context() {
    Client client =
        clientServing(
            bundleOf(config("by-id", "string", "default", rule("identifier", null, "user-1", "matched"))));

    FlagEvaluationDetails<String> withoutContext = client.getStringDetails("by-id", "x");
    FlagEvaluationDetails<String> withInvalidKind =
        client.getStringDetails(
            "by-id", "x", new ImmutableContext("user-1", Map.of("kind", new Value("Device"))));

    assertThat(withInvalidKind.getValue()).isEqualTo("default").isEqualTo(withoutContext.getValue());
    assertThat(withInvalidKind.getReason()).isEqualTo(withoutContext.getReason());
    assertThat(withInvalidKind.getVariant()).isEqualTo(withoutContext.getVariant());
    assertThat(withInvalidKind.getErrorCode()).isNull();
  }

  @Test
  void ignores_a_context_whose_kind_is_not_text_and_logs_its_type_and_text() {
    ch.qos.logback.classic.Logger logger =
        (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("provider-kinds-under-test");
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      server.send(
          bundleOf(config("by-id", "string", "default", rule("identifier", null, "user-1", "matched"))));
      String url = server.url();
      api.setProviderAndWait(
          new ConfigDirectorProvider(
              "sdk-key",
              options ->
                  options
                      .logger(logger)
                      .connection(connection -> connection.url(url).timeout(TIMEOUT))));
      Client client = api.getClient();

      List<Value> kinds =
          List.of(
              new Value(42),
              new Value(true),
              new Value(new ImmutableStructure(Map.of("a", new Value(1)))),
              new Value(List.of(new Value("device"))));
      for (Value kind : kinds) {
        FlagEvaluationDetails<String> details =
            client.getStringDetails(
                "by-id", "x", new ImmutableContext("user-1", Map.of("kind", kind)));
        assertThat(details.getValue()).isEqualTo("default");
        assertThat(details.getErrorCode()).isNull();
      }

      assertThat(
              appender.list.stream()
                  .filter(event -> event.getLevel() == Level.ERROR)
                  .map(ILoggingEvent::getFormattedMessage))
          .hasSize(4)
          .anyMatch(message -> message.contains("invalid kind 'number:42'"))
          .anyMatch(message -> message.contains("invalid kind 'boolean:true'"))
          .anyMatch(message -> message.contains("invalid kind 'structure:{a=1}'"))
          .anyMatch(message -> message.contains("invalid kind 'list:[device]'"));
    } finally {
      logger.detachAppender(appender);
    }
  }

  @Test
  void treats_a_null_kind_as_omitted() {
    Client client =
        clientServing(
            bundleOf(config("by-id", "string", "default", rule("identifier", null, "user-1", "matched"))));

    assertThat(
            client.getStringValue(
                "by-id", "x", new ImmutableContext("user-1", Map.of("kind", new Value()))))
        .isEqualTo("matched");
  }

  @Test
  void keeps_an_anonymous_context_out_of_the_reported_telemetry() throws InterruptedException {
    Client client = clientServing(bundleOf(config("greeting", "string", "Bye")));

    client.getStringValue("greeting", "x", new ImmutableContext("known-user"));
    client.getStringValue(
        "greeting", "x", new ImmutableContext("hidden-user", Map.of("anonymous", new Value(true))));
    api.shutdown();

    assertThat(server.nextTelemetryRequest().body())
        .contains("known-user")
        .doesNotContain("hidden-user");
  }

  @Test
  void identifies_itself_as_the_provider_when_connecting() throws InterruptedException {
    clientServing(bundleOf(config("greeting", "string", "Bye")));

    FakeConfigDirectorServer.Request request = server.nextStreamRequest();

    assertThat(request.userAgent()).matches("java-openfeature-server-provider/\\S+");
    assertThat(request.body())
        .contains("\"sdkName\":\"java-openfeature-server-provider\"")
        .containsPattern("\"sdkVersion\":\"[^\"]+\"");
  }

  @Test
  void identifies_itself_as_the_provider_when_reporting_telemetry() throws InterruptedException {
    Client client = clientServing(bundleOf(config("greeting", "string", "Bye")));

    client.getStringValue("greeting", "x", new ImmutableContext("known-user"));
    api.shutdown();

    FakeConfigDirectorServer.Request request = server.nextTelemetryRequest();

    assertThat(request.userAgent()).matches("java-openfeature-server-provider/\\S+");
    assertThat(request.body()).contains("\"sdkName\":\"java-openfeature-server-provider\"");
  }

  @Test
  void forwards_a_tracking_event_with_its_context_value_and_details() throws InterruptedException {
    Client client = clientServing(bundleOf());

    client.track(
        "checkout-completed",
        new ImmutableContext("user-1"),
        new MutableTrackingEventDetails(49.9).add("plan", "pro"));
    api.shutdown();

    assertThat(server.nextTelemetryRequest().body())
        .contains(
            "\"trackedEvents\":[{\"name\":\"checkout-completed\",\"contextKind\":\"user\","
                + "\"contextIdentifier\":\"user-1\",\"value\":49.9,"
                + "\"details\":{\"plan\":\"pro\"},\"happenedAt\":\"");
  }

  @Test
  void forwards_a_tracking_event_without_a_context_or_details_with_only_its_name()
      throws InterruptedException {
    Client client = clientServing(bundleOf());

    client.track("nightly-import-finished");
    api.shutdown();

    assertThat(server.nextTelemetryRequest().body())
        .contains("\"trackedEvents\":[{\"name\":\"nightly-import-finished\",\"happenedAt\":\"");
  }

  @Test
  void forwards_a_tracking_event_with_a_value_and_no_other_details_without_details()
      throws InterruptedException {
    Client client = clientServing(bundleOf());

    client.track("nightly-import-finished", new MutableTrackingEventDetails(3));
    api.shutdown();

    assertThat(server.nextTelemetryRequest().body())
        .contains(
            "\"trackedEvents\":[{\"name\":\"nightly-import-finished\",\"value\":3,"
                + "\"happenedAt\":\"");
  }

  @Test
  void forwards_a_tracking_event_for_the_evaluation_context_set_on_the_api()
      throws InterruptedException {
    Client client = clientServing(bundleOf());
    api.setEvaluationContext(new ImmutableContext("user-from-the-api"));

    client.track("checkout-completed");
    api.shutdown();

    assertThat(server.nextTelemetryRequest().body())
        .contains("\"contextIdentifier\":\"user-from-the-api\"");
  }

  @Test
  void forwards_the_kind_of_the_evaluation_context_of_a_tracking_event()
      throws InterruptedException {
    Client client = clientServing(bundleOf());

    client.track(
        "seat-added", new ImmutableContext("acme", Map.of("kind", new Value("organization"))));
    api.shutdown();

    assertThat(server.nextTelemetryRequest().body())
        .contains("\"contextKind\":\"organization\",\"contextIdentifier\":\"acme\"");
  }

  @Test
  void withholds_the_targeting_key_of_an_anonymous_evaluation_context_from_a_tracking_event()
      throws InterruptedException {
    Client client = clientServing(bundleOf());

    client.track(
        "checkout-completed",
        new ImmutableContext("hidden-user", Map.of("anonymous", new Value(true))));
    api.shutdown();

    assertThat(server.nextTelemetryRequest().body())
        .contains("\"trackedEvents\":[{\"name\":\"checkout-completed\",\"happenedAt\":\"")
        .doesNotContain("hidden-user");
  }

  @Test
  void forwards_a_details_attribute_named_value_as_a_detail() throws InterruptedException {
    Client client = clientServing(bundleOf());

    client.track(
        "checkout-completed", new MutableTrackingEventDetails(5).add("value", "not-the-number"));
    api.shutdown();

    assertThat(server.nextTelemetryRequest().body())
        .contains("\"value\":5,\"details\":{\"value\":\"not-the-number\"},");
  }

  @Test
  void forwards_every_type_of_tracking_event_detail() throws InterruptedException {
    Client client = clientServing(bundleOf());

    client.track(
        "checkout-completed",
        new ImmutableTrackingEventDetails(
            49.9,
            Map.of(
                "plan", new Value("pro"),
                "seats", new Value(3),
                "ratio", new Value(0.5),
                "trial", new Value(false),
                "at", new Value(Instant.parse("2026-11-06T10:00:00Z")),
                "items", new Value(List.of(new Value("book"))),
                "cart", new Value(new ImmutableStructure(Map.of("id", new Value("c-1")))))));
    api.shutdown();

    assertThat(server.nextTelemetryRequest().body())
        .contains("\"plan\":\"pro\"")
        .contains("\"seats\":3")
        .contains("\"ratio\":0.5")
        .contains("\"trial\":false")
        .contains("\"at\":\"2026-11-06T10:00:00Z\"")
        .contains("\"items\":[\"book\"]")
        .contains("\"cart\":{\"id\":\"c-1\"}");
  }

  @Test
  void forwards_a_tracking_event_without_details_that_hold_themselves_and_logs_a_warning()
      throws InterruptedException {
    ch.qos.logback.classic.Logger logger =
        (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("provider-tracking-under-test");
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      server.send(bundleOf());
      String url = server.url();
      api.setProviderAndWait(
          new ConfigDirectorProvider(
              "sdk-key",
              options ->
                  options
                      .logger(logger)
                      .connection(connection -> connection.url(url).timeout(TIMEOUT))));
      MutableTrackingEventDetails details = new MutableTrackingEventDetails(49.9);
      details.add("self", details);

      api.getClient().track("checkout-completed", details);
      api.shutdown();

      assertThat(server.nextTelemetryRequest().body())
          .contains(
              "\"trackedEvents\":[{\"name\":\"checkout-completed\",\"value\":49.9,"
                  + "\"happenedAt\":\"");
      assertThat(appender.list.stream().filter(event -> event.getLevel() == Level.WARN)).hasSize(1);
    } finally {
      logger.detachAppender(appender);
    }
  }

  @Test
  void sends_nothing_for_a_tracking_event_on_an_offline_provider() {
    api.setProviderAndWait(
        new ConfigDirectorProvider(
            options -> options.connection(connection -> connection.mode(ConnectionMode.OFFLINE))));

    api.getClient().track("checkout-completed");
    api.shutdown();

    assertThat(server.requestCount()).isZero();
  }

  @Test
  void emits_configuration_changed_with_the_keys_an_update_carried() {
    List<EventDetails> changes = new CopyOnWriteArrayList<>();
    api.onProviderConfigurationChanged(changes::add);
    Client client = clientServing(bundleOf(config("greeting", "string", "Bye")));

    server.send(deltaOf(config("greeting", "string", "Ciao")));

    await()
        .atMost(TIMEOUT)
        .untilAsserted(
            () ->
                assertThat(changes)
                    .extracting(EventDetails::getFlagsChanged)
                    .contains(List.of("greeting")));
    await()
        .atMost(TIMEOUT)
        .untilAsserted(
            () -> assertThat(client.getStringValue("greeting", "Hello")).isEqualTo("Ciao"));
  }

  @Test
  void emits_configuration_changed_with_a_flag_whose_prerequisite_config_an_update_carried() {
    List<EventDetails> changes = new CopyOnWriteArrayList<>();
    api.onProviderConfigurationChanged(changes::add);
    Client client =
        clientServing(
            bundleOf(
                newCheckoutForAna(),
                expressPayRequiringNewCheckout(),
                config("greeting", "string", "Bye")));

    server.send(deltaOf(config("new-checkout", "boolean", "true")));

    await()
        .atMost(TIMEOUT)
        .untilAsserted(
            () ->
                assertThat(changes)
                    .extracting(EventDetails::getFlagsChanged)
                    .contains(List.of("express-pay", "new-checkout")));
    assertThat(client.getBooleanValue("express-pay", false, new ImmutableContext("cleo"))).isTrue();
  }

  @Test
  void emits_configuration_changed_with_removed_keys_after_the_keys_an_update_carried() {
    List<EventDetails> changes = new CopyOnWriteArrayList<>();
    api.onProviderConfigurationChanged(changes::add);
    Client client =
        clientServing(
            bundleOf(config("greeting", "string", "Bye"), config("farewell", "string", "Ciao")));

    server.send(bundleOf(config("greeting", "string", "Hi")));

    await()
        .atMost(TIMEOUT)
        .untilAsserted(
            () ->
                assertThat(changes)
                    .extracting(EventDetails::getFlagsChanged)
                    .contains(List.of("greeting", "farewell")));
    assertThat(client.getStringValue("farewell", "Hello")).isEqualTo("Hello");
  }

  @Test
  void fails_to_initialize_when_no_config_arrives_within_the_timeout() {
    List<EventDetails> errors = new CopyOnWriteArrayList<>();
    List<EventDetails> changes = new CopyOnWriteArrayList<>();
    api.onProviderError(errors::add);
    api.onProviderConfigurationChanged(changes::add);
    Client client = api.getClient();

    Throwable failure =
        catchThrowable(() -> api.setProviderAndWait(provider(Duration.ofMillis(200))));
    ProviderState state = client.getProviderState();
    FlagEvaluationDetails<Boolean> details = client.getBooleanDetails("show-banner", false);

    server.send(bundleOf(config("show-banner", "boolean", "true")));
    await().atMost(TIMEOUT).until(() -> !changes.isEmpty());

    assertThat(failure).isInstanceOf(ProviderNotReadyError.class);
    assertThat(state).isEqualTo(ProviderState.ERROR);
    assertThat(details.getValue()).isFalse();
    assertThat(details.getErrorCode()).isEqualTo(ErrorCode.PROVIDER_NOT_READY);
    assertThat(errors).hasSize(1);
  }

  @Test
  void fails_to_initialize_when_the_sdk_key_is_rejected() {
    server.send(bundleOf(config("show-banner", "boolean", "true")));
    server.rejectTheSdkKey();
    Client client = api.getClient();

    Throwable failure = catchThrowable(() -> api.setProviderAndWait(provider(TIMEOUT)));
    FlagEvaluationDetails<Boolean> details = client.getBooleanDetails("show-banner", false);

    assertThat(failure).isInstanceOf(ProviderNotReadyError.class);
    assertThat(client.getProviderState()).isEqualTo(ProviderState.ERROR);
    assertThat(details.getValue()).isFalse();
    assertThat(details.getErrorCode()).isEqualTo(ErrorCode.PROVIDER_NOT_READY);
  }

  @Test
  void reports_ready_once_when_a_retry_is_accepted_after_configdirector_rejected_the_sdk_key() {
    List<EventDetails> ready = new CopyOnWriteArrayList<>();
    api.onProviderReady(ready::add);
    server.send(bundleOf(config("show-banner", "boolean", "true")));
    server.rejectTheSdkKey();
    ManualSleeper sleeper = new ManualSleeper();
    Client client = api.getClient();
    Throwable failure =
        catchThrowable(() -> api.setProviderAndWait(providerWaitingOn(sleeper)));
    ProviderState stateAfterTheRejection = client.getProviderState();

    server.acceptTheSdkKey();
    sleeper.letTheNextWaitElapse();

    await().atMost(TIMEOUT).until(() -> client.getBooleanValue("show-banner", false));
    assertThat(failure).isInstanceOf(ProviderNotReadyError.class);
    assertThat(stateAfterTheRejection).isEqualTo(ProviderState.ERROR);
    assertThat(ready).hasSize(1);
    assertThat(client.getProviderState()).isEqualTo(ProviderState.READY);
  }

  @Test
  void reports_ready_once_when_config_arrives_after_a_failed_initialization() {
    List<EventDetails> ready = new CopyOnWriteArrayList<>();
    List<EventDetails> changes = new CopyOnWriteArrayList<>();
    api.onProviderReady(ready::add);
    api.onProviderConfigurationChanged(changes::add);
    Client client = api.getClient();
    Throwable failure =
        catchThrowable(() -> api.setProviderAndWait(provider(Duration.ofMillis(200))));

    server.send(bundleOf(config("show-banner", "boolean", "true")));
    await().atMost(TIMEOUT).until(() -> !ready.isEmpty());
    server.send(deltaOf(config("greeting", "string", "Ciao")));
    await().atMost(TIMEOUT).until(() -> changes.size() == 2);

    assertThat(failure).isInstanceOf(ProviderNotReadyError.class);
    assertThat(ready).hasSize(1);
    assertThat(client.getProviderState()).isEqualTo(ProviderState.READY);
    assertThat(client.getBooleanValue("show-banner", false)).isTrue();
  }

  @Test
  void reports_ready_when_config_arrives_while_open_feature_records_the_failure() {
    List<EventDetails> errors = new CopyOnWriteArrayList<>();
    CountDownLatch configChanged = new CountDownLatch(1);
    CountDownLatch reportedReady = new CountDownLatch(1);
    List<Boolean> configArrivedBeforeTheFailure = new CopyOnWriteArrayList<>();
    api.onProviderError(errors::add);
    api.onProviderConfigurationChanged(details -> configChanged.countDown());
    api.onProviderReady(details -> reportedReady.countDown());
    ConfigDirectorProvider provider =
        provider(
            Duration.ofMillis(200),
            readinessCheck -> {
              new Thread(readinessCheck).start();
              server.send(bundleOf(config("show-banner", "boolean", "true")));
              configArrivedBeforeTheFailure.add(countedDownWithin(configChanged, TIMEOUT));
              countedDownWithin(reportedReady, WINDOW_FOR_AN_EARLY_READY);
            });

    api.setProvider(provider);
    await().atMost(TIMEOUT).until(() -> !errors.isEmpty());

    await()
        .atMost(TIMEOUT)
        .untilAsserted(
            () -> assertThat(api.getClient().getProviderState()).isEqualTo(ProviderState.READY));
    assertThat(configArrivedBeforeTheFailure).containsExactly(true);
  }

  @Test
  void stops_waiting_for_open_feature_to_record_a_failure_when_shut_down() {
    List<Thread> readinessChecks = new CopyOnWriteArrayList<>();
    ConfigDirectorProvider provider =
        provider(
            Duration.ofMillis(200),
            readinessCheck -> {
              Thread thread = new Thread(readinessCheck);
              readinessChecks.add(thread);
              thread.start();
            });
    assertThatExceptionOfType(ProviderNotReadyError.class)
        .isThrownBy(() -> provider.initialize(new ImmutableContext()));

    provider.shutdown();

    await()
        .atMost(TIMEOUT)
        .untilAsserted(
            () ->
                assertThat(readinessChecks)
                    .singleElement()
                    .satisfies(thread -> assertThat(thread.isAlive()).isFalse()));
  }

  @Test
  void reports_ready_once_when_config_arrives_within_the_timeout() {
    List<EventDetails> ready = new CopyOnWriteArrayList<>();
    List<EventDetails> changes = new CopyOnWriteArrayList<>();
    api.onProviderReady(ready::add);
    api.onProviderConfigurationChanged(changes::add);
    clientServing(bundleOf(config("show-banner", "boolean", "true")));

    server.send(deltaOf(config("greeting", "string", "Ciao")));
    await().atMost(TIMEOUT).until(() -> changes.size() == 2);

    assertThat(ready).hasSize(1);
  }

  @Test
  void closes_the_client_when_open_feature_shuts_the_provider_down() {
    server.send(bundleOf(config("show-banner", "boolean", "true")));
    ConfigDirectorProvider provider = provider(TIMEOUT);
    api.setProviderAndWait(provider);
    assertThat(provider.getBooleanEvaluation("show-banner", false, null).getValue()).isTrue();

    api.shutdown();

    assertThat(provider.getBooleanEvaluation("show-banner", false, null).getValue()).isFalse();
  }

  @Test
  void serves_offline_values_without_a_server_sdk_key_or_a_connection() {
    String url = server.url();
    api.setProviderAndWait(
        new ConfigDirectorProvider(
            options ->
                options.connection(
                    connection ->
                        connection
                            .mode(ConnectionMode.OFFLINE)
                            .values(Map.of("show-banner", true))
                            .url(url))));

    FlagEvaluationDetails<Boolean> details =
        api.getClient().getBooleanDetails("show-banner", false);
    api.shutdown();

    assertThat(details.getValue()).isTrue();
    assertThat(details.getReason()).isEqualTo(Reason.TARGETING_MATCH.toString());
    assertThat(server.requestCount()).isZero();
  }

  @Test
  void names_itself_in_the_provider_metadata() {
    clientServing(bundleOf());

    assertThat(api.getProviderMetadata().getName()).isEqualTo("ConfigDirectorProvider");
  }

  private static final class RecordingHook implements Hook<Boolean> {
    private final List<FlagEvaluationDetails<Boolean>> afterDetails = new ArrayList<>();
    private final List<Exception> errors = new ArrayList<>();

    @Override
    public void after(
        HookContext<Boolean> hookContext,
        FlagEvaluationDetails<Boolean> details,
        Map<String, Object> hints) {
      afterDetails.add(details);
    }

    @Override
    public void error(
        HookContext<Boolean> hookContext, Exception error, Map<String, Object> hints) {
      errors.add(error);
    }
  }
}
