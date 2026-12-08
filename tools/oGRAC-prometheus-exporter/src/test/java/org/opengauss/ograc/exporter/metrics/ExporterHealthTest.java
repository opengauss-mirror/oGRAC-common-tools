package org.opengauss.ograc.exporter.metrics;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.github.theprez.jcmdutils.AppLogger;
import io.prometheus.client.CollectorRegistry;
import io.prometheus.client.Gauge;
import org.junit.Test;
import org.opengauss.ograc.exporter.config.ExporterSettings;
import org.opengauss.ograc.exporter.db.JdbcConnectionProvider;
import org.opengauss.ograc.exporter.db.ConnectionRetryPolicy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ExporterHealthTest {
  @Test
  public void reportsDatabaseAndQueryFailuresSeparatelyAndRecovers() throws Exception {
    AppLogger logger = AppLogger.getSingleton(false);
    CollectorRegistry registry = new CollectorRegistry();
    ExporterHealth health = new ExporterHealth(registry);
    Gauge.build().name("unrelated_value").help("Other query").register(registry).set(7);
    String jdbc = "jdbc:h2:mem:exporter_health";
    Path config = Files.createTempFile("ograc-exporter-health", ".json");
    JdbcConnectionProvider probe = null;
    JdbcConnectionProvider query = null;
    try {
      String json = "{\"driver_class\":\"org.h2.Driver\",\"jdbc_url\":\"" + jdbc
          + ";IFEXISTS=TRUE\",\"username\":\"sa\",\"password\":\"test\"}";
      Files.write(config, json.getBytes(StandardCharsets.UTF_8));
      ExporterSettings settings = new ExporterSettings(logger, config.toFile());
      AtomicLong now = new AtomicLong();
      ConnectionRetryPolicy retryPolicy = new ConnectionRetryPolicy(now::get);
      probe = new JdbcConnectionProvider(settings, retryPolicy);
      query = new JdbcConnectionProvider(settings, retryPolicy);
      SqlMetricCollector collector = new SqlMetricCollector(logger, registry, settings,
          query, health.registerQuery("stats"), 60, 5, false, "SELECT COUNTER FROM TEST_STATS",
          false, "STATS", new String[0], new String[0], new String[0], new String[0]);

      health.probeDatabase(probe, logger);
      assertEquals(0.0, registry.getSampleValue("ograc_db_up"), 0.0);
      collector.collectWithin(-1);
      assertEquals(0.0, sample(registry, "ograc_query_success"), 0.0);
      assertEquals(0.0, sample(registry, "ograc_query_last_success_timestamp_seconds"), 0.0);
      assertTrue(sample(registry, "ograc_query_duration_seconds") > 0.0);

      try (Connection connection = DriverManager.getConnection(jdbc, "sa", "test");
           Statement statement = connection.createStatement()) {
        statement.execute("CREATE SCHEMA SYS");
        statement.execute("CREATE TABLE SYS.SYS_DUMMY (DUMMY INT)");
        statement.execute("INSERT INTO SYS.SYS_DUMMY VALUES (1)");
        now.addAndGet(TimeUnit.SECONDS.toNanos(5));
        health.probeDatabase(probe, logger);
        assertEquals(1.0, registry.getSampleValue("ograc_db_up"), 0.0);
        collector.collectWithin(-1);
        assertEquals(0.0, sample(registry, "ograc_query_success"), 0.0);

        statement.execute("CREATE TABLE TEST_STATS (COUNTER INT)");
        collector.collectWithin(-1);
        assertEquals(1.0, sample(registry, "ograc_query_success"), 0.0);
        statement.execute("INSERT INTO TEST_STATS VALUES (42)");
        collector.collectWithin(-1);
        assertEquals(42.0, registry.getSampleValue("STATS__COUNTER"), 0.0);
        double lastSuccess = sample(registry, "ograc_query_last_success_timestamp_seconds");
        assertTrue(lastSuccess > 0.0);

        statement.execute("DROP TABLE TEST_STATS");
        collector.collectWithin(-1);
        assertEquals(0.0, sample(registry, "ograc_query_success"), 0.0);
        assertEquals(lastSuccess, sample(registry, "ograc_query_last_success_timestamp_seconds"), 0.0);
        assertEquals(1.0, registry.getSampleValue("ograc_db_up"), 0.0);
        assertNull(registry.getSampleValue("STATS__COUNTER"));
        assertEquals(7.0, registry.getSampleValue("unrelated_value"), 0.0);

        statement.execute("CREATE TABLE TEST_STATS (COUNTER INT)");
        statement.execute("INSERT INTO TEST_STATS VALUES (43)");
        collector.collectWithin(-1);
        assertEquals(1.0, sample(registry, "ograc_query_success"), 0.0);
        assertEquals(43.0, registry.getSampleValue("STATS__COUNTER"), 0.0);
      }
    } finally {
      if (query != null) {
        query.discardConnection();
      }
      if (probe != null) {
        probe.discardConnection();
      }
      Files.deleteIfExists(config);
    }
  }

  private static double sample(CollectorRegistry registry, String metric) {
    return registry.getSampleValue(metric, new String[] {"query"}, new String[] {"stats"});
  }
}
