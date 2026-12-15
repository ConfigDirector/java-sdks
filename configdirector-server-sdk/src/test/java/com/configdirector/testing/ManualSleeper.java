package com.configdirector.testing;

import static org.awaitility.Awaitility.await;

import com.configdirector.internal.Sleeper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

public final class ManualSleeper implements Sleeper {

  private static final long STOP_SIGNAL_CHECK_MILLISECONDS = 5;
  private static final Duration REQUESTED_WAITS_TIMEOUT = Duration.ofSeconds(10);

  private final List<Duration> requestedWaits = Collections.synchronizedList(new ArrayList<>());
  private final Semaphore waitsAllowedToElapse = new Semaphore(0);

  @Override
  public boolean stopSignaledWithin(CountDownLatch stopSignal, Duration wait)
      throws InterruptedException {
    requestedWaits.add(wait);
    while (!stopSignal.await(STOP_SIGNAL_CHECK_MILLISECONDS, TimeUnit.MILLISECONDS)) {
      if (waitsAllowedToElapse.tryAcquire()) {
        return false;
      }
    }
    return true;
  }

  public void letTheNextWaitElapse() {
    waitsAllowedToElapse.release();
  }

  public List<Duration> requestedWaits() {
    synchronized (requestedWaits) {
      return new ArrayList<>(requestedWaits);
    }
  }

  public int requestedWaitCount() {
    return requestedWaits().size();
  }

  public void awaitRequestedWaits(int count) {
    await().atMost(REQUESTED_WAITS_TIMEOUT).until(() -> requestedWaitCount() >= count);
  }
}
