package org.opengauss.ograc.exporter.metrics;

import io.prometheus.client.Collector;
import io.prometheus.client.CollectorRegistry;
import io.prometheus.client.exporter.common.TextFormat;
import java.io.StringWriter;
import java.util.Collections;
import org.junit.Test;
import static org.junit.Assert.*;

public class SqlSnapshotMetricTest {
  @Test public void counterSuffixMatchesDeclaredFamilyAndRegistryReservations() throws Exception {
    for (String name : new String[]{"reads", "reads_total", "reads_total_total", "_", "_total_total"}) {
      CollectorRegistry registry = new CollectorRegistry();
      SqlSnapshotMetric metric = new SqlSnapshotMetric(name, "Reads", new String[0],
          true, Collections.emptySet());
      metric.register(registry);
      metric.set(10);
      Collector.MetricFamilySamples family = metric.collect().get(0);
      assertEquals(family.name + "_total", family.samples.get(0).name);
      assertEquals(10, registry.getSampleValue(family.name + "_total"), 0);
      StringWriter output = new StringWriter();
      TextFormat.writeOpenMetrics100(output, registry.metricFamilySamples());
      assertTrue(output.toString().contains("# TYPE " + family.name + " counter\n"));
      try {
        io.prometheus.client.Gauge.build().name(family.samples.get(0).name)
            .help("Conflicting sample").register(registry);
        fail("The actual sample name must be reserved");
      } catch (IllegalArgumentException expected) { }
      registry.unregister(metric);
      assertNull(registry.getSampleValue(family.name + "_total"));
    }
  }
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
    metric.labels("sessions").set(5);
    for (double invalid : new double[]{-1, Double.POSITIVE_INFINITY}) {
      metric.labels("commits").set(10);
      try {
        metric.labels("commits").set(invalid);
        fail("Expected invalid counter rejection");
      } catch (SqlSnapshotMetric.InvalidSampleException expected) {
        assertNull(registry.getSampleValue("mixed_value_counter_total",
            new String[] {"NAME"}, new String[] {"commits"}));
        assertNull(registry.getSampleValue("mixed_value",
            new String[] {"NAME"}, new String[] {"commits"}));
        assertEquals(5, registry.getSampleValue("mixed_value",
            new String[] {"NAME"}, new String[] {"sessions"}), 0);
      }
    }
    metric.labels("commits").set(12);
    assertEquals(12, registry.getSampleValue("mixed_value_counter_total",
        new String[] {"NAME"}, new String[] {"commits"}), 0);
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
