package com.configdirector.internal.transport;

import java.time.Duration;

public interface Transport extends AutoCloseable {

  Duration CLOSE_TIMEOUT = Duration.ofSeconds(5);

  void connect(Duration timeout);

  boolean isConnected();

  // Waits up to `timeout` for a request already on the wire; Duration.ZERO does not wait.
  void close(Duration timeout);

  @Override
  default void close() {
    close(CLOSE_TIMEOUT);
  }
}
