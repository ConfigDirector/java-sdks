package com.configdirector.openfeature;

import com.configdirector.internal.Sleeper;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

final class ManualSleeper implements Sleeper {

  private static final long STOP_SIGNAL_CHECK_MILLISECONDS = 5;

  private final Semaphore waitsAllowedToElapse = new Semaphore(0);

  @Override
  public boolean stopSignaledWithin(CountDownLatch stopSignal, Duration wait)
      throws InterruptedException {
    while (!stopSignal.await(STOP_SIGNAL_CHECK_MILLISECONDS, TimeUnit.MILLISECONDS)) {
      if (waitsAllowedToElapse.tryAcquire()) {
        return false;
      }
    }
    return true;
  }

  void letTheNextWaitElapse() {
    waitsAllowedToElapse.release();
  }
}
