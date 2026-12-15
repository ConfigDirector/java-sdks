package com.configdirector.internal.transport;

import com.configdirector.internal.SdkIdentity;
import com.configdirector.internal.Sleeper;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import org.slf4j.Logger;

public record TransportOptions(
    String serverSdkKey,
    String baseUrl,
    SdkIdentity identity,
    Map<String, String> metaContext,
    Logger logger,
    Consumer<ConfigBundle> onBundle,
    // Owned by the client and shared with the telemetry reporter: both talk to the same host.
    HttpClient http,
    Duration pollingInterval,
    Sleeper sleeper,
    DoubleSupplier randomFractions) {

  public TransportOptions {
    Objects.requireNonNull(serverSdkKey, "serverSdkKey");
    Objects.requireNonNull(baseUrl, "baseUrl");
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(logger, "logger");
    Objects.requireNonNull(onBundle, "onBundle");
    Objects.requireNonNull(http, "http");
    Objects.requireNonNull(pollingInterval, "pollingInterval");
    Objects.requireNonNull(sleeper, "sleeper");
    Objects.requireNonNull(randomFractions, "randomFractions");
    metaContext = metaContext == null ? Map.of() : Map.copyOf(metaContext);
  }

  public TransportOptions(
      String serverSdkKey,
      String baseUrl,
      SdkIdentity identity,
      Map<String, String> metaContext,
      Logger logger,
      Consumer<ConfigBundle> onBundle,
      HttpClient http,
      Duration pollingInterval) {
    this(
        serverSdkKey,
        baseUrl,
        identity,
        metaContext,
        logger,
        onBundle,
        http,
        pollingInterval,
        Sleeper.REAL_TIME,
        Retries.RANDOM_FRACTIONS);
  }

  public TransportOptions withPollingInterval(Duration interval) {
    return new TransportOptions(
        serverSdkKey,
        baseUrl,
        identity,
        metaContext,
        logger,
        onBundle,
        http,
        interval,
        sleeper,
        randomFractions);
  }

  public TransportOptions withSleeperAndRandomFractions(
      Sleeper sleeper, DoubleSupplier randomFractions) {
    return new TransportOptions(
        serverSdkKey,
        baseUrl,
        identity,
        metaContext,
        logger,
        onBundle,
        http,
        pollingInterval,
        sleeper,
        randomFractions);
  }

  public Map<String, String> requestHeaders() {
    return Transports.requestHeaders(identity);
  }
}
