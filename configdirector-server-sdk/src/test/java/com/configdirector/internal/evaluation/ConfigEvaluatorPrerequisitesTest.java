package com.configdirector.internal.evaluation;

import static org.assertj.core.api.Assertions.assertThat;

import com.configdirector.ConfigType;
import com.configdirector.Context;
import com.configdirector.EvaluationReason;
import com.configdirector.Variation;
import com.configdirector.testing.LogCapture;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ConfigEvaluatorPrerequisitesTest {

  private static final String GATE_ID = "33333333-3333-4333-8333-333333333333";
  private static final String SECOND_GATE_ID = "44444444-4444-4444-8444-444444444444";
  private static final String DEPENDENT_ID = "55555555-5555-4555-8555-555555555555";
  private static final String EXPERIMENT_ID = "77777777-7777-4777-8777-777777777777";

  private static final EvaluationContext USER =
      new EvaluationContext(Context.builder().id("u1").build(), null);
  private static final EvaluationContext CONTEXT_WITHOUT_AN_ID =
      new EvaluationContext(Context.builder().name("Ada").build(), null);

  private final ConfigEvaluator evaluator = new ConfigEvaluator();
  private final LogCapture evaluatorLog = new LogCapture(ConfigEvaluator.class);

  @BeforeEach
  void startCapturingTheLog() {
    evaluatorLog.start();
  }

  @AfterEach
  void stopCapturingTheLog() {
    evaluatorLog.stop();
  }

  private static Config flagServing(String id, String key, String defaultValue) {
    return new Config(
        id,
        key,
        ConfigType.BOOLEAN,
        new TargetingRules(defaultValue, "id-of-" + defaultValue, null, List.of()),
        List.of(),
        null);
  }

  private static Config gateServing(String defaultValue) {
    return flagServing(GATE_ID, "gate", defaultValue);
  }

  private static Config loggingAWarningWhenEvaluated(Config config) {
    Condition broken = new AttributeCondition("c", "identifier", "=", null, List.of("u1"), null);
    Rule brokenRule =
        new ConditionalRule("broken-rule", 1, List.of(broken), "value", "v", null, null, List.of());
    TargetingRules target = config.target();
    return new Config(
        config.id(),
        config.key(),
        config.type(),
        new TargetingRules(
            target.defaultValue(), target.defaultValueId(), null, List.of(brokenRule)),
        List.of(),
        null);
  }

  private static Config gateWithoutAValue() {
    return new Config(GATE_ID, "gate", ConfigType.BOOLEAN, null, List.of(), null);
  }

  private static Prerequisite prerequisiteOn(
      String configId, String operator, String... targetValues) {
    return new Prerequisite(configId, operator, List.of(targetValues));
  }

  private static TargetingRules targetRequiring(
      List<Prerequisite> prerequisites, List<Rule> rules) {
    return new TargetingRules(
        "default",
        "id-of-default",
        null,
        rules,
        prerequisites,
        "not-met",
        "id-of-not-met",
        null);
  }

  private static Config dependentOn(Prerequisite... prerequisites) {
    return new Config(
        DEPENDENT_ID,
        "dependent",
        ConfigType.STRING,
        targetRequiring(List.of(prerequisites), List.of()),
        List.of(),
        null);
  }

  private static Rule everyoneServed(String value, String variationId) {
    return new PercentageRule(
        "rollout-rule",
        0,
        List.of(new Percentage("everyone-share", 100, value, "id-of-" + value, variationId)));
  }

  private static Config experimentRequiringTheGate() {
    return new Config(
        EXPERIMENT_ID,
        "checkout-experiment",
        ConfigType.STRING,
        new TargetingRules(
            "treatment",
            "id-of-treatment",
            "variation-treatment",
            List.of(everyoneServed("treatment", "variation-treatment")),
            List.of(prerequisiteOn(GATE_ID, "is one of", "true")),
            "control",
            "id-of-control",
            "variation-control"),
        List.of(
            new ConfigVariation("variation-control", "control", "Control"),
            new ConfigVariation("variation-treatment", "treatment", "Treatment")),
        null);
  }

  private static String chainConfigId(int position) {
    return "c" + position + "000000-0000-4000-8000-000000000000";
  }

  private static Config chainConfig(int position, TargetingRules target) {
    return new Config(
        chainConfigId(position),
        "chain-" + position,
        ConfigType.STRING,
        target,
        List.of(),
        null);
  }

  private static Config lastChainConfig(int position) {
    return chainConfig(position, new TargetingRules("open", "id-of-open", null, List.of()));
  }

  private static Config chainConfigRequiringTheNext(int position) {
    return chainConfigRequiringTheNext(position, "is one of", "open");
  }

  private static Config chainConfigRequiringTheNext(
      int position, String operator, String targetValue) {
    return chainConfig(
        position,
        new TargetingRules(
            "open",
            "id-of-open",
            null,
            List.of(),
            List.of(prerequisiteOn(chainConfigId(position + 1), operator, targetValue)),
            "closed",
            "id-of-closed",
            null));
  }

  private static Map<String, Config> configsByIdOf(Config... configs) {
    Map<String, Config> configsById = new HashMap<>();
    for (Config config : configs) {
      configsById.put(config.id(), config);
    }
    return configsById;
  }

  private static Map<String, Config> chainOfSixConfigs() {
    return configsByIdOf(
        chainConfigRequiringTheNext(1),
        chainConfigRequiringTheNext(2),
        chainConfigRequiringTheNext(3),
        chainConfigRequiringTheNext(4),
        chainConfigRequiringTheNext(5),
        lastChainConfig(6));
  }

  private ServedConfig serve(Config config, EvaluationContext context, Config... otherConfigs) {
    Map<String, Config> configsById = configsByIdOf(otherConfigs);
    configsById.put(config.id(), config);
    return evaluator.evaluateWithReason(config, context, Map.of(), configsById);
  }

  private static void assertServesTheNotMetValue(ServedConfig served) {
    assertThat(served.state().value()).isEqualTo("not-met");
    assertThat(served.state().valueId()).isEqualTo("id-of-not-met");
    assertThat(served.reason()).isEqualTo(EvaluationReason.PREREQUISITE_NOT_MET);
  }

  private static void assertServesTheDefaultTargetingRuleValue(ServedConfig served) {
    assertThat(served.state().value()).isEqualTo("default");
    assertThat(served.state().valueId()).isEqualTo("id-of-default");
    assertThat(served.reason()).isEqualTo(EvaluationReason.FOUND_MATCH);
  }

  @Test
  void serves_the_not_met_value_with_its_value_id_when_the_served_value_is_not_listed() {
    ServedConfig served =
        serve(
            dependentOn(prerequisiteOn(GATE_ID, "is one of", "true")), USER, gateServing("false"));

    assertServesTheNotMetValue(served);
  }

  @Test
  void runs_the_rules_of_a_config_whose_prerequisite_is_met() {
    Config dependent =
        new Config(
            DEPENDENT_ID,
            "dependent",
            ConfigType.STRING,
            targetRequiring(
                List.of(prerequisiteOn(GATE_ID, "is one of", "true")),
                List.of(everyoneServed("rollout", null))),
            List.of(),
            null);

    ServedConfig served = serve(dependent, USER, gateServing("true"));

    assertThat(served.state().value()).isEqualTo("rollout");
    assertThat(served.state().ruleId()).isEqualTo("rollout-rule");
    assertThat(served.state().shareId()).isEqualTo("everyone-share");
    assertThat(served.reason()).isEqualTo(EvaluationReason.FOUND_MATCH);
  }

  @Test
  void serves_the_not_met_values_variation_and_no_rule_or_share_of_the_configs_own_rollout() {
    ServedConfig served = serve(experimentRequiringTheGate(), USER, gateServing("false"));

    assertThat(served.state().value()).isEqualTo("control");
    assertThat(served.state().valueId()).isEqualTo("id-of-control");
    assertThat(served.state().variation()).isEqualTo(new Variation("variation-control", "Control"));
    assertThat(served.state().ruleId()).isNull();
    assertThat(served.state().shareId()).isNull();
    assertThat(served.reason()).isEqualTo(EvaluationReason.PREREQUISITE_NOT_MET);
  }

  @Test
  void serves_the_not_met_value_when_no_configs_are_given_to_look_the_prerequisite_config_up_in() {
    Config dependent = dependentOn(prerequisiteOn(GATE_ID, "is one of", "true"));

    assertThat(evaluator.evaluate(dependent, USER).value()).isEqualTo("not-met");
  }

  @Test
  void runs_the_rules_of_a_config_whose_prerequisites_list_is_empty() {
    assertServesTheDefaultTargetingRuleValue(serve(dependentOn(), USER));
  }

  @Test
  void meets_a_chain_of_five_configs() {
    ServedConfig served =
        serve(
            chainConfigRequiringTheNext(1),
            USER,
            chainConfigRequiringTheNext(2),
            chainConfigRequiringTheNext(3),
            chainConfigRequiringTheNext(4),
            lastChainConfig(5));

    assertThat(served.state().value()).isEqualTo("open");
    assertThat(served.reason()).isEqualTo(EvaluationReason.FOUND_MATCH);
  }

  @Test
  void evaluates_the_fifth_config_of_a_chain() {
    serve(
        chainConfigRequiringTheNext(1),
        USER,
        chainConfigRequiringTheNext(2),
        chainConfigRequiringTheNext(3),
        chainConfigRequiringTheNext(4),
        loggingAWarningWhenEvaluated(lastChainConfig(5)));

    assertThat(evaluatorLog.warnings())
        .singleElement()
        .satisfies(warning -> assertThat(warning).contains("for chain-5."));
  }

  @Test
  void does_not_evaluate_the_sixth_config_of_a_chain() {
    Map<String, Config> chain = chainOfSixConfigs();
    chain.put(chainConfigId(6), loggingAWarningWhenEvaluated(lastChainConfig(6)));

    ServedConfig served =
        evaluator.evaluateWithReason(chainConfigRequiringTheNext(1), USER, Map.of(), chain);

    assertThat(evaluatorLog.warnings()).isEmpty();
    assertThat(served.state().value()).isEqualTo("closed");
    assertThat(served.reason()).isEqualTo(EvaluationReason.PREREQUISITE_NOT_MET);
  }

  @Test
  void does_not_meet_is_not_one_of_on_the_sixth_config_of_a_chain() {
    Map<String, Config> chain = chainOfSixConfigs();
    chain.put(chainConfigId(5), chainConfigRequiringTheNext(5, "is NOT one of", "shut"));

    ServedConfig served =
        evaluator.evaluateWithReason(chainConfigRequiringTheNext(1), USER, Map.of(), chain);

    assertThat(served.state().value()).isEqualTo("closed");
    assertThat(served.reason()).isEqualTo(EvaluationReason.PREREQUISITE_NOT_MET);
  }

  @Test
  void meets_a_chain_of_six_configs_when_it_is_evaluated_from_its_second_config() {
    ServedConfig served =
        evaluator.evaluateWithReason(
            chainConfigRequiringTheNext(2), USER, Map.of(), chainOfSixConfigs());

    assertThat(served.state().value()).isEqualTo("open");
    assertThat(served.reason()).isEqualTo(EvaluationReason.FOUND_MATCH);
  }

  @Test
  void serves_the_not_met_value_of_a_config_that_is_its_own_prerequisite() {
    ServedConfig served =
        serve(dependentOn(prerequisiteOn(DEPENDENT_ID, "is one of", "default")), USER);

    assertServesTheNotMetValue(served);
  }

  @Test
  void meets_is_not_one_of_when_the_served_value_is_not_listed() {
    ServedConfig served =
        serve(
            dependentOn(prerequisiteOn(GATE_ID, "is NOT one of", "true")),
            USER,
            gateServing("false"));

    assertServesTheDefaultTargetingRuleValue(served);
  }

  @Test
  void does_not_meet_is_not_one_of_when_the_served_value_is_listed() {
    ServedConfig served =
        serve(
            dependentOn(prerequisiteOn(GATE_ID, "is NOT one of", "true")),
            USER,
            gateServing("true"));

    assertServesTheNotMetValue(served);
  }

  @Test
  void matches_is_one_of_without_regard_to_case() {
    ServedConfig served =
        serve(dependentOn(prerequisiteOn(GATE_ID, "IS ONE OF", "true")), USER, gateServing("true"));

    assertServesTheDefaultTargetingRuleValue(served);
  }

  @Test
  void does_not_meet_a_prerequisite_whose_operator_it_does_not_know() {
    ServedConfig served =
        serve(dependentOn(prerequisiteOn(GATE_ID, "equals", "true")), USER, gateServing("true"));

    assertServesTheNotMetValue(served);
  }

  @Test
  void compares_the_served_value_by_exact_text() {
    ServedConfig served =
        serve(dependentOn(prerequisiteOn(GATE_ID, "is one of", "True")), USER, gateServing("true"));

    assertServesTheNotMetValue(served);
  }

  @Test
  void does_not_meet_is_one_of_when_the_prerequisite_config_is_not_among_the_configs_given() {
    assertServesTheNotMetValue(
        serve(dependentOn(prerequisiteOn(GATE_ID, "is one of", "true")), USER));
  }

  @Test
  void does_not_meet_is_not_one_of_when_the_prerequisite_config_is_not_among_the_configs_given() {
    assertServesTheNotMetValue(
        serve(dependentOn(prerequisiteOn(GATE_ID, "is NOT one of", "true")), USER));
  }

  @Test
  void meets_is_not_one_of_when_the_prerequisite_config_serves_no_value() {
    ServedConfig served =
        serve(
            dependentOn(prerequisiteOn(GATE_ID, "is NOT one of", "true")),
            USER,
            gateWithoutAValue());

    assertServesTheDefaultTargetingRuleValue(served);
  }

  @Test
  void does_not_meet_is_one_of_when_the_prerequisite_config_serves_no_value() {
    ServedConfig served =
        serve(
            dependentOn(prerequisiteOn(GATE_ID, "is one of", "true")), USER, gateWithoutAValue());

    assertServesTheNotMetValue(served);
  }

  @Test
  void serves_the_not_met_value_when_only_the_first_of_two_prerequisites_is_not_met() {
    ServedConfig served =
        serve(
            dependentOn(
                prerequisiteOn(GATE_ID, "is one of", "true"),
                prerequisiteOn(SECOND_GATE_ID, "is one of", "true")),
            USER,
            gateServing("false"),
            flagServing(SECOND_GATE_ID, "second-gate", "true"));

    assertServesTheNotMetValue(served);
  }

  @Test
  void serves_the_not_met_value_when_only_the_second_of_two_prerequisites_is_not_met() {
    ServedConfig served =
        serve(
            dependentOn(
                prerequisiteOn(GATE_ID, "is one of", "true"),
                prerequisiteOn(SECOND_GATE_ID, "is one of", "true")),
            USER,
            gateServing("true"),
            flagServing(SECOND_GATE_ID, "second-gate", "false"));

    assertServesTheNotMetValue(served);
  }

  @Test
  void does_not_check_the_prerequisites_after_the_first_one_that_is_not_met() {
    ServedConfig served =
        serve(
            dependentOn(
                prerequisiteOn(GATE_ID, "is one of", "true"),
                prerequisiteOn(SECOND_GATE_ID, "is one of", "true")),
            USER,
            loggingAWarningWhenEvaluated(gateServing("false")),
            loggingAWarningWhenEvaluated(flagServing(SECOND_GATE_ID, "second-gate", "true")));

    assertThat(evaluatorLog.warnings())
        .singleElement()
        .satisfies(warning -> assertThat(warning).contains("for gate."));
    assertServesTheNotMetValue(served);
  }

  @Test
  void checks_the_prerequisites_in_list_order() {
    serve(
        dependentOn(
            prerequisiteOn(GATE_ID, "is one of", "true"),
            prerequisiteOn(SECOND_GATE_ID, "is one of", "true")),
        USER,
        loggingAWarningWhenEvaluated(gateServing("true")),
        loggingAWarningWhenEvaluated(flagServing(SECOND_GATE_ID, "second-gate", "true")));

    assertThat(evaluatorLog.warnings())
        .satisfiesExactly(
            warning -> assertThat(warning).contains("for gate."),
            warning -> assertThat(warning).contains("for second-gate."));
  }

  @Test
  void runs_the_rules_when_both_of_two_prerequisites_are_met() {
    ServedConfig served =
        serve(
            dependentOn(
                prerequisiteOn(GATE_ID, "is one of", "true"),
                prerequisiteOn(SECOND_GATE_ID, "is one of", "true")),
            USER,
            gateServing("true"),
            flagServing(SECOND_GATE_ID, "second-gate", "true"));

    assertServesTheDefaultTargetingRuleValue(served);
  }

  @Test
  void compares_a_prerequisite_config_that_fails_its_own_prerequisites_by_its_not_met_value() {
    ServedConfig served =
        serve(
            dependentOn(prerequisiteOn(EXPERIMENT_ID, "is one of", "control")),
            USER,
            experimentRequiringTheGate(),
            gateServing("false"));

    assertServesTheDefaultTargetingRuleValue(served);
  }

  @Test
  void keeps_the_configs_own_reason_when_a_rollout_inside_the_prerequisite_config_was_skipped() {
    Config gateWithARollout =
        new Config(
            GATE_ID,
            "gate",
            ConfigType.BOOLEAN,
            new TargetingRules(
                "true", "id-of-true", null, List.of(everyoneServed("false", null))),
            List.of(),
            null);

    ServedConfig served =
        serve(
            dependentOn(prerequisiteOn(GATE_ID, "is one of", "true")),
            CONTEXT_WITHOUT_AN_ID,
            gateWithARollout);

    assertServesTheDefaultTargetingRuleValue(served);
  }
}
