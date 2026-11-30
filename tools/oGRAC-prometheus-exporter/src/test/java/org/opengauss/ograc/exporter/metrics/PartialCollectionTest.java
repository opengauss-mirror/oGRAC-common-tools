package org.opengauss.ograc.exporter.metrics;

import com.github.theprez.jcmdutils.AppLogger;
import io.prometheus.client.CollectorRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.junit.Test;
import org.opengauss.ograc.exporter.config.ExporterSettings;
import org.opengauss.ograc.exporter.db.ConnectionRetryPolicy;
import org.opengauss.ograc.exporter.db.JdbcConnectionProvider;
import static org.junit.Assert.*;

public class PartialCollectionTest {
  @Test
  public void invalidCounterRemovesOnlyAffectedSampleAndRecovers() throws Exception {
    String jdbc = "jdbc:h2:mem:partial_samples";
    Path config = Files.createTempFile("partial-samples", ".json");
    JdbcConnectionProvider provider = null;
    try (Connection connection = DriverManager.getConnection(jdbc, "sa", "");
         Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE STATS(NAME VARCHAR, GETS DOUBLE, WAIT_TIME DOUBLE)");
      statement.execute("INSERT INTO STATS VALUES ('PAGE', 10, 20), ('BTREE', 30, 40)");
      String sql = "SELECT NAME, GETS, WAIT_TIME FROM STATS ORDER BY NAME DESC";
      Files.write(config, ("{\"driver_class\":\"org.h2.Driver\",\"jdbc_url\":\"" + jdbc
          + "\",\"username\":\"sa\",\"password\":\"\",\"queries\":[{\"name\":\"STATS\","
          + "\"sql\":\"" + sql + "\",\"value_columns\":[\"GETS\",\"WAIT_TIME\"],"
          + "\"counter_columns\":[\"GETS\",\"WAIT_TIME\"]}]}").getBytes(StandardCharsets.UTF_8));
      AppLogger logger = AppLogger.getSingleton(false);
      ExporterSettings settings = new ExporterSettings(logger, config.toFile());
      settings.getQueryDefinitions();
      provider = new JdbcConnectionProvider(settings, new ConnectionRetryPolicy(System::nanoTime));
      CollectorRegistry registry = new CollectorRegistry();
      SqlMetricCollector collector = new SqlMetricCollector(logger, registry, settings, provider,
          new ExporterHealth(registry).registerQuery("STATS"), 60, 5, false, sql, false,
          "STATS", new String[0], new String[0], new String[] {"NAME"},
          new String[] {"GETS", "WAIT_TIME"});
      collector.collectWithin(-1);
      double lastSuccess = sample(registry, "ograc_query_last_success_timestamp_seconds", "query", "STATS");
      assertTrue(lastSuccess > 0);
      statement.execute("UPDATE STATS SET WAIT_TIME=-1, GETS=11 WHERE NAME='PAGE'");
      statement.execute("UPDATE STATS SET WAIT_TIME=41 WHERE NAME='BTREE'");
      collector.collectWithin(-1);
      assertNull(sample(registry, "STATS__WAIT_TIME_total", "NAME", "PAGE"));
      assertEquals(11, sample(registry, "STATS__GETS_total", "NAME", "PAGE"), 0);
      // PAGE is read first: a rejected sample must not prevent later rows being read.
      assertEquals(41, sample(registry, "STATS__WAIT_TIME_total", "NAME", "BTREE"), 0);
      assertEquals(0, sample(registry, "ograc_query_success", "query", "STATS"), 0);
      assertEquals(lastSuccess,
          sample(registry, "ograc_query_last_success_timestamp_seconds", "query", "STATS"), 0);
      statement.execute("UPDATE STATS SET WAIT_TIME=21 WHERE NAME='PAGE'");
      collector.collectWithin(-1);
      assertEquals(21, sample(registry, "STATS__WAIT_TIME_total", "NAME", "PAGE"), 0);
      assertEquals(1, sample(registry, "ograc_query_success", "query", "STATS"), 0);
      // SQL failure retains the last successfully read values and marks query health failed.
      statement.execute("DROP TABLE STATS");
      collector.collectWithin(-1);
      assertEquals(11, sample(registry, "STATS__GETS_total", "NAME", "PAGE"), 0);
      assertEquals(0, sample(registry, "ograc_query_success", "query", "STATS"), 0);
    } finally {
      if (provider != null) { provider.discardConnection(); }
      Files.deleteIfExists(config);
    }
  }

  private static Double sample(CollectorRegistry registry, String metric, String label, String value) {
    return registry.getSampleValue(metric, new String[] {label}, new String[] {value});
  }
}
