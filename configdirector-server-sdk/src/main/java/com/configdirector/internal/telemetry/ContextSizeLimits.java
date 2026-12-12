package com.configdirector.internal.telemetry;

import com.configdirector.Context;
import java.nio.charset.StandardCharsets;
import java.util.Map;

final class ContextSizeLimits {

  private static final int IDENTIFIER_MAXIMUM_CHARACTERS = 256;
  private static final int NAME_MAXIMUM_CHARACTERS = 256;
  private static final int TRAITS_MAXIMUM_JSON_BYTES = 65_536;

  private ContextSizeLimits() {}

  static ContextSizeLimitReason firstSizeLimitPassedBy(Context context) {
    if (hasMoreCharactersThan(IDENTIFIER_MAXIMUM_CHARACTERS, context.id())) {
      return ContextSizeLimitReason.IDENTIFIER_TOO_LONG;
    }
    if (hasMoreCharactersThan(NAME_MAXIMUM_CHARACTERS, context.name())) {
      return ContextSizeLimitReason.NAME_TOO_LONG;
    }
    if (hasMoreJsonBytesThan(TRAITS_MAXIMUM_JSON_BYTES, context.traits())) {
      return ContextSizeLimitReason.TRAITS_TOO_LARGE;
    }
    return null;
  }

  private static boolean hasMoreCharactersThan(int maximumCharacters, String text) {
    return text != null && text.codePointCount(0, text.length()) > maximumCharacters;
  }

  private static boolean hasMoreJsonBytesThan(int maximumBytes, Map<String, Object> traits) {
    try {
      return TelemetryJson.stringify(traits).getBytes(StandardCharsets.UTF_8).length > maximumBytes;
    } catch (RuntimeException | StackOverflowError unwritable) {
      return false;
    }
  }
}
