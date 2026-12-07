package org.opengauss.ograc.exporter.metrics;

import io.prometheus.client.Collector;
import io.prometheus.client.CollectorRegistry;
import io.prometheus.client.exporter.common.TextFormat;
import java.io.StringWriter;
import java.util.Collections;
import org.junit.Test;
import static org.junit.Assert.*;

public class SqlSnapshotMetricTest {
  @Test public void initialSnapshotHasNoSyntheticZeroButPublishesRealZero() {
    for (boolean counter : new boolean[]{false, true}) {
      SqlSnapshotMetric metric = new SqlSnapshotMetric("initial_value", "Value",
          new String[0], counter, Collections.emptySet());
      CollectorRegistry registry = new CollectorRegistry();
      metric.register(registry);
      String name = counter ? "initial_value_total" : "initial_value";
      assertNull(registry.getSampleValue(name));
      metric.beginReplacement();
      metric.set(0);
      assertNull(registry.getSampleValue(name));
      metric.discardReplacement();
      assertNull(registry.getSampleValue(name));
      metric.beginReplacement();
      metric.set(0);
      metric.commitReplacement();
      assertEquals(0, registry.getSampleValue(name), 0);
    }
  }

  @Test public void replacementPublishesCompleteCounterSnapshotAndCanBeDiscarded() {
    CollectorRegistry registry = new CollectorRegistry();
    SqlSnapshotMetric metric = new SqlSnapshotMetric("snapshot_reads", "Reads",
        new String[]{"NAME"}, true, Collections.emptySet());
    metric.register(registry);
    metric.labels("old").set(10);
    metric.beginReplacement();
    metric.labels("new").set(20);
    assertEquals(10, registry.getSampleValue("snapshot_reads_total", new String[]{"NAME"}, new String[]{"old"}), 0);
    assertNull(registry.getSampleValue("snapshot_reads_total", new String[]{"NAME"}, new String[]{"new"}));
    metric.commitReplacement();
    assertNull(registry.getSampleValue("snapshot_reads_total", new String[]{"NAME"}, new String[]{"old"}));
    assertEquals(20, registry.getSampleValue("snapshot_reads_total", new String[]{"NAME"}, new String[]{"new"}), 0);
    metric.beginReplacement();
    metric.labels("discarded").set(30);
    metric.discardReplacement();
    assertEquals(20, registry.getSampleValue("snapshot_reads_total", new String[]{"NAME"}, new String[]{"new"}), 0);
    assertNull(registry.getSampleValue("snapshot_reads_total", new String[]{"NAME"}, new String[]{"discarded"}));
  }

  @Test public void emptyUnlabelledResultDoesNotInventZeroOrChangeGaugeType() {
    CollectorRegistry registry = new CollectorRegistry();
    SqlSnapshotMetric metric = new SqlSnapshotMetric("snapshot_used", "Used",
        new String[0], false, Collections.emptySet());
    metric.register(registry);
    metric.set(12);
    metric.beginReplacement();
    metric.commitReplacement();
    assertNull(registry.getSampleValue("snapshot_used"));
    assertEquals(Collector.Type.GAUGE, metric.collect().get(0).type);
    metric.beginReplacement();
    metric.set(7);
    metric.commitReplacement();
    assertEquals(7, registry.getSampleValue("snapshot_used"), 0);
  }

  @Test
  public void invalidUnlabelledCounterRemovesOldValueAndCanRecover() {
    CollectorRegistry registry = new CollectorRegistry();
    SqlSnapshotMetric metric = new SqlSnapshotMetric("absolute_reads", "Reads",
        new String[0], true, Collections.emptySet());
    metric.register(registry);
    metric.set(10);
    try {
      metric.set(Double.NaN);
      fail("Expected invalid counter rejection");
    } catch (SqlSnapshotMetric.InvalidSampleException expected) {
      assertNull(registry.getSampleValue("absolute_reads_total"));
    }
    metric.set(11);
    assertEquals(11, registry.getSampleValue("absolute_reads_total"), 0);
  }

  @Test
  public void invalidMixedRowRemovesItsOldCounterAndGaugeButKeepsOtherRows() {
    CollectorRegistry registry = new CollectorRegistry();
    SqlSnapshotMetric metric = new SqlSnapshotMetric("mixed_value", "Stats",
        new String[] {"NAME"}, false, Collections.singleton("commits"));
    metric.register(registry);
    metric.labels("commits").set(10);
    metric.labels("sessions").set(5);
    try {
      metric.labels("commits").set(Double.POSITIVE_INFINITY);
      fail("Expected invalid counter rejection");
    } catch (SqlSnapshotMetric.InvalidSampleException expected) {
      assertNull(registry.getSampleValue("mixed_value_counter_total",
          new String[] {"NAME"}, new String[] {"commits"}));
      assertNull(registry.getSampleValue("mixed_value",
          new String[] {"NAME"}, new String[] {"commits"}));
      assertEquals(5, registry.getSampleValue("mixed_value",
          new String[] {"NAME"}, new String[] {"sessions"}), 0);
    }
    metric.labels("commits").set(12);
    assertEquals(12, registry.getSampleValue("mixed_value_counter_total",
        new String[] {"NAME"}, new String[] {"commits"}), 0);
  }

  @Test(expected = IllegalArgumentException.class)
  public void rejectsNegativeCounterValues() {
    SqlSnapshotMetric metric = new SqlSnapshotMetric("reads", "Reads",
        new String[] {"NAME"}, false, Collections.singleton("commits"));
    metric.labels("commits").set(-1);
  }

  @Test(expected = IllegalArgumentException.class)
  public void rejectsNonfiniteCounterValues() {
    new SqlSnapshotMetric("reads", "Reads", new String[0], true,
        Collections.emptySet()).set(Double.NaN);
  }

  @Test
  public void collectorUsesConfiguredCounterColumn() throws Exception {
    java.nio.file.Path config = java.nio.file.Files.createTempFile("counter-config", ".json");
    org.opengauss.ograc.exporter.db.JdbcConnectionProvider provider = null;
    try {
      String json = "{\"driver_class\":\"org.h2.Driver\",\"jdbc_url\":\"jdbc:h2:mem:counter_config\","
          + "\"username\":\"sa\",\"password\":\"\",\"queries\":[{\"name\":\"STATS\","
          + "\"sql\":\"SELECT 42 AS READS, 8 AS USED\",\"value_columns\":[\"READS\",\"USED\"],"
          + "\"counter_columns\":[\"READS\"]}]}";
      java.nio.file.Files.write(config, json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      com.github.theprez.jcmdutils.AppLogger logger =
          com.github.theprez.jcmdutils.AppLogger.getSingleton(false);
      org.opengauss.ograc.exporter.config.ExporterSettings settings =
          new org.opengauss.ograc.exporter.config.ExporterSettings(logger, config.toFile());
      settings.getQueryDefinitions();
      provider = new org.opengauss.ograc.exporter.db.JdbcConnectionProvider(settings,
          new org.opengauss.ograc.exporter.db.ConnectionRetryPolicy(System::nanoTime));
      CollectorRegistry registry = new CollectorRegistry();
      SqlMetricCollector collector = new SqlMetricCollector(logger, registry, settings, provider,
          new ExporterHealth(registry).registerQuery("STATS"), 60, 5, false,
          "SELECT 42 AS READS, 8 AS USED", false, "STATS", new String[0], new String[0],
          new String[0], new String[] {"READS", "USED"});
      collector.collectWithin(-1);
      assertEquals(42, registry.getSampleValue("STATS__READS_total"), 0);
      assertNull(registry.getSampleValue("STATS__READS"));
      assertEquals(8, registry.getSampleValue("STATS__USED"), 0);
      collector.collectWithin(-1);
      assertEquals(42, registry.getSampleValue("STATS__READS_total"), 0);
    } finally {
      if (provider != null) { provider.discardConnection(); }
      java.nio.file.Files.deleteIfExists(config);
    }
  }
  @Test
  public void counterUsesDatabaseAbsoluteValueAndAllowsDatabaseReset() throws Exception {
    CollectorRegistry registry = new CollectorRegistry();
    SqlSnapshotMetric metric = new SqlSnapshotMetric("sql_reads", "Reads",
        new String[] {"source"}, true, Collections.emptySet());
    metric.register(registry);
    metric.labels("db").set(100);
    assertEquals(100, registry.getSampleValue("sql_reads_total",
        new String[] {"source"}, new String[] {"db"}), 0);
    metric.labels("db").set(100);
    assertEquals(100, registry.getSampleValue("sql_reads_total",
        new String[] {"source"}, new String[] {"db"}), 0);
    metric.labels("db").set(3);
    assertEquals(3, registry.getSampleValue("sql_reads_total",
        new String[] {"source"}, new String[] {"db"}), 0);
    assertEquals(Collector.Type.COUNTER, metric.collect().get(0).type);
    StringWriter writer = new StringWriter();
    TextFormat.write004(writer, registry.metricFamilySamples());
    assertTrue(writer.toString().contains("# TYPE sql_reads_total counter"));
    registry.unregister(metric);
    assertNull(registry.getSampleValue("sql_reads_total",
        new String[] {"source"}, new String[] {"db"}));
  }

  @Test
  public void mixedRowsOnlyCreateCountersForExplicitlySelectedNames() {
    SqlSnapshotMetric metric = new SqlSnapshotMetric("stats_value", "Stats",
        new String[] {"NAME"}, false, Collections.singleton("commits"));
    metric.labels("commits").set(100);
    metric.labels("sessions current").set(8);
    CollectorRegistry registry = new CollectorRegistry();
    metric.register(registry);
    assertEquals(100, registry.getSampleValue("stats_value_counter_total",
        new String[] {"NAME"}, new String[] {"commits"}), 0);
    assertNull(registry.getSampleValue("stats_value_counter_total",
        new String[] {"NAME"}, new String[] {"sessions current"}));
    assertEquals(8, registry.getSampleValue("stats_value",
        new String[] {"NAME"}, new String[] {"sessions current"}), 0);
  }
}
