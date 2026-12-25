package com.configdirector.internal.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.configdirector.ConfigState;
import com.configdirector.ConfigType;
import com.configdirector.Context;
import com.configdirector.internal.evaluation.AttributeCondition;
import com.configdirector.internal.evaluation.Condition;
import com.configdirector.internal.evaluation.ConditionalRule;
import com.configdirector.internal.evaluation.Config;
import com.configdirector.internal.evaluation.ConfigEvaluator;
import com.configdirector.internal.evaluation.ConfigVariation;
import com.configdirector.internal.evaluation.EvaluationContext;
import com.configdirector.internal.evaluation.EnumTypeConstraints;
import com.configdirector.internal.evaluation.NumericTypeConstraints;
import com.configdirector.internal.evaluation.PercentageRule;
import com.configdirector.internal.evaluation.Prerequisite;
import com.configdirector.internal.evaluation.Rule;
import com.configdirector.internal.evaluation.Segment;
import com.configdirector.internal.evaluation.SegmentCondition;
import com.configdirector.internal.evaluation.TargetingRules;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

class BundleParserTest {

  private static final org.slf4j.Logger LOGGER = LoggerFactory.getLogger(BundleParserTest.class);

  private static ConfigBundle parse(String payload) {
    return BundleParser.parse(payload, LOGGER);
  }

  private static Config onlyConfig(String payload) {
    ConfigBundle bundle = parse(payload);
    assertThat(bundle.configs()).hasSize(1);
    return bundle.configs().values().iterator().next();
  }

  @Nested
  @DisplayName("the envelope")
  class Envelope {

    @Test
    void reads_the_identifying_fields() {
      ConfigBundle bundle =
          parse(
              """
              {"kind":"delta","environmentId":"env-1","projectId":"proj-1",
               "timestamp":"2026-01-01T00:00:00Z","configs":{}}
              """);

      assertThat(bundle.kind()).isEqualTo(ConfigBundle.BundleKind.DELTA);
      assertThat(bundle.environmentId()).isEqualTo("env-1");
      assertThat(bundle.projectId()).isEqualTo("proj-1");
      assertThat(bundle.timestamp()).isEqualTo("2026-01-01T00:00:00Z");
    }

    @Test
    void anything_that_is_not_a_delta_is_a_full_bundle() {
      assertThat(parse("{\"configs\":{}}").kind()).isEqualTo(ConfigBundle.BundleKind.FULL);
      assertThat(parse("{\"kind\":\"full\",\"configs\":{}}").kind())
          .isEqualTo(ConfigBundle.BundleKind.FULL);
      assertThat(parse("{\"kind\":\"something-new\",\"configs\":{}}").kind())
          .isEqualTo(ConfigBundle.BundleKind.FULL);
    }

    @Test
    void absent_optional_fields_are_null() {
      ConfigBundle bundle = parse("{\"configs\":{}}");

      assertThat(bundle.environmentId()).isNull();
      assertThat(bundle.projectId()).isNull();
      assertThat(bundle.timestamp()).isNull();
    }

    @Test
    void an_explicitly_empty_configs_object_yields_an_empty_bundle() {
      assertThat(parse("{\"configs\":{}}").configs()).isEmpty();
    }

    // Without a configs object there is nothing to apply. Treating one as an empty bundle would
    // let any other message the server sends -- a heartbeat, an error frame -- wipe config state.
    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"configs\":null}", "{\"configs\":[]}", "{\"type\":\"heartbeat\"}"})
    void a_payload_carrying_no_configs_object_is_rejected(String payload) {
      assertThatExceptionOfType(NotAConfigBundleException.class).isThrownBy(() -> parse(payload));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "\"text\"", "42", "null", "true"})
    void a_payload_that_is_not_an_object_is_rejected(String payload) {
      assertThatExceptionOfType(BundleFormatException.class).isThrownBy(() -> parse(payload));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "{\"configs\":}", "not json at all"})
    void malformed_json_is_rejected(String payload) {
      assertThatExceptionOfType(BundleFormatException.class).isThrownBy(() -> parse(payload));
    }

    @Test
    void the_configs_map_is_unmodifiable() {
      ConfigBundle bundle = parse("{\"configs\":{}}");

      assertThatExceptionOfType(UnsupportedOperationException.class)
          .isThrownBy(() -> bundle.configs().put("k", null));
    }
  }

  @Nested
  @DisplayName("a config")
  class Configs {

    private static final String SIMPLE =
        """
        {"configs":{"my-key":{
          "id":"c1","key":"my-key","type":"boolean",
          "target":{"defaultValue":"false","defaultValueId":"dv1","rules":[]}
        }}}
        """;

    @Test
    void reads_its_identity_and_default() {
      Config config = onlyConfig(SIMPLE);

      assertThat(config.id()).isEqualTo("c1");
      assertThat(config.key()).isEqualTo("my-key");
      assertThat(config.type()).isEqualTo(ConfigType.BOOLEAN);
      assertThat(config.target().defaultValue()).isEqualTo("false");
      assertThat(config.target().defaultValueId()).isEqualTo("dv1");
    }

    @Test
    void is_keyed_by_the_map_key_the_server_used() {
      assertThat(parse(SIMPLE).configs()).containsOnlyKeys("my-key");
    }

    @Test
    void an_unknown_type_is_null_rather_than_fatal() {
      Config config =
          onlyConfig(
              """
              {"configs":{"k":{"id":"c1","key":"k","type":"something-new",
               "target":{"defaultValue":"x","rules":[]}}}}
              """);

      assertThat(config.type()).isNull();
    }

    @Test
    void one_unreadable_config_does_not_cost_the_others() {
      ConfigBundle bundle =
          parse(
              """
              {"configs":{
                "good":{"id":"c1","key":"good","type":"string","target":{"defaultValue":"a","rules":[]}},
                "broken":{"key":"broken"},
                "alsoGood":{"id":"c2","key":"alsoGood","type":"string","target":{"defaultValue":"b","rules":[]}}
              }}
              """);

      assertThat(bundle.configs()).containsOnlyKeys("good", "alsoGood");
    }

    @Test
    void a_config_with_no_target_is_skipped() {
      assertThat(parse("{\"configs\":{\"k\":{\"id\":\"c1\",\"key\":\"k\",\"type\":\"string\"}}}").configs())
          .isEmpty();
    }
  }

  @Nested
  @DisplayName("rules")
  class Rules {

    @Test
    void reads_a_conditional_rule_with_its_conditions() {
      Config config =
          onlyConfig(
              """
              {"configs":{"k":{"id":"c1","key":"k","type":"string","target":{
                "defaultValue":"off","rules":[{
                  "id":"r1","type":"conditional","order":2,"target":"value",
                  "value":"on","valueId":"v1",
                  "conditions":[{"id":"cond1","attribute":"identifier","operator":"=",
                                 "targetType":"text","targetValues":["u1"],"trait":null}]
                }]}}}}
              """);

      Rule rule = config.target().rules().get(0);
      assertThat(rule).isInstanceOf(ConditionalRule.class);
      ConditionalRule conditional = (ConditionalRule) rule;
      assertThat(conditional.id()).isEqualTo("r1");
      assertThat(conditional.order()).isEqualTo(2);
      assertThat(conditional.target()).isEqualTo("value");
      assertThat(conditional.value()).isEqualTo("on");
      assertThat(conditional.valueId()).isEqualTo("v1");

      AttributeCondition condition = (AttributeCondition) conditional.conditions().get(0);
      assertThat(condition.attribute()).isEqualTo("identifier");
      assertThat(condition.targetValues()).containsExactly("u1");
      assertThat(condition.trait()).isNull();
    }

    @Test
    void reads_a_percentage_rule_with_its_buckets() {
      Config config =
          onlyConfig(
              """
              {"configs":{"k":{"id":"c1","key":"k","type":"string","target":{
                "defaultValue":"off","rules":[{
                  "id":"r1","type":"percentage","order":1,
                  "percentages":[{"id":"b1","percentage":25.5,"value":"on","valueId":"v1"},
                                 {"id":"b2","percentage":74.5,"value":"off","valueId":"v2"}]
                }]}}}}
              """);

      Rule rule = config.target().rules().get(0);
      assertThat(rule).isInstanceOf(PercentageRule.class);
      PercentageRule percentage = (PercentageRule) rule;
      assertThat(percentage.percentages()).hasSize(2);
      assertThat(percentage.percentages().get(0).percentage()).isEqualTo(25.5);
      assertThat(percentage.percentages().get(0).value()).isEqualTo("on");
      assertThat(percentage.percentages().get(0).valueId()).isEqualTo("v1");
    }

    @Test
    void a_rule_kind_this_version_predates_is_carried_as_conditional() {
      // Kept rather than dropped, so the reason it never matches stays visible in the evaluator.
      Config config =
          onlyConfig(
              """
              {"configs":{"k":{"id":"c1","key":"k","type":"string","target":{
                "defaultValue":"off","rules":[{"id":"r1","type":"something-new","order":1}]}}}}
              """);

      assertThat(config.target().rules().get(0)).isInstanceOf(ConditionalRule.class);
    }

    @Test
    void a_rule_without_an_order_keeps_a_null_order() {
      Config config =
          onlyConfig(
              """
              {"configs":{"k":{"id":"c1","key":"k","type":"string","target":{
                "defaultValue":"off","rules":[{"id":"r1","type":"conditional"}]}}}}
              """);

      assertThat(config.target().rules().get(0).order()).isNull();
    }

    @Test
    void the_target_defaults_to_value() {
      Config config =
          onlyConfig(
              """
              {"configs":{"k":{"id":"c1","key":"k","type":"string","target":{
                "defaultValue":"off","rules":[{"id":"r1","type":"conditional"}]}}}}
              """);

      assertThat(((ConditionalRule) config.target().rules().get(0)).target()).isEqualTo("value");
    }
  }

  @Nested
  @DisplayName("variations")
  class Variations {

    private static final String EXPERIMENT =
        """
        {"configs":{"checkout-cta":{
          "id":"c1","key":"checkout-cta","type":"string",
          "variations":[{"id":"control-id","name":"control","value":"Start"},
                        {"id":"treatment-id","name":null,"value":"Try"}],
          "target":{"defaultValue":"Start","defaultValueId":"dv1","defaultVariationId":"control-id",
            "rules":[
              {"id":"r1","type":"conditional","order":1,"target":"value","value":"Try",
               "valueId":"v-try","variationId":"treatment-id","conditions":[]},
              {"id":"r2","type":"percentage","order":2,"percentages":[
                {"id":"s1","percentage":100.0,"value":"Try","valueId":"v-try",
                 "variationId":"treatment-id"}]}
            ]}
        }}}
        """;

    private static final String FLAG =
        """
        {"configs":{"new-checkout":{
          "id":"c2","key":"new-checkout","type":"boolean","variations":[],
          "target":{"defaultValue":"true","defaultValueId":"dv2","rules":[
            {"id":"r1","type":"conditional","order":1,"target":"value","value":"false",
             "valueId":"v-false","conditions":[]},
            {"id":"r2","type":"percentage","order":2,"percentages":[
              {"id":"s1","percentage":100.0,"value":"false","valueId":"v-false"}]}
          ]}
        }}}
        """;

    @Test
    void reads_the_id_and_name_of_each_variation() {
      Config config = onlyConfig(EXPERIMENT);

      assertThat(config.variations())
          .extracting(ConfigVariation::id)
          .containsExactly("control-id", "treatment-id");
      assertThat(config.variations())
          .extracting(ConfigVariation::name)
          .containsExactly("control", null);
    }

    @Test
    void reads_an_empty_variation_name_as_no_name() {
      Config config =
          onlyConfig(
              """
              {"configs":{"k":{"id":"c1","key":"k","type":"string",
                "variations":[{"id":"empty-name-id","name":"","value":"Begin"}],
                "target":{"defaultValue":"Begin","rules":[]}}}}
              """);

      assertThat(config.variations()).extracting(ConfigVariation::name).containsOnlyNulls();
    }

    @Test
    void reads_the_variation_id_beside_the_default_targeting_rule_value() {
      assertThat(onlyConfig(EXPERIMENT).target().defaultVariationId()).isEqualTo("control-id");
    }

    @Test
    void reads_the_variation_id_beside_a_rule_value() {
      ConditionalRule rule = (ConditionalRule) onlyConfig(EXPERIMENT).target().rules().get(0);

      assertThat(rule.variationId()).isEqualTo("treatment-id");
    }

    @Test
    void reads_the_variation_id_beside_a_share_value() {
      PercentageRule rule = (PercentageRule) onlyConfig(EXPERIMENT).target().rules().get(1);

      assertThat(rule.percentages().get(0).variationId()).isEqualTo("treatment-id");
    }

    @Test
    void a_flag_has_no_variation_ids() {
      Config config = onlyConfig(FLAG);

      assertThat(config.variations()).isEmpty();
      assertThat(config.target().defaultVariationId()).isNull();
      assertThat(((ConditionalRule) config.target().rules().get(0)).variationId()).isNull();
      assertThat(((PercentageRule) config.target().rules().get(1)).percentages().get(0).variationId())
          .isNull();
    }
  }

  @Nested
  @DisplayName("prerequisites")
  class Prerequisites {

    private static final String DEPENDENT_CONFIG =
        """
        {"configs":{"checkout-cta":{
          "id":"c1","key":"checkout-cta","type":"string",
          "target":{"defaultValue":"Start","defaultValueId":"dv1","rules":[],
            "prerequisites":[
              {"configId":"c2","operator":"is one of","targetValues":["true"]},
              {"configId":"c3","operator":"is NOT one of","targetValues":["pro","team"]}],
            "prerequisitesNotMetValue":"Check out",
            "prerequisitesNotMetValueId":"v-check-out",
            "prerequisitesNotMetVariationId":"holdout-id"}
        }}}
        """;

    @Test
    void reads_the_prerequisites_in_the_order_the_server_sent_them() {
      assertThat(onlyConfig(DEPENDENT_CONFIG).target().prerequisites())
          .containsExactly(
              new Prerequisite("c2", "is one of", List.of("true")),
              new Prerequisite("c3", "is NOT one of", List.of("pro", "team")));
    }

    @Test
    void reads_the_not_met_value_with_its_value_id_and_variation_id() {
      TargetingRules target = onlyConfig(DEPENDENT_CONFIG).target();

      assertThat(target.prerequisitesNotMetValue()).isEqualTo("Check out");
      assertThat(target.prerequisitesNotMetValueId()).isEqualTo("v-check-out");
      assertThat(target.prerequisitesNotMetVariationId()).isEqualTo("holdout-id");
    }

    @Test
    void a_config_without_the_prerequisites_field_has_none() {
      Config config =
          onlyConfig(
              """
              {"configs":{"k":{"id":"c1","key":"k","type":"string",
                "target":{"defaultValue":"Begin","rules":[]}}}}
              """);

      assertThat(config.target().prerequisites()).isEmpty();
    }
  }

  @Nested
  @DisplayName("value rendering")
  class Values {

    private static Object ruleValue(String json) {
      Config config =
          onlyConfig(
              "{\"configs\":{\"k\":{\"id\":\"c1\",\"key\":\"k\",\"type\":\"string\","
                  + "\"target\":{\"defaultValue\":\"off\",\"rules\":[{\"id\":\"r1\","
                  + "\"type\":\"conditional\",\"value\":"
                  + json
                  + "}]}}}}");
      return ((ConditionalRule) config.target().rules().get(0)).value();
    }

    @Test
    void scalars_keep_their_json_type() {
      assertThat(ruleValue("\"text\"")).isEqualTo("text");
      assertThat(ruleValue("true")).isEqualTo(true);
      assertThat(ruleValue("null")).isNull();
    }

    @Test
    void a_whole_number_stays_whole() {
      // Not 26.0, which would render as "26.0" where the other SDKs say "26".
      assertThat(ruleValue("26")).isEqualTo(26L);
      assertThat(ruleValue("26.5")).isEqualTo(26.5);
    }

    @Test
    void a_structured_value_becomes_the_json_text_it_was_sent_as() {
      assertThat(ruleValue("{\"a\":1}")).isEqualTo("{\"a\":1}");
      assertThat(ruleValue("[1,2]")).isEqualTo("[1,2]");
    }

    @Test
    void target_values_render_the_way_every_sdk_renders_them() {
      Config config =
          onlyConfig(
              """
              {"configs":{"k":{"id":"c1","key":"k","type":"string","target":{
                "defaultValue":"off","rules":[{"id":"r1","type":"conditional","conditions":[
                  {"id":"c","attribute":"identifier","operator":"=","targetType":"text",
                   "targetValues":["text", 26, 26.5, true, null]}]}]}}}}
              """);

      AttributeCondition condition =
          (AttributeCondition) ((ConditionalRule) config.target().rules().get(0)).conditions().get(0);
      assertThat(condition.targetValues()).containsExactly("text", "26", "26.5", "true", "");
    }

    @Test
    void a_missing_default_value_becomes_the_empty_string() {
      Config config =
          onlyConfig("{\"configs\":{\"k\":{\"id\":\"c1\",\"key\":\"k\",\"type\":\"string\",\"target\":{}}}}");

      assertThat(config.target().defaultValue()).isEmpty();
    }
  }

  @Nested
  @DisplayName("type constraints")
  class Constraints {

    private static Object constraintsOf(String json) {
      return onlyConfig(
              "{\"configs\":{\"k\":{\"id\":\"c1\",\"key\":\"k\",\"type\":\"string\","
                  + "\"target\":{\"defaultValue\":\"x\",\"rules\":[]},\"typeConstraints\":"
                  + json
                  + "}}}")
          .typeConstraints();
    }

    @Test
    void reads_numeric_bounds_with_their_relations() {
      NumericTypeConstraints constraints =
          (NumericTypeConstraints)
              constraintsOf("{\"min\":{\"relation\":\">=\",\"value\":1},\"max\":{\"relation\":\"<\",\"value\":10}}");

      assertThat(constraints.min().relation()).isEqualTo(">=");
      assertThat(constraints.min().value()).isEqualTo(1.0);
      assertThat(constraints.max().relation()).isEqualTo("<");
      assertThat(constraints.max().value()).isEqualTo(10.0);
    }

    @Test
    void an_absent_bound_is_null() {
      NumericTypeConstraints constraints =
          (NumericTypeConstraints) constraintsOf("{\"min\":{\"relation\":\">\",\"value\":1}}");

      assertThat(constraints.max()).isNull();
    }

    @Test
    void reads_enum_constraints() {
      EnumTypeConstraints constraints =
          (EnumTypeConstraints) constraintsOf("{\"valueType\":\"number\",\"values\":[1,2,3]}");

      assertThat(constraints.valueType()).isEqualTo("number");
      assertThat(constraints.values()).containsExactly("1", "2", "3");
    }

    @Test
    void an_unrecognised_value_type_falls_back_to_string() {
      EnumTypeConstraints constraints =
          (EnumTypeConstraints) constraintsOf("{\"valueType\":\"other\",\"values\":[]}");

      assertThat(constraints.valueType()).isEqualTo("string");
    }

    @Test
    void absent_or_unusable_constraints_are_null() {
      assertThat(constraintsOf("null")).isNull();
      assertThat(constraintsOf("[]")).isNull();
      assertThat(constraintsOf("\"text\"")).isNull();
    }
  }

  @Nested
  @DisplayName("payload fields the SDK does not read")
  class PayloadFieldsTheSdkDoesNotRead {

    private final ConfigEvaluator evaluator = new ConfigEvaluator();

    private static String setWith(String kind) {
      return """
          {"payloadVersion":1,"kind":"%s","environmentId":"env-1","projectId":"proj-1",\
           "configs":{"greeting":{"id":"c1","key":"greeting","type":"string","variations":[],"target":{\
             "environmentId":"env-1","defaultValue":"hello","defaultValueId":"value-id-1","rules":[{\
               "id":"r1","type":"conditional","order":0,"target":"value",\
               "value":"bonjour","valueId":"value-id-2",\
               "conditions":[\
                 {"id":"cond1","kind":"attribute","attribute":"identifier","trait":null,\
                  "operator":"=","targetType":"text","targetValues":["10"]},\
                 {"id":"cond2","kind":"attribute","attribute":"traits","trait":"/plan",\
                  "operator":"is one of","targetType":"text","targetValues":["pro","enterprise"]}\
               ]\
             }]}}}}\
          """
          .formatted(kind);
    }

    private static EvaluationContext contextFor(String identifier, String plan) {
      return new EvaluationContext(Context.builder().id(identifier).trait("plan", plan).build(), null);
    }

    @Test
    void a_full_set_with_condition_kinds_and_a_payload_version_serves_as_before() {
      ConfigBundle bundle = parse(setWith("full"));

      assertThat(bundle.kind()).isEqualTo(ConfigBundle.BundleKind.FULL);
      assertThat(bundle.configs()).containsOnlyKeys("greeting");
      Config config = bundle.configs().get("greeting");
      ConfigState matched = evaluator.evaluate(config, contextFor("10", "pro"));
      assertThat(matched.value()).isEqualTo("bonjour");
      assertThat(matched.valueId()).isEqualTo("value-id-2");
      ConfigState unmatched = evaluator.evaluate(config, contextFor("10", "free"));
      assertThat(unmatched.value()).isEqualTo("hello");
      assertThat(unmatched.valueId()).isEqualTo("value-id-1");
    }

    @Test
    void a_delta_with_condition_kinds_and_a_payload_version_serves_as_before() {
      ConfigBundle bundle = parse(setWith("delta"));

      assertThat(bundle.kind()).isEqualTo(ConfigBundle.BundleKind.DELTA);
      assertThat(bundle.configs()).containsOnlyKeys("greeting");
      Config config = bundle.configs().get("greeting");
      ConfigState matched = evaluator.evaluate(config, contextFor("10", "pro"));
      assertThat(matched.value()).isEqualTo("bonjour");
      assertThat(matched.valueId()).isEqualTo("value-id-2");
      ConfigState unmatched = evaluator.evaluate(config, contextFor("10", "free"));
      assertThat(unmatched.value()).isEqualTo("hello");
      assertThat(unmatched.valueId()).isEqualTo("value-id-1");
    }
  }

  @Nested
  @DisplayName("segments")
  class Segments {

    private static String groupCondition(String domain, String kind) {
      String kindField = kind == null ? "" : "\"kind\":\"" + kind + "\",";
      return "{\"id\":\"g0c0\","
          + kindField
          + "\"attribute\":\"traits\",\"trait\":\"/email\",\"operator\":\"ends with any of\","
          + "\"targetType\":\"text\",\"targetValues\":[\""
          + domain
          + "\"]}";
    }

    private static String configWithSegmentRule(String conditionKind) {
      return "\"configs\":{\"greeting\":{\"id\":\"c1\",\"key\":\"greeting\",\"type\":\"string\","
          + "\"target\":{\"defaultValue\":\"hello\",\"rules\":[{\"id\":\"r1\",\"type\":\"conditional\","
          + "\"order\":0,\"target\":\"value\",\"value\":\"members\",\"conditions\":[{\"id\":\"c-1\","
          + "\"kind\":\""
          + conditionKind
          + "\",\"operator\":\"in\",\"segmentId\":\"segment-1\"}]}]}}}";
    }

    @Test
    void reads_the_segments_section_into_groups_of_attribute_conditions() {
      ConfigBundle bundle =
          parse(
              "{\"configs\":{},\"segments\":{\"segment-1\":{\"groups\":[["
                  + groupCondition("@acme.com", "attribute")
                  + "],["
                  + groupCondition("@beta.com", "attribute")
                  + "]]}}}");

      assertThat(bundle.segments())
          .containsExactly(
              Map.entry(
                  "segment-1",
                  new Segment(
                      List.of(
                          List.of(
                              new AttributeCondition(
                                  "g0c0",
                                  "traits",
                                  "ends with any of",
                                  "text",
                                  List.of("@acme.com"),
                                  "/email")),
                          List.of(
                              new AttributeCondition(
                                  "g0c0",
                                  "traits",
                                  "ends with any of",
                                  "text",
                                  List.of("@beta.com"),
                                  "/email"))))));
    }

    @Test
    void a_payload_without_a_segments_section_carries_no_segments() {
      assertThat(parse("{\"configs\":{}}").segments()).isEmpty();
    }

    @Test
    void a_group_condition_without_a_kind_is_an_attribute_condition() {
      ConfigBundle bundle =
          parse(
              "{\"configs\":{},\"segments\":{\"segment-1\":{\"groups\":[["
                  + groupCondition("@acme.com", null)
                  + "]]}}}");

      assertThat(bundle.segments().get("segment-1").groups().get(0).get(0).attribute())
          .isEqualTo("traits");
    }

    @Test
    void reads_a_segment_condition_in_a_rule() {
      ConfigBundle bundle = parse("{" + configWithSegmentRule("segment") + "}");

      ConditionalRule rule =
          (ConditionalRule) bundle.configs().get("greeting").target().rules().get(0);
      assertThat(rule.conditions()).containsExactly(new SegmentCondition("c-1", "in", "segment-1"));
    }

    @Test
    void an_unreadable_segment_is_skipped_and_logged_and_the_rest_kept() {
      ch.qos.logback.classic.Logger logger =
          (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("bundle-parser-under-test");
      ListAppender<ILoggingEvent> appender = new ListAppender<>();
      appender.start();
      logger.addAppender(appender);
      try {
        ConfigBundle bundle =
            BundleParser.parse(
                "{\"configs\":{},\"segments\":{"
                    + "\"broken\":{\"groups\":[[{\"id\":\"g0c0\",\"kind\":\"attribute\",\"operator\":\"equals\"}]]},"
                    + "\"segment-1\":{\"groups\":[["
                    + groupCondition("@acme.com", "attribute")
                    + "]]}}}",
                logger);

        assertThat(bundle.segments()).containsOnlyKeys("segment-1");
        assertThat(appender.list)
            .anyMatch(
                event ->
                    event.getLevel() == Level.WARN
                        && event.getFormattedMessage().contains("broken"));
      } finally {
        logger.detachAppender(appender);
      }
    }

    @Test
    void a_segment_condition_inside_a_group_makes_the_segment_unreadable() {
      ConfigBundle bundle =
          parse(
              "{\"configs\":{},\"segments\":{\"segment-1\":{\"groups\":[["
                  + "{\"id\":\"g0c0\",\"kind\":\"segment\",\"operator\":\"in\",\"segmentId\":\"other\"}"
                  + "]]}}}");

      assertThat(bundle.segments()).isEmpty();
    }

    @Test
    void a_condition_of_an_unknown_kind_makes_the_config_unreadable() {
      ConfigBundle bundle = parse("{" + configWithSegmentRule("made-up") + "}");

      assertThat(bundle.configs()).isEmpty();
    }
  }
}
