package com.configdirector.internal;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

@FunctionalInterface
public interface Sleeper {

  Sleeper REAL_TIME = (stopSignal, wait) -> stopSignal.await(wait.toNanos(), TimeUnit.NANOSECONDS);

  boolean stopSignaledWithin(CountDownLatch stopSignal, Duration wait) throws InterruptedException;
}
