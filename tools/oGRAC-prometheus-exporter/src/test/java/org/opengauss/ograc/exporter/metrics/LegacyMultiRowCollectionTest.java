package org.opengauss.ograc.exporter.metrics;

import com.github.theprez.jcmdutils.AppLogger;
import io.prometheus.client.CollectorRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Map;
import org.junit.Test;
import org.opengauss.ograc.exporter.config.ExporterSettings;
import org.opengauss.ograc.exporter.db.JdbcConnectionProvider;
import static org.junit.Assert.*;

public class LegacyMultiRowCollectionTest {
  @Test public void disappearingNamesAreUnregisteredAndFailuresKeepPreviousMetrics() throws Exception {
    Path config = Files.createTempFile("legacy-multi-row", ".json");
    JdbcConnectionProvider provider = null;
    String jdbc = "jdbc:h2:mem:legacy_names";
    try (Connection connection = DriverManager.getConnection(jdbc, "sa", "");
         Statement sql = connection.createStatement()) {
      Files.write(config, ("{\"driver_class\":\"org.h2.Driver\",\"jdbc_url\":\"" + jdbc
          + "\",\"username\":\"sa\",\"password\":\"\"}").getBytes(StandardCharsets.UTF_8));
      AppLogger logger = AppLogger.getSingleton(false);
      ExporterSettings settings = new ExporterSettings(logger, config.toFile());
      provider = new JdbcConnectionProvider(settings);
      CollectorRegistry registry = new CollectorRegistry();
      SqlMetricCollector collector = new SqlMetricCollector(logger, registry, settings, provider,
          new ExporterHealth(registry).registerQuery("LEGACY"), 60, 5, true,
          "SELECT NAME, USED FROM STATS", false, "LEGACY", new String[0], new String[0],
          new String[0], new String[0]);
      java.lang.reflect.Field field = SqlMetricCollector.class.getDeclaredField("m_gauges");
      field.setAccessible(true);
      Map<?, ?> cached = (Map<?, ?>) field.get(collector);
      sql.execute("CREATE TABLE STATS(NAME VARCHAR, USED INT)");
      sql.execute("INSERT INTO STATS VALUES ('OLD',7)");
      collector.collectWithin(-1);
      assertEquals(7, registry.getSampleValue("LEGACY__OLD__USED"), 0);
      // Repeatedly changing row names must not accumulate registered collectors or cache entries.
      for (int i = 0; i < 12; i++) {
        sql.execute("UPDATE STATS SET NAME='ROW" + i + "', USED=" + i);
        collector.collectWithin(-1);
        assertEquals(1, cached.size());
        assertNull(registry.getSampleValue("LEGACY__OLD__USED"));
        assertEquals(i, registry.getSampleValue("LEGACY__ROW" + i + "__USED"), 0);
        if (i > 0) assertNull(registry.getSampleValue("LEGACY__ROW" + (i - 1) + "__USED"));
        assertEquals(1, java.util.Collections.list(registry.metricFamilySamples()).stream()
            .filter(f -> f.name.startsWith("LEGACY__")).count());
      }
      sql.execute("ALTER TABLE STATS RENAME TO SAVED_STATS");
      collector.collectWithin(-1);
      assertEquals(1, cached.size());
      assertEquals(11, registry.getSampleValue("LEGACY__ROW11__USED"), 0);
      assertEquals(0, registry.getSampleValue("ograc_query_success", new String[]{"query"}, new String[]{"LEGACY"}), 0);
      sql.execute("ALTER TABLE SAVED_STATS RENAME TO STATS");
      sql.execute("DELETE FROM STATS");
      collector.collectWithin(-1);
      assertEquals(0, cached.size());
      assertFalse(java.util.Collections.list(registry.metricFamilySamples()).stream()
          .anyMatch(f -> f.name.startsWith("LEGACY__")));
      assertEquals(1, registry.getSampleValue("ograc_query_success", new String[]{"query"}, new String[]{"LEGACY"}), 0);
      // Reusing the original name verifies its old registration was actually removed.
      sql.execute("INSERT INTO STATS VALUES ('OLD',9)");
      collector.collectWithin(-1);
      assertEquals(9, registry.getSampleValue("LEGACY__OLD__USED"), 0);
      assertEquals(1, cached.size());
    } finally {
      if (provider != null) provider.close();
      Files.deleteIfExists(config);
    }
  }
}
