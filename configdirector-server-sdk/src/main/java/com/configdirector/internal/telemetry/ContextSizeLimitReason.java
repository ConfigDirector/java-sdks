package com.configdirector.internal.telemetry;

import java.util.Locale;

enum ContextSizeLimitReason {
  IDENTIFIER_TOO_LONG,
  NAME_TOO_LONG,
  TRAITS_TOO_LARGE;

  String wireName() {
    return name().toLowerCase(Locale.ROOT).replace('_', '-');
  }
}
