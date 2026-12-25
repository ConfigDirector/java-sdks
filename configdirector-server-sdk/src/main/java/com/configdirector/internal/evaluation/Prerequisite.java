package com.configdirector.internal.evaluation;

import java.util.List;
import java.util.Objects;

public record Prerequisite(String configId, String operator, List<String> targetValues) {

  public Prerequisite {
    Objects.requireNonNull(configId, "configId");
    Objects.requireNonNull(operator, "operator");
    targetValues = targetValues == null ? List.of() : List.copyOf(targetValues);
  }
}
