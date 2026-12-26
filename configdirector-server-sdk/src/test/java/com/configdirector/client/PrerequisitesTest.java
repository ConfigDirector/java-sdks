package com.configdirector.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.configdirector.ConfigDirector;
import com.configdirector.ConfigDirectorClient;
import com.configdirector.ConfigEvaluatedEvent;
import com.configdirector.ConfigEvaluation;
import com.configdirector.ConfigState;
import com.configdirector.ConfigType;
import com.configdirector.ConfigsUpdatedEvent;
import com.configdirector.ConnectionMode;
import com.configdirector.Context;
import com.configdirector.EvaluationReason;
import com.configdirector.Variation;
import com.configdirector.testing.TestHttpServer;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class PrerequisitesTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);

  private static final String NEW_CHECKOUT_ID = "11111111-1111-4111-8111-111111111111";
  private static final String EXPRESS_PAY_ID = "22222222-2222-4222-8222-222222222222";
  private static final String CHECKOUT_CTA_COPY_ID = "33333333-3333-4333-8333-333333333333";
  private static final String HOLDOUT_ID = "99999999-9999-4999-8999-99999999999a";
  private static final String TREATMENT_ID = "88888888-8888-4888-8888-888888888888";
  private static final String ROLLOUT_RULE_ID = "44444444-4444-4444-8444-444444444444";
  private static final String TREATMENT_SHARE_ID = "66666666-6666-4666-8666-666666666666";

  private static final String BETA_TESTERS =
      """
      "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa":{"groups":[[
        {"id":"beta-testers-g0c0","kind":"attribute","attribute":"traits","trait":"/betaTester",
         "operator":"is one of","targetType":"text","targetValues":["true"]}]]}
      """;

  private static final String TEAM_PLAN_IS_BETA_TESTING =
      """
      "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa":{"groups":[[
        {"id":"beta-testers-g0c0","kind":"attribute","attribute":"traits","trait":"/plan",
         "operator":"is one of","targetType":"text","targetValues":["team"]}]]}
      """;

  private static final String INTERNAL_STAFF =
      """
      "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb":{"groups":[[
        {"id":"internal-staff-g0c0","kind":"attribute","attribute":"traits","trait":"/email",
         "operator":"ends with any of","targetType":"text",
         "targetValues":["@storefront.example"]}]]}
      """;

  private static final String STOREFRONT_SEGMENTS = BETA_TESTERS + "," + INTERNAL_STAFF;

  private static final String NEW_CHECKOUT =
      """
      "new-checkout":{"id":"11111111-1111-4111-8111-111111111111","key":"new-checkout",
        "type":"boolean","variations":[],
        "target":{"defaultValue":"false","defaultValueId":"value-id-new-checkout-disabled","rules":[
          {"id":"new-checkout-rule-1","order":0,"type":"conditional","target":"value",
           "value":"true","valueId":"value-id-new-checkout-enabled","conditions":[
             {"id":"new-checkout-rule-1-condition","kind":"segment","operator":"in",
              "segmentId":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"}]},
          {"id":"new-checkout-rule-2","order":1,"type":"percentage","target":"percentage",
           "percentages":[{"id":"new-checkout-rule-2-share","percentage":50,"value":"true",
             "valueId":"value-id-new-checkout-enabled"}]}]}}
      """;

  private static final String NEW_CHECKOUT_FOR_EVERYONE =
      """
      "new-checkout":{"id":"11111111-1111-4111-8111-111111111111","key":"new-checkout",
        "type":"boolean","variations":[],
        "target":{"defaultValue":"true","defaultValueId":"value-id-new-checkout-enabled",
          "rules":[]}}
      """;

  private static final String EXPRESS_PAY =
      """
      "express-pay":{"id":"22222222-2222-4222-8222-222222222222","key":"express-pay",
        "type":"boolean","variations":[],
        "target":{"defaultValue":"false","defaultValueId":"value-id-express-pay-disabled",
          "prerequisites":[{"configId":"11111111-1111-4111-8111-111111111111",
            "operator":"is one of","targetValues":["true"]}],
          "prerequisitesNotMetValue":"false",
          "prerequisitesNotMetValueId":"value-id-express-pay-not-met",
          "rules":[
            {"id":"express-pay-rule-1","order":0,"type":"conditional","target":"value",
             "value":"true","valueId":"value-id-express-pay-enabled","conditions":[
               {"id":"express-pay-rule-1-condition","kind":"attribute","attribute":"traits",
                "trait":"/plan","operator":"is one of","targetType":"text",
                "targetValues":["team"]}]},
            {"id":"express-pay-rule-2","order":1,"type":"conditional","target":"value",
             "value":"true","valueId":"value-id-express-pay-enabled","conditions":[
               {"id":"express-pay-rule-2-condition","kind":"segment","operator":"in",
                "segmentId":"bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"}]}]}}
      """;

  private static final String CHECKOUT_CTA_COPY =
      """
      "checkout-cta-copy":{"id":"33333333-3333-4333-8333-333333333333","key":"checkout-cta-copy",
        "type":"string","variations":[
          {"id":"77777777-7777-4777-8777-777777777777","name":"control","value":"Start free trial"},
          {"id":"88888888-8888-4888-8888-888888888888","name":"treatment","value":"Try it free"},
          {"id":"99999999-9999-4999-8999-99999999999a","name":"holdout","value":"Check out"}],
        "target":{"defaultValue":"Start free trial","defaultValueId":"value-id-control",
          "defaultVariationId":"77777777-7777-4777-8777-777777777777",
          "prerequisites":[{"configId":"11111111-1111-4111-8111-111111111111",
            "operator":"is one of","targetValues":["true"]}],
          "prerequisitesNotMetValue":"Check out","prerequisitesNotMetValueId":"value-id-holdout",
          "prerequisitesNotMetVariationId":"99999999-9999-4999-8999-99999999999a",
          "rules":[
            {"id":"44444444-4444-4444-8444-444444444444","order":0,"type":"percentage",
             "target":"percentage","percentages":[
               {"id":"66666666-6666-4666-8666-666666666666","percentage":100,"value":"Try it free",
                "valueId":"value-id-treatment",
                "variationId":"88888888-8888-4888-8888-888888888888"}]}]}}
      """;

  private static final String DARK_MODE =
      """
      "dark-mode":{"id":"99999999-9999-4999-8999-999999999999","key":"dark-mode","type":"boolean",
        "variations":[],"target":{"defaultValue":"true","defaultValueId":"value-id-on","rules":[]}}
      """;

  private static final Context ANA =
      Context.builder().id("ana").trait("betaTester", true).trait("plan", "team").build();
  private static final Context BEN = Context.builder().id("ben").trait("plan", "free").build();
  private static final Context CLEO = Context.builder().id("cleo").trait("plan", "team").build();
  private static final Context DEV =
      Context.builder()
          .id("dev")
          .trait("email", "dev@storefront.example")
          .trait("plan", "free")
          .build();

  private final BlockingQueue<TestHttpServer.Session> streams = new LinkedBlockingQueue<>();
  private final List<String> telemetryBodies = new CopyOnWriteArrayList<>();

  private ConfigDirectorClient client;
  private TestHttpServer server;

  @AfterEach
  void tearDown() {
    if (client != null) {
      client.close();
    }
    if (server != null) {
      server.close();
    }
  }

  private static String chainConfigServing(int position, String value) {
    return chainConfig(position, value, "");
  }

  private static String chainConfigRequiring(int position, int... prerequisiteConfigPositions) {
    List<String> prerequisites = new ArrayList<>();
    for (int prerequisiteConfigPosition : prerequisiteConfigPositions) {
      prerequisites.add(
          "{\"configId\":\"chain-id-"
              + prerequisiteConfigPosition
              + "\",\"operator\":\"is one of\",\"targetValues\":[\"open\"]}");
    }
    return chainConfig(
        position,
        "open",
        "\"prerequisites\":["
            + String.join(",", prerequisites)
            + "],\"prerequisitesNotMetValue\":\"closed\","
            + "\"prerequisitesNotMetValueId\":\"value-id-closed\",");
  }

  private static String chainConfig(int position, String value, String prerequisiteFields) {
    return "\"chain-"
        + position
        + "\":{\"id\":\"chain-id-"
        + position
        + "\",\"key\":\"chain-"
        + position
        + "\",\"type\":\"string\",\"variations\":[],\"target\":{\"defaultValue\":\""
        + value
        + "\",\"defaultValueId\":\"value-id-"
        + value
        + "\","
        + prerequisiteFields
        + "\"rules\":[]}}";
  }

  private static String chainConfigUnderItsOldKey(int position, String value) {
    return chainConfigServing(position, value)
        .replace("\"chain-" + position + "\"", "\"old-chain-" + position + "\"");
  }

  private static String fullSetOf(String segments, String... configs) {
    return payloadOf("full", segments, configs);
  }

  private static String deltaOf(String segments, String... configs) {
    return payloadOf("delta", segments, configs);
  }

  private static String payloadOf(String kind, String segments, String... configs) {
    return "{\"kind\":\""
        + kind
        + "\",\"configs\":{"
        + String.join(",", configs).replace("\n", "")
        + "},\"segments\":{"
        + segments.replace("\n", "")
        + "}}";
  }

  private static String storefront() {
    return fullSetOf(STOREFRONT_SEGMENTS, NEW_CHECKOUT, EXPRESS_PAY);
  }

  private static String storefrontWithTheExperiment() {
    return fullSetOf(BETA_TESTERS, NEW_CHECKOUT, CHECKOUT_CTA_COPY);
  }

  private ConfigDirectorClient startedClient(String fullSet) {
    server = start(session -> respond(session, fullSet));
    String url = server.url("/");
    client =
        ConfigDirector.client(
            "sdk-key",
            options ->
                options.connection(
                    connection ->
                        connection.mode(ConnectionMode.STREAMING).url(url).timeout(TIMEOUT)));
    return client;
  }

  private ConfigDirectorClient readyClient(String fullSet) {
    startedClient(fullSet).initialize();
    return client;
  }

  private void respond(TestHttpServer.Session session, String fullSet) {
    if (session.path().endsWith("/server/telemetry/v1")) {
      telemetryBodies.add(session.bodyAsString());
      session.respond(200, "Content-Length: 0", "Connection: close");
      session.close();
    } else {
      session.respondStreaming();
      session.send("data: " + fullSet + "\n\n");
      streams.add(session);
    }
  }

  private static TestHttpServer start(Consumer<TestHttpServer.Session> handler) {
    try {
      return TestHttpServer.start(handler);
    } catch (IOException error) {
      throw new IllegalStateException(error);
    }
  }

  private void push(String delta) throws InterruptedException {
    TestHttpServer.Session stream = streams.poll(5, TimeUnit.SECONDS);
    assertThat(stream).isNotNull();
    stream.send("data: " + delta + "\n\n");
    streams.add(stream);
  }

  private JsonArray evaluationEntriesSentOnClosing() {
    client.close();
    await().atMost(TIMEOUT).until(() -> !telemetryBodies.isEmpty());
    return JsonParser.parseString(telemetryBodies.get(0))
        .getAsJsonObject()
        .getAsJsonObject("aggregatedEvents")
        .getAsJsonArray("evaluatedConfig");
  }

  private static JsonObject onlyEventOf(JsonArray entries) {
    assertThat(entries).hasSize(1);
    return entries.get(0).getAsJsonObject().getAsJsonObject("event");
  }

  @Nested
  @DisplayName("evaluate")
  class Evaluate {

    @Test
    void serves_a_context_that_meets_the_prerequisite_the_value_of_the_rule_it_matches() {
      ConfigEvaluation evaluation = readyClient(storefront()).evaluate("express-pay", false, ANA);

      assertThat(evaluation)
          .isEqualTo(
              new ConfigEvaluation(
                  "express-pay",
                  true,
                  false,
                  EvaluationReason.FOUND_MATCH,
                  "value-id-express-pay-enabled",
                  ANA));
    }

    @Test
    void serves_a_context_that_meets_the_prerequisite_and_matches_no_rule_the_default_rule_value() {
      ConfigEvaluation evaluation = readyClient(storefront()).evaluate("express-pay", true, BEN);

      assertThat(evaluation)
          .isEqualTo(
              new ConfigEvaluation(
                  "express-pay",
                  false,
                  false,
                  EvaluationReason.FOUND_MATCH,
                  "value-id-express-pay-disabled",
                  BEN));
    }

    @Test
    void serves_a_context_that_fails_the_prerequisite_the_not_met_value() {
      ConfigEvaluation evaluation = readyClient(storefront()).evaluate("express-pay", true, CLEO);

      assertThat(evaluation)
          .isEqualTo(
              new ConfigEvaluation(
                  "express-pay",
                  false,
                  false,
                  EvaluationReason.PREREQUISITE_NOT_MET,
                  "value-id-express-pay-not-met",
                  CLEO));
    }

    @Test
    void serves_a_context_in_a_segment_of_the_configs_own_rules_the_not_met_value() {
      ConfigEvaluation evaluation = readyClient(storefront()).evaluate("express-pay", true, DEV);

      assertThat(evaluation)
          .isEqualTo(
              new ConfigEvaluation(
                  "express-pay",
                  false,
                  false,
                  EvaluationReason.PREREQUISITE_NOT_MET,
                  "value-id-express-pay-not-met",
                  DEV));
    }

    @Test
    void returns_the_not_met_values_variation() {
      ConfigEvaluation evaluation =
          readyClient(storefrontWithTheExperiment())
              .evaluate("checkout-cta-copy", "in-code default", CLEO);

      assertThat(evaluation)
          .isEqualTo(
              new ConfigEvaluation(
                  "checkout-cta-copy",
                  "Check out",
                  false,
                  EvaluationReason.PREREQUISITE_NOT_MET,
                  "value-id-holdout",
                  CLEO,
                  new Variation(HOLDOUT_ID, "holdout")));
    }

    @Test
    void serves_the_not_met_value_when_the_payload_does_not_hold_the_prerequisite_config() {
      ConfigEvaluation evaluation =
          readyClient(fullSetOf(STOREFRONT_SEGMENTS, EXPRESS_PAY))
              .evaluate("express-pay", true, ANA);

      assertThat(evaluation)
          .isEqualTo(
              new ConfigEvaluation(
                  "express-pay",
                  false,
                  false,
                  EvaluationReason.PREREQUISITE_NOT_MET,
                  "value-id-express-pay-not-met",
                  ANA));
    }

    @Test
    void meets_the_prerequisites_of_a_chain_of_five_configs() {
      ConfigEvaluation evaluation =
          readyClient(
                  fullSetOf(
                      "",
                      chainConfigRequiring(1, 2),
                      chainConfigRequiring(2, 3),
                      chainConfigRequiring(3, 4),
                      chainConfigRequiring(4, 5),
                      chainConfigServing(5, "open")))
              .evaluate("chain-1", "in-code default", CLEO);

      assertThat(evaluation.value()).isEqualTo("open");
      assertThat(evaluation.valueId()).isEqualTo("value-id-open");
      assertThat(evaluation.isDefault()).isFalse();
      assertThat(evaluation.reason()).isEqualTo(EvaluationReason.FOUND_MATCH);
    }

    @Test
    void serves_the_not_met_value_when_a_check_would_evaluate_the_sixth_config_of_a_chain() {
      ConfigEvaluation evaluation =
          readyClient(
                  fullSetOf(
                      "",
                      chainConfigRequiring(1, 2),
                      chainConfigRequiring(2, 3),
                      chainConfigRequiring(3, 4),
                      chainConfigRequiring(4, 5),
                      chainConfigRequiring(5, 6),
                      chainConfigServing(6, "open")))
              .evaluate("chain-1", "in-code default", CLEO);

      assertThat(evaluation.value()).isEqualTo("closed");
      assertThat(evaluation.valueId()).isEqualTo("value-id-closed");
      assertThat(evaluation.isDefault()).isFalse();
      assertThat(evaluation.reason()).isEqualTo(EvaluationReason.PREREQUISITE_NOT_MET);
    }

    @Test
    void returns_the_in_code_default_value_when_the_not_met_value_cannot_be_read() {
      ConfigEvaluation evaluation =
          readyClient(storefront()).evaluate("express-pay", "in-code default", CLEO);

      assertThat(evaluation.value()).isEqualTo("in-code default");
      assertThat(evaluation.isDefault()).isTrue();
      assertThat(evaluation.reason()).isEqualTo(EvaluationReason.TYPE_MISMATCH);
    }
  }

  @Nested
  @DisplayName("getters")
  class Getters {

    @Test
    void return_the_not_met_value_for_a_context_that_fails_the_prerequisite() {
      boolean value = readyClient(storefront()).getBoolean("express-pay", true, CLEO);

      assertThat(value).isFalse();
    }

    @Test
    void return_the_value_the_targeting_rules_serve_a_context_that_meets_the_prerequisite() {
      boolean value = readyClient(storefront()).getBoolean("express-pay", false, ANA);

      assertThat(value).isTrue();
    }
  }

  @Nested
  @DisplayName("configEvaluated")
  class ConfigEvaluated {

    @Test
    void fires_once_for_the_config_that_was_read_and_not_for_its_prerequisite_config() {
      readyClient(storefront());
      List<ConfigEvaluatedEvent> events = new ArrayList<>();
      client.onConfigEvaluated(events::add);

      client.getBoolean("express-pay", true, CLEO);

      assertThat(events)
          .extracting(ConfigEvaluatedEvent::evaluation)
          .containsExactly(
              new ConfigEvaluation(
                  "express-pay",
                  false,
                  false,
                  EvaluationReason.PREREQUISITE_NOT_MET,
                  "value-id-express-pay-not-met",
                  CLEO));
    }
  }

  @Nested
  @DisplayName("evaluation events")
  class EvaluationEvents {

    @Test
    void report_one_evaluation_of_the_config_that_was_read_and_none_of_its_prerequisite_config() {
      readyClient(storefront()).getBoolean("express-pay", true, CLEO);

      JsonArray entries = evaluationEntriesSentOnClosing();

      JsonObject event = onlyEventOf(entries);
      assertThat(entries.get(0).getAsJsonObject().get("count").getAsInt()).isEqualTo(1);
      assertThat(event.get("key").getAsString()).isEqualTo("express-pay");
      assertThat(event.get("contextId").getAsString()).isEqualTo("cleo");
      assertThat(event.getAsJsonObject("evaluatedValue").get("value").getAsString())
          .isEqualTo("false");
      assertThat(event.get("usedDefault").getAsBoolean()).isFalse();
      assertThat(event.get("evaluationReason").getAsString()).isEqualTo("prerequisite-not-met");
      assertThat(event.has("ruleId")).isFalse();
      assertThat(event.has("shareId")).isFalse();
    }

    @Test
    void report_the_not_met_values_variation_and_no_rule_or_share_of_the_configs_rollout() {
      readyClient(storefrontWithTheExperiment())
          .getString("checkout-cta-copy", "in-code default", CLEO);

      JsonObject event = onlyEventOf(evaluationEntriesSentOnClosing());

      assertThat(event.get("key").getAsString()).isEqualTo("checkout-cta-copy");
      assertThat(event.getAsJsonObject("evaluatedValue").get("value").getAsString())
          .isEqualTo("Check out");
      assertThat(event.get("usedDefault").getAsBoolean()).isFalse();
      assertThat(event.get("evaluationReason").getAsString()).isEqualTo("prerequisite-not-met");
      assertThat(event.get("variationId").getAsString()).isEqualTo(HOLDOUT_ID);
      assertThat(event.has("ruleId")).isFalse();
      assertThat(event.has("shareId")).isFalse();
    }

    @Test
    void report_the_rule_share_and_variation_that_served_a_context_who_meets_the_prerequisite() {
      readyClient(storefrontWithTheExperiment())
          .getString("checkout-cta-copy", "in-code default", ANA);

      JsonObject event = onlyEventOf(evaluationEntriesSentOnClosing());

      assertThat(event.get("key").getAsString()).isEqualTo("checkout-cta-copy");
      assertThat(event.getAsJsonObject("evaluatedValue").get("value").getAsString())
          .isEqualTo("Try it free");
      assertThat(event.get("usedDefault").getAsBoolean()).isFalse();
      assertThat(event.get("evaluationReason").getAsString()).isEqualTo("found-match");
      assertThat(event.get("ruleId").getAsString()).isEqualTo(ROLLOUT_RULE_ID);
      assertThat(event.get("shareId").getAsString()).isEqualTo(TREATMENT_SHARE_ID);
      assertThat(event.get("variationId").getAsString()).isEqualTo(TREATMENT_ID);
    }
  }

  @Nested
  @DisplayName("getAllConfigs")
  class GetAllConfigs {

    @Test
    void returns_the_not_met_value_and_its_value_id_for_a_context_that_fails_the_prerequisite() {
      Map<String, ConfigState> configs = readyClient(storefront()).getAllConfigs(CLEO);

      assertThat(configs)
          .containsOnly(
              Map.entry(
                  "new-checkout",
                  new ConfigState(
                      NEW_CHECKOUT_ID,
                      "new-checkout",
                      ConfigType.BOOLEAN,
                      "false",
                      "value-id-new-checkout-disabled",
                      null,
                      null,
                      null)),
              Map.entry(
                  "express-pay",
                  new ConfigState(
                      EXPRESS_PAY_ID,
                      "express-pay",
                      ConfigType.BOOLEAN,
                      "false",
                      "value-id-express-pay-not-met",
                      null,
                      null,
                      null)));
    }

    @Test
    void returns_the_not_met_values_variation_and_no_rule_or_share() {
      Map<String, ConfigState> configs =
          readyClient(storefrontWithTheExperiment()).getAllConfigs(CLEO);

      assertThat(configs.get("checkout-cta-copy"))
          .isEqualTo(
              new ConfigState(
                  CHECKOUT_CTA_COPY_ID,
                  "checkout-cta-copy",
                  ConfigType.STRING,
                  "Check out",
                  "value-id-holdout",
                  new Variation(HOLDOUT_ID, "holdout"),
                  null,
                  null));
    }

    @Test
    void checks_a_prerequisite_config_that_the_requested_config_keys_leave_out() {
      Map<String, ConfigState> configs =
          readyClient(storefront()).getAllConfigs(ANA, List.of("express-pay"));

      assertThat(configs)
          .containsOnly(
              Map.entry(
                  "express-pay",
                  new ConfigState(
                      EXPRESS_PAY_ID,
                      "express-pay",
                      ConfigType.BOOLEAN,
                      "true",
                      "value-id-express-pay-enabled",
                      null,
                      null,
                      null)));
    }
  }

  @Nested
  @DisplayName("config updates")
  class ConfigUpdates {

    private final List<ConfigsUpdatedEvent> updates = new CopyOnWriteArrayList<>();

    private void recordUpdates() {
      client.onConfigsUpdated(updates::add);
    }

    private void awaitTwoUpdates() {
      await().atMost(TIMEOUT).until(() -> updates.size() == 2);
    }

    private void assertTheSecondUpdateListed(String... keys) {
      assertThat(updates.get(1)).isEqualTo(new ConfigsUpdatedEvent(List.of(keys), List.of()));
    }

    @Test
    void call_the_watchers_of_a_dependent_config_when_a_delta_carries_only_its_prerequisite_config()
        throws Exception {
      startedClient(fullSetOf(STOREFRONT_SEGMENTS, NEW_CHECKOUT, EXPRESS_PAY, DARK_MODE));
      recordUpdates();
      List<Boolean> expressPayValues = new CopyOnWriteArrayList<>();
      List<Boolean> darkModeValues = new CopyOnWriteArrayList<>();
      client.watchBoolean("express-pay", false, expressPayValues::add, CLEO);
      client.watchBoolean("dark-mode", false, darkModeValues::add, CLEO);
      client.initialize();

      push(deltaOf("", NEW_CHECKOUT_FOR_EVERYONE));
      await().atMost(TIMEOUT).until(() -> expressPayValues.size() == 2);

      assertTheSecondUpdateListed("express-pay", "new-checkout");
      assertThat(expressPayValues).containsExactly(false, true);
      assertThat(darkModeValues).containsExactly(true);
    }

    @Test
    void call_the_watchers_of_every_config_that_depends_on_the_carried_config_through_a_chain()
        throws Exception {
      startedClient(
          fullSetOf(
              "",
              chainConfigRequiring(1, 2),
              chainConfigRequiring(2, 3),
              chainConfigServing(3, "open")));
      recordUpdates();
      List<String> firstConfigValues = new CopyOnWriteArrayList<>();
      List<String> secondConfigValues = new CopyOnWriteArrayList<>();
      client.watchString("chain-1", "in-code default", firstConfigValues::add);
      client.watchString("chain-2", "in-code default", secondConfigValues::add);
      client.initialize();

      push(deltaOf("", chainConfigServing(3, "shut")));
      await()
          .atMost(TIMEOUT)
          .until(() -> firstConfigValues.size() == 2 && secondConfigValues.size() == 2);

      assertTheSecondUpdateListed("chain-1", "chain-2", "chain-3");
      assertThat(firstConfigValues).containsExactly("open", "closed");
      assertThat(secondConfigValues).containsExactly("open", "closed");
    }

    @Test
    void call_the_watchers_of_a_dependent_config_when_a_segment_of_its_prerequisite_config_changes()
        throws Exception {
      startedClient(storefront());
      recordUpdates();
      List<Boolean> expressPayValues = new CopyOnWriteArrayList<>();
      client.watchBoolean("express-pay", false, expressPayValues::add, CLEO);
      client.initialize();

      push(deltaOf(TEAM_PLAN_IS_BETA_TESTING));
      await().atMost(TIMEOUT).until(() -> expressPayValues.size() == 2);

      assertTheSecondUpdateListed("express-pay", "new-checkout");
      assertThat(expressPayValues).containsExactly(false, true);
    }

    @Test
    void call_the_watchers_of_a_config_whose_second_prerequisite_is_on_the_carried_config()
        throws Exception {
      startedClient(
          fullSetOf(
              "",
              chainConfigRequiring(1, 2, 3),
              chainConfigServing(2, "open"),
              chainConfigServing(3, "open")));
      recordUpdates();
      List<String> dependentConfigValues = new CopyOnWriteArrayList<>();
      client.watchString("chain-1", "in-code default", dependentConfigValues::add);
      client.initialize();

      push(deltaOf("", chainConfigServing(3, "shut")));
      await().atMost(TIMEOUT).until(() -> dependentConfigValues.size() == 2);

      assertTheSecondUpdateListed("chain-1", "chain-3");
      assertThat(dependentConfigValues).containsExactly("open", "closed");
    }

    @Test
    void keep_checking_a_prerequisite_config_that_a_later_delta_does_not_carry() throws Exception {
      startedClient(storefront());
      recordUpdates();
      client.initialize();
      push(deltaOf("", DARK_MODE));
      awaitTwoUpdates();

      ConfigEvaluation evaluation = client.evaluate("express-pay", false, ANA);

      assertTheSecondUpdateListed("dark-mode");
      assertThat(evaluation.value()).isEqualTo(true);
      assertThat(evaluation.reason()).isEqualTo(EvaluationReason.FOUND_MATCH);
    }

    @Test
    void serve_the_not_met_value_when_a_full_set_drops_only_the_prerequisite_config()
        throws Exception {
      startedClient(storefront());
      recordUpdates();
      List<Boolean> expressPayValues = new CopyOnWriteArrayList<>();
      client.watchBoolean("express-pay", true, expressPayValues::add, ANA);
      client.initialize();

      push(fullSetOf(STOREFRONT_SEGMENTS, EXPRESS_PAY));
      await().atMost(TIMEOUT).until(() -> expressPayValues.size() == 2);
      ConfigEvaluation evaluation = client.evaluate("express-pay", true, ANA);

      assertThat(updates.get(1))
          .isEqualTo(new ConfigsUpdatedEvent(List.of("express-pay"), List.of("new-checkout")));
      assertThat(expressPayValues).containsExactly(true, false);
      assertThat(evaluation.value()).isEqualTo(false);
      assertThat(evaluation.valueId()).isEqualTo("value-id-express-pay-not-met");
      assertThat(evaluation.reason()).isEqualTo(EvaluationReason.PREREQUISITE_NOT_MET);
    }

    @Test
    void give_the_watchers_the_in_code_default_value_when_a_full_set_drops_both_configs()
        throws Exception {
      startedClient(storefront());
      recordUpdates();
      List<Boolean> expressPayValues = new CopyOnWriteArrayList<>();
      client.watchBoolean("express-pay", true, expressPayValues::add, CLEO);
      client.initialize();

      push(fullSetOf("", DARK_MODE));
      await().atMost(TIMEOUT).until(() -> expressPayValues.size() == 2);

      assertThat(updates.get(1))
          .isEqualTo(
              new ConfigsUpdatedEvent(
                  List.of("dark-mode"), List.of("express-pay", "new-checkout")));
      assertThat(expressPayValues).containsExactly(false, true);
    }

    @Test
    void list_a_dependent_config_once_when_a_delta_carries_it_with_its_prerequisite_config()
        throws Exception {
      startedClient(storefront());
      recordUpdates();
      List<Boolean> expressPayValues = new CopyOnWriteArrayList<>();
      client.watchBoolean("express-pay", false, expressPayValues::add, CLEO);
      client.initialize();

      push(deltaOf("", NEW_CHECKOUT_FOR_EVERYONE, EXPRESS_PAY));
      await().atMost(TIMEOUT).until(() -> expressPayValues.size() == 2);

      assertTheSecondUpdateListed("express-pay", "new-checkout");
      assertThat(expressPayValues).containsExactly(false, true);
    }

    @Test
    void list_each_of_two_configs_that_are_each_others_prerequisite_once() throws Exception {
      startedClient(fullSetOf("", chainConfigRequiring(1, 2), chainConfigRequiring(2, 1)));
      recordUpdates();
      client.initialize();

      push(deltaOf("", chainConfigRequiring(1, 2)));
      awaitTwoUpdates();

      assertTheSecondUpdateListed("chain-1", "chain-2");
    }

    @Test
    void check_a_prerequisite_on_a_renamed_config_against_the_delta_that_carried_only_its_current_key()
        throws Exception {
      startedClient(
          fullSetOf(
              "",
              chainConfigRequiring(1, 2),
              chainConfigServing(2, "shut"),
              chainConfigUnderItsOldKey(2, "shut")));
      recordUpdates();
      client.initialize();

      push(deltaOf("", chainConfigServing(2, "open")));
      await().atMost(TIMEOUT).until(() -> updates.size() == 2);

      assertThat(client.getString("chain-2", "in-code default")).isEqualTo("open");
      assertThat(client.getString("chain-1", "in-code default")).isEqualTo("open");
    }

    @Test
    void keep_checking_a_renamed_prerequisite_configs_newest_definition_after_a_delta_of_another_config()
        throws Exception {
      startedClient(
          fullSetOf(
              "",
              chainConfigRequiring(1, 2),
              chainConfigServing(2, "shut"),
              chainConfigUnderItsOldKey(2, "shut")));
      recordUpdates();
      client.initialize();

      push(deltaOf("", chainConfigServing(2, "open")));
      await().atMost(TIMEOUT).until(() -> updates.size() == 2);
      push(deltaOf("", chainConfigServing(3, "open")));
      await().atMost(TIMEOUT).until(() -> updates.size() == 3);

      assertThat(client.getString("chain-1", "in-code default")).isEqualTo("open");
    }

    @Test
    void keep_serving_the_old_key_of_a_renamed_config_after_a_delta_that_carries_only_its_new_key()
        throws Exception {
      startedClient(
          fullSetOf(
              "",
              chainConfigUnderItsOldKey(2, "open")));
      recordUpdates();
      client.initialize();

      push(deltaOf("", chainConfigServing(2, "open")));
      await().atMost(TIMEOUT).until(() -> updates.size() == 2);

      assertThat(client.getString("chain-2", "in-code default")).isEqualTo("open");
      assertThat(client.getString("old-chain-2", "in-code default")).isEqualTo("open");
    }

    @Test
    void stop_meeting_a_prerequisite_once_its_configs_key_belongs_to_a_config_with_another_id()
        throws Exception {
      startedClient(
          fullSetOf(
              "",
              chainConfigRequiring(1, 2),
              chainConfigServing(2, "open")));
      recordUpdates();
      client.initialize();

      push(deltaOf("", chainConfigServing(2, "open").replace("chain-id-2", "chain-id-3")));
      await().atMost(TIMEOUT).until(() -> updates.size() == 2);

      assertThat(client.getString("chain-2", "in-code default")).isEqualTo("open");
      assertThat(client.getString("chain-1", "in-code default")).isEqualTo("closed");
    }

    @Test
    void call_the_watchers_of_a_dependent_config_when_its_prerequisite_configs_key_goes_to_another_id()
        throws Exception {
      startedClient(fullSetOf("", chainConfigRequiring(1, 2), chainConfigServing(2, "open")));
      recordUpdates();
      List<String> dependentConfigValues = new CopyOnWriteArrayList<>();
      client.watchString("chain-1", "in-code default", dependentConfigValues::add);
      client.initialize();

      push(deltaOf("", chainConfigServing(2, "open").replace("chain-id-2", "chain-id-3")));
      awaitTwoUpdates();

      assertTheSecondUpdateListed("chain-1", "chain-2");
      await()
          .atMost(TIMEOUT)
          .untilAsserted(() -> assertThat(dependentConfigValues).containsExactly("open", "closed"));
    }
  }
}
