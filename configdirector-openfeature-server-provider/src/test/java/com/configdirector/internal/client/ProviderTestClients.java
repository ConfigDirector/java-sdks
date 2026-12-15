package com.configdirector.internal.client;

import com.configdirector.ConfigDirectorClient;
import com.configdirector.ConnectionOptions;
import com.configdirector.internal.SdkIdentity;
import com.configdirector.internal.Sleeper;
import com.configdirector.internal.telemetry.ScheduledTelemetryCollector;
import com.configdirector.internal.transport.Transports;
import org.slf4j.Logger;

public final class ProviderTestClients {

  private ProviderTestClients() {}

  public static ConfigDirectorClient clientWaitingOn(
      Sleeper sleeper, double randomFraction, ConnectionOptions connection, Logger logger) {
    return new DefaultConfigDirectorClient(
        "sdk-key",
        new SdkIdentity("java-openfeature-server-provider", "test"),
        null,
        connection,
        null,
        logger,
        (mode, options) ->
            Transports.create(
                mode, options.withSleeperAndRandomFractions(sleeper, () -> randomFraction)),
        ScheduledTelemetryCollector::new);
  }
}
