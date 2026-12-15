package com.configdirector.internal.telemetry;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.Delayed;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

final class ManualScheduler extends AbstractExecutorService implements ScheduledExecutorService {

  private final Object lock = new Object();
  private final List<ManualTask> tasks = new ArrayList<>();
  private long nowMilliseconds;
  private boolean shutdown;

  void advanceBy(Duration elapsed) {
    long targetMilliseconds;
    synchronized (lock) {
      targetMilliseconds = nowMilliseconds + elapsed.toMillis();
    }
    Optional<ManualTask> due = nextTaskDueBy(targetMilliseconds);
    while (due.isPresent()) {
      due.get().run();
      due = nextTaskDueBy(targetMilliseconds);
    }
    synchronized (lock) {
      nowMilliseconds = targetMilliseconds;
    }
  }

  int pendingTaskCount() {
    synchronized (lock) {
      return (int) tasks.stream().filter(task -> !task.isDone()).count();
    }
  }

  @Override
  public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
    ManualTask task = taskDueAfter(command, unit.toMillis(delay));
    add(task);
    return task;
  }

  @Override
  public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
    throw new UnsupportedOperationException("The collector schedules runnables only");
  }

  @Override
  public ScheduledFuture<?> scheduleAtFixedRate(
      Runnable command, long initialDelay, long period, TimeUnit unit) {
    throw new UnsupportedOperationException("The collector schedules one task at a time");
  }

  @Override
  public ScheduledFuture<?> scheduleWithFixedDelay(
      Runnable command, long initialDelay, long delay, TimeUnit unit) {
    throw new UnsupportedOperationException("The collector schedules one task at a time");
  }

  @Override
  public void execute(Runnable command) {
    add(taskDueAfter(command, 0));
  }

  @Override
  public void shutdown() {
    synchronized (lock) {
      shutdown = true;
    }
  }

  @Override
  public List<Runnable> shutdownNow() {
    shutdown();
    return List.of();
  }

  @Override
  public boolean isShutdown() {
    synchronized (lock) {
      return shutdown;
    }
  }

  @Override
  public boolean isTerminated() {
    return isShutdown() && pendingTaskCount() == 0;
  }

  @Override
  public boolean awaitTermination(long timeout, TimeUnit unit) {
    advanceBy(Duration.ZERO);
    return true;
  }

  private ManualTask taskDueAfter(Runnable command, long delayMilliseconds) {
    synchronized (lock) {
      return new ManualTask(this, command, nowMilliseconds + delayMilliseconds, tasks.size());
    }
  }

  private void add(ManualTask task) {
    synchronized (lock) {
      if (shutdown) {
        throw new RejectedExecutionException("The scheduler is shut down");
      }
      tasks.add(task);
    }
  }

  private long millisecondsUntil(long dueAtMilliseconds) {
    synchronized (lock) {
      return dueAtMilliseconds - nowMilliseconds;
    }
  }

  private Optional<ManualTask> nextTaskDueBy(long targetMilliseconds) {
    synchronized (lock) {
      Optional<ManualTask> next =
          tasks.stream()
              .filter(task -> !task.isDone() && task.dueAtMilliseconds <= targetMilliseconds)
              .min(
                  Comparator.comparingLong((ManualTask task) -> task.dueAtMilliseconds)
                      .thenComparingInt(task -> task.order));
      if (next.isPresent()) {
        nowMilliseconds = Math.max(nowMilliseconds, next.get().dueAtMilliseconds);
      }
      return next;
    }
  }

  private static final class ManualTask implements ScheduledFuture<Object> {

    private final ManualScheduler scheduler;
    private final Runnable command;
    private final long dueAtMilliseconds;
    private final int order;
    private final AtomicBoolean canceled = new AtomicBoolean();
    private final AtomicBoolean started = new AtomicBoolean();

    ManualTask(ManualScheduler scheduler, Runnable command, long dueAtMilliseconds, int order) {
      this.scheduler = scheduler;
      this.command = command;
      this.dueAtMilliseconds = dueAtMilliseconds;
      this.order = order;
    }

    void run() {
      if (!canceled.get() && started.compareAndSet(false, true)) {
        command.run();
      }
    }

    @Override
    public long getDelay(TimeUnit unit) {
      return unit.convert(scheduler.millisecondsUntil(dueAtMilliseconds), TimeUnit.MILLISECONDS);
    }

    @Override
    public int compareTo(Delayed other) {
      int byDelay =
          Long.compare(getDelay(TimeUnit.MILLISECONDS), other.getDelay(TimeUnit.MILLISECONDS));
      if (byDelay != 0 || !(other instanceof ManualTask task)) {
        return byDelay;
      }
      return Integer.compare(order, task.order);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof ManualTask task
          && task.scheduler == scheduler
          && task.order == order;
    }

    @Override
    public int hashCode() {
      return order;
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
      if (started.get()) {
        return false;
      }
      canceled.set(true);
      return true;
    }

    @Override
    public boolean isCancelled() {
      return canceled.get();
    }

    @Override
    public boolean isDone() {
      return canceled.get() || started.get();
    }

    @Override
    public Object get() {
      throw new UnsupportedOperationException("Nothing waits on a scheduled flush");
    }

    @Override
    public Object get(long timeout, TimeUnit unit) {
      throw new UnsupportedOperationException("Nothing waits on a scheduled flush");
    }
  }
}
