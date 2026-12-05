package org.opengauss.ograc.exporter.metrics;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

public class CollectionSchedulerTest {
  @Test public void rejectsInvalidIntervalsInsteadOfSilentlySchedulingEverySecond() {
    try (CollectionScheduler scheduler = new CollectionScheduler(1, 1)) {
      for (long interval : new long[] {0, -1, 86401, Long.MAX_VALUE}) {
        try {
          scheduler.add(tolerance -> {}, interval);
          fail("Expected invalid interval: " + interval);
        } catch (IllegalArgumentException expected) {
          assertTrue(expected.getMessage().contains("interval"));
        }
      }
    }
  }

  @Test public void refreshSelectsOnlyRequestedTargetAndRemovalStopsScheduling() throws Exception {
    AtomicInteger first = new AtomicInteger(), second = new AtomicInteger();
    MetricCollector a = tolerance -> first.incrementAndGet();
    MetricCollector b = tolerance -> second.incrementAndGet();
    try (CollectionScheduler scheduler = new CollectionScheduler(2, 8)) {
      scheduler.add(a, 60); scheduler.add(b, 60);
      scheduler.refresh(java.util.Collections.singletonList(a), -1, 1000);
      assertEquals(1, first.get()); assertEquals(0, second.get());
      scheduler.remove(a);
      scheduler.refresh(-1, 1000);
      assertEquals(1, first.get()); assertEquals(1, second.get());
    }
  }

  @Test public void deduplicatesRefreshAndBoundsWait() throws Exception {
    CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    AtomicInteger calls = new AtomicInteger();
    try (CollectionScheduler scheduler = new CollectionScheduler(1, 1)) {
      scheduler.add(tolerance -> {
        calls.incrementAndGet(); entered.countDown();
        try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
      }, 60);
      scheduler.start();
      assertTrue(entered.await(2, TimeUnit.SECONDS));
      long started = System.nanoTime();
      scheduler.refresh(5000, 50);
      scheduler.refresh(5000, 50);
      assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1000);
      assertEquals(1, calls.get());
      release.countDown();
    } finally { release.countDown(); }
  }

  @Test public void fullQueueRetriesWithoutRunningOnCaller() throws Exception {
    CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    CountDownLatch completed = new CountDownLatch(3);
    try (CollectionScheduler scheduler = new CollectionScheduler(1, 1)) {
      scheduler.add(tolerance -> {
        entered.countDown();
        try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        completed.countDown();
      }, 60);
      for (int i = 0; i < 2; i++) scheduler.add(tolerance -> {
        assertEquals("ograc-collection", Thread.currentThread().getName());
        completed.countDown();
      }, 60);
      scheduler.start();
      assertTrue(entered.await(2, TimeUnit.SECONDS));
      scheduler.refresh(5000, 20);
      release.countDown();
      assertTrue(completed.await(3, TimeUnit.SECONDS));
    } finally { release.countDown(); }
  }

  @Test public void limitsConcurrentQueries() throws Exception {
    AtomicInteger running = new AtomicInteger(), peak = new AtomicInteger();
    CountDownLatch entered = new CountDownLatch(2), release = new CountDownLatch(1);
    try (CollectionScheduler scheduler = new CollectionScheduler(2, 10)) {
      for (int i = 0; i < 10; i++) scheduler.add(tolerance -> {
        int count = running.incrementAndGet(); peak.accumulateAndGet(count, Math::max);
        entered.countDown();
        try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        finally { running.decrementAndGet(); }
      }, 60);
      scheduler.start();
      assertTrue(entered.await(2, TimeUnit.SECONDS));
      assertEquals(2, peak.get());
      release.countDown();
    } finally { release.countDown(); }
  }
}
