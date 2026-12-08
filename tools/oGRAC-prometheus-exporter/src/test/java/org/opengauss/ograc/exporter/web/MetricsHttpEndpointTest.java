package org.opengauss.ograc.exporter.web;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.github.theprez.jcmdutils.AppLogger;
import io.prometheus.client.CollectorRegistry;
import io.prometheus.client.Gauge;
import org.junit.Test;
import org.opengauss.ograc.exporter.metrics.MetricCollector;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class MetricsHttpEndpointTest {
  @Test
  public void refreshWorksForLegacyAndDynamicRoutesAndKeepsTargetsIsolated() throws Exception {
    // Cover both legacy constructors, both dynamic routes, and the main shared-scheduler path.
    for (int mode = 0; mode < 5; mode++) {
      CollectorRegistry first = new CollectorRegistry(), second = new CollectorRegistry();
      Gauge value = Gauge.build().name("refresh_value").help("Refreshed value").register(first);
      AtomicInteger calls = new AtomicInteger(), otherCalls = new AtomicInteger();
      MetricCollector collector = tolerance -> {
        assertEquals(5000, tolerance);
        value.set(calls.incrementAndGet());
      };
      MetricCollector other = tolerance -> otherCalls.incrementAndGet();
      List<MetricCollector> collectors = Collections.singletonList(collector);
      List<MetricsHttpEndpoint.Target> targets = Arrays.asList(
          new MetricsHttpEndpoint.Target("first", first, collectors),
          new MetricsHttpEndpoint.Target("second", second, Collections.singletonList(other)));
      int port = availablePort();
      boolean multi = mode == 1 || mode == 3;
      MetricsHttpEndpoint endpoint;
      if (mode == 0) endpoint = new MetricsHttpEndpoint(AppLogger.getSingleton(false), first, port, collectors);
      else if (mode == 1) endpoint = new MetricsHttpEndpoint(AppLogger.getSingleton(false), port, targets);
      else endpoint = new MetricsHttpEndpoint(AppLogger.getSingleton(false), port, multi,
          targets, () -> "reloaded");
      org.opengauss.ograc.exporter.metrics.CollectionScheduler shared = null;
      try {
        if (mode == 4) {
          shared = new org.opengauss.ograc.exporter.metrics.CollectionScheduler(1, 8);
          shared.add(collector, 60); shared.add(other, 60);
          endpoint.useScheduler(shared, 10);
        }
        endpoint.start();
        String suffix = multi ? "/first" : "";
        assertTrue(get("/metrics" + suffix, port).contains("refresh_value 0.0"));
        assertEquals(0, calls.get());
        assertTrue(get("/metrics_now" + suffix, port).contains("refresh_value 1.0"));
        assertTrue(get("/metrics_now" + suffix, port).contains("refresh_value 2.0"));
        assertEquals(2, calls.get());
        assertEquals(0, otherCalls.get());
      } finally {
        endpoint.stopQuietly();
        if (shared != null) shared.close();
      }
    }
  }
  @Test
  public void servesEachTargetFromItsOwnRegistry() throws Exception {
    CollectorRegistry firstRegistry = registryWithValue(11);
    CollectorRegistry secondRegistry = registryWithValue(22);
    int port = availablePort();
    List<MetricsHttpEndpoint.Target> targets = Arrays.asList(
        new MetricsHttpEndpoint.Target("cluster_a_db1", firstRegistry, Collections.<MetricCollector>emptyList()),
        new MetricsHttpEndpoint.Target("cluster_b_db2", secondRegistry, Collections.<MetricCollector>emptyList()));
    MetricsHttpEndpoint endpoint = new MetricsHttpEndpoint(AppLogger.getSingleton(false), port, targets);
    try {
      endpoint.start();
      assertTrue(get("/metrics/cluster_a_db1", port).contains("sample_value 11.0"));
      assertTrue(get("/metrics/cluster_b_db2", port).contains("sample_value 22.0"));
      assertEquals(404, status("/metrics/not_configured", port));
    } finally {
      endpoint.stopQuietly();
    }
  }

  @Test
  public void dynamicRoutesUseTheUpdatedTargetSet() throws Exception {
    int port = availablePort();
    MetricsHttpEndpoint endpoint = new MetricsHttpEndpoint(AppLogger.getSingleton(false), port, true,
        Collections.singletonList(new MetricsHttpEndpoint.Target("old_target", registryWithValue(7),
            Collections.<MetricCollector>emptyList())), () -> "reloaded");
    try {
      endpoint.start();
      assertTrue(get("/metrics/old_target", port).contains("sample_value 7.0"));
      endpoint.replaceTargets(Collections.singletonList(new MetricsHttpEndpoint.Target("new_target",
          registryWithValue(9), Collections.<MetricCollector>emptyList())));
      assertEquals(404, status("/metrics/old_target", port));
      assertTrue(get("/metrics/new_target", port).contains("sample_value 9.0"));
    } finally {
      endpoint.stopQuietly();
    }
  }

  @Test
  public void replacedCollectorsAreReleasedAndLateRefreshCannotRegisterThemAgain() throws Exception {
    AtomicInteger oldCalls = new AtomicInteger(), newCalls = new AtomicInteger(), keptCalls = new AtomicInteger();
    MetricCollector old = tolerance -> oldCalls.incrementAndGet();
    MetricCollector replacement = tolerance -> newCalls.incrementAndGet();
    MetricCollector kept = tolerance -> keptCalls.incrementAndGet();
    MetricsHttpEndpoint endpoint = new MetricsHttpEndpoint(AppLogger.getSingleton(false), 0, true,
        Collections.singletonList(new MetricsHttpEndpoint.Target("old", registryWithValue(7),
            Arrays.asList(old, kept))), () -> "reloaded");
    try {
      java.lang.reflect.Field field = MetricsHttpEndpoint.class.getDeclaredField("scheduler");
      field.setAccessible(true);
      org.opengauss.ograc.exporter.metrics.CollectionScheduler scheduler =
          (org.opengauss.ograc.exporter.metrics.CollectionScheduler) field.get(endpoint);
      endpoint.replaceTargets(Collections.singletonList(new MetricsHttpEndpoint.Target("new",
          registryWithValue(9), Arrays.asList(replacement, kept))));
      // Simulate an HTTP request that selected the old target before replacement,
      // but reaches refreshCollectors only after replacement has completed.
      java.lang.reflect.Method refresh = MetricsHttpEndpoint.class.getDeclaredMethod("refreshCollectors", List.class);
      refresh.setAccessible(true);
      refresh.invoke(endpoint, Collections.singletonList(old));
      assertEquals(0, oldCalls.get());
      scheduler.refresh(0, 1000);
      assertEquals(0, oldCalls.get());
      assertEquals(1, newCalls.get());
      assertEquals(1, keptCalls.get());
      endpoint.replaceTargets(Collections.emptyList());
      scheduler.refresh(0, 1000);
      assertEquals(1, newCalls.get());
      assertEquals(1, keptCalls.get());
    } finally {
      endpoint.stopQuietly();
    }
  }

  @Test
  public void anonymousReloadRequestIsRejected() throws Exception {
    AtomicBoolean reloaded = new AtomicBoolean(false);
    int port = availablePort();
    MetricsHttpEndpoint endpoint = new MetricsHttpEndpoint(AppLogger.getSingleton(false), port, false,
        Collections.singletonList(new MetricsHttpEndpoint.Target("single", registryWithValue(1),
            Collections.<MetricCollector>emptyList())), () -> {
              reloaded.set(true);
              return "reloaded";
            }, "test-token");
    try {
      endpoint.start();
      assertEquals(401, postStatus("/-/reload", port, null));
      assertFalse(reloaded.get());
    } finally {
      endpoint.stopQuietly();
    }
  }

  @Test
  public void authenticatedLocalPostTriggersReloadHandler() throws Exception {
    AtomicBoolean reloaded = new AtomicBoolean(false);
    int port = availablePort();
    MetricsHttpEndpoint endpoint = new MetricsHttpEndpoint(AppLogger.getSingleton(false), port, true,
        Collections.singletonList(new MetricsHttpEndpoint.Target("target", registryWithValue(1),
            Collections.<MetricCollector>emptyList())), () -> {
              reloaded.set(true);
              return "reloaded";
            }, "test-token");
    try {
      endpoint.start();
      assertEquals(200, postStatus("/-/reload", port, "test-token"));
      assertTrue(reloaded.get());
    } finally {
      endpoint.stopQuietly();
    }
  }

  @Test
  public void dynamicSingleTargetKeepsLegacyMetricsPaths() throws Exception {
    int port = availablePort();
    MetricsHttpEndpoint endpoint = new MetricsHttpEndpoint(AppLogger.getSingleton(false), port, false,
        Collections.singletonList(new MetricsHttpEndpoint.Target("single", registryWithValue(13),
            Collections.<MetricCollector>emptyList())), () -> "reloaded");
    try {
      endpoint.start();
      assertTrue(get("/metrics", port).contains("sample_value 13.0"));
      assertTrue(get("/", port).contains("sample_value 13.0"));
    } finally {
      endpoint.stopQuietly();
    }
  }

  private static CollectorRegistry registryWithValue(double value) {
    CollectorRegistry registry = new CollectorRegistry();
    Gauge.build().name("sample_value").help("test metric").register(registry).set(value);
    return registry;
  }

  private static int availablePort() throws Exception {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  private static String get(String path, int port) throws Exception {
    HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
    connection.setConnectTimeout(3000);
    try (BufferedReader reader = new BufferedReader(
        new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
      StringBuilder body = new StringBuilder();
      String line;
      while ((line = reader.readLine()) != null) {
        body.append(line).append('\n');
      }
      return body.toString();
    } finally {
      connection.disconnect();
    }
  }

  private static int status(String path, int port) throws Exception {
    HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
    connection.setConnectTimeout(3000);
    try {
      return connection.getResponseCode();
    } finally {
      connection.disconnect();
    }
  }

  private static int postStatus(String path, int port, String token) throws Exception {
    HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
    connection.setRequestMethod("POST");
    connection.setConnectTimeout(3000);
    if (token != null) {
      connection.setRequestProperty("Authorization", "Bearer " + token);
    }
    try {
      return connection.getResponseCode();
    } finally {
      connection.disconnect();
    }
  }
}
