package org.opengauss.ograc.exporter.metrics;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

/** One bounded worker pool for periodic collection and HTTP refreshes. */
public final class CollectionScheduler implements AutoCloseable {
  private final ThreadPoolExecutor workers;
  private final ScheduledExecutorService timer;
  private final List<Entry> entries = new ArrayList<>();

  private static final class Entry {
    final MetricCollector collector;
    final long delay;
    long nextRun;
    Future<?> pending;
    Entry(MetricCollector collector) {
      this.collector = collector;
      this.delay = 0; // On-demand only; never submitted by tick().
    }
    Entry(MetricCollector collector, long intervalSeconds) {
      if (intervalSeconds < 1 || intervalSeconds > 86400) {
        throw new IllegalArgumentException("interval must be an integer between 1 and 86400 seconds");
      }
      this.collector = collector;
      this.delay = TimeUnit.SECONDS.toMillis(intervalSeconds);
    }
  }

  public CollectionScheduler(int parallel, int queueCapacity) {
    workers = new ThreadPoolExecutor(parallel, parallel, 0, TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(queueCapacity), task -> daemon(task, "ograc-collection"),
        new ThreadPoolExecutor.AbortPolicy());
    timer = Executors.newSingleThreadScheduledExecutor(task -> daemon(task, "ograc-collection-scheduler"));
  }

  private static Thread daemon(Runnable task, String name) {
    Thread thread = new Thread(task, name);
    thread.setDaemon(true);
    return thread;
  }

  public synchronized void add(MetricCollector collector, long intervalSeconds) {
    for (Entry entry : entries) if (entry.collector == collector) return;
    entries.add(new Entry(collector, intervalSeconds));
  }

  public synchronized void remove(MetricCollector collector) {
    entries.removeIf(entry -> entry.collector == collector);
  }

  public synchronized void addOnDemand(MetricCollector collector) {
    for (Entry entry : entries) if (entry.collector == collector) return;
    entries.add(new Entry(collector));
  }

  public void start() {
    timer.scheduleWithFixedDelay(this::tick, 0, 100, TimeUnit.MILLISECONDS);
  }

  private synchronized void tick() {
    long now = System.currentTimeMillis();
    for (Entry entry : entries) {
      if (entry.delay > 0 && now >= entry.nextRun) submit(entry, -1);
    }
  }

  private Future<?> submit(Entry entry, int toleranceMillis) {
    if (entry.pending != null && !entry.pending.isDone()) return entry.pending;
    try {
      entry.pending = workers.submit(() -> {
        try {
          entry.collector.collectWithin(toleranceMillis);
        } catch (Exception failure) {
          // SqlMetricCollector records query failures; keep the scheduler alive.
        } finally {
          synchronized (CollectionScheduler.this) {
            entry.nextRun = System.currentTimeMillis() + entry.delay;
          }
        }
      });
      return entry.pending;
    } catch (RejectedExecutionException full) {
      // Retry on the next tick. Never execute JDBC work on HTTP or timer threads.
      return null;
    }
  }

  /** Wait at most the given total budget; unfinished work continues in the pool. */
  public void refresh(int toleranceMillis, long waitMillis) throws InterruptedException {
    refresh(null, toleranceMillis, waitMillis);
  }

  public void refresh(List<? extends MetricCollector> selected, int toleranceMillis, long waitMillis) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
    List<Future<?>> pending = new ArrayList<>();
    synchronized (this) {
      for (Entry entry : entries) {
        if (selected != null && !selected.contains(entry.collector)) continue;
        Future<?> task = submit(entry, toleranceMillis);
        if (task != null) pending.add(task);
      }
    }
    for (Future<?> task : pending) {
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0) break;
      try {
        task.get(remaining, TimeUnit.NANOSECONDS);
      } catch (TimeoutException expired) {
        break;
      } catch (ExecutionException | CancellationException ignored) {
        // Return the cache and query health even when refresh fails.
      }
    }
  }

  @Override public void close() {
    timer.shutdownNow();
    workers.shutdownNow();
  }
}
