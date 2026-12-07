package org.opengauss.ograc.exporter.metrics;

import com.github.theprez.jcmdutils.AppLogger;
import io.prometheus.client.CollectorRegistry;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import org.junit.Test;
import org.opengauss.ograc.exporter.config.ExporterSettings;
import org.opengauss.ograc.exporter.db.JdbcConnectionProvider;
import static org.junit.Assert.*;

public class AmbiguousColumnCollectionTest {
  @Test public void rejectsCrossColumnNameAliasCollisionsAndDuplicateAliases() throws Exception {
    Method resolve = SqlMetricCollector.class.getDeclaredMethod("findColumnIndex",
        ResultSetMetaData.class, int.class, String.class);
    resolve.setAccessible(true);
    try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:ambiguous_metadata", "sa", "");
         Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE STATS(RAW_COUNT INT, OTHER INT)");
      for (String sql : new String[]{
          "SELECT RAW_COUNT AS RENAMED_COUNT, OTHER AS RAW_COUNT FROM STATS",
          "SELECT OTHER AS RAW_COUNT, RAW_COUNT AS RENAMED_COUNT FROM STATS",
          "SELECT RAW_COUNT AS AMOUNT, OTHER AS AMOUNT FROM STATS"}) {
        try (ResultSet result = statement.executeQuery(sql)) {
          String name = sql.contains("AMOUNT") ? "amount" : "raw_count";
          try {
            resolve.invoke(null, result.getMetaData(), 2, name);
            fail("Expected ambiguous column rejection: " + sql);
          } catch (InvocationTargetException expected) {
            assertTrue(expected.getCause() instanceof SQLException);
            assertEquals("42702", ((SQLException) expected.getCause()).getSQLState());
            assertTrue(expected.getCause().getMessage().contains("Ambiguous result column"));
          }
        }
      }
      try (ResultSet result = statement.executeQuery("SELECT RAW_COUNT AS RAW_COUNT, OTHER FROM STATS")) {
        // A name and alias matching the same column is one match, not an ambiguity.
        assertEquals(Integer.valueOf(1), resolve.invoke(null, result.getMetaData(), 2, "raw_count"));
        assertNull(resolve.invoke(null, result.getMetaData(), 2, "MISSING"));
      }
    }
  }

  @Test public void failedInitializationHasNoSamplesAndRecoversAfterSqlIsCorrected() throws Exception {
    String jdbc = "jdbc:h2:mem:ambiguous_recovery";
    Path config = Files.createTempFile("ambiguous-column", ".json");
    JdbcConnectionProvider provider = null;
    try (Connection connection = DriverManager.getConnection(jdbc, "sa", "");
         Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE INPUT(RAW_COUNT INT)");
      statement.execute("CREATE TABLE EXTRA(RAW_COUNT INT)");
      statement.execute("INSERT INTO INPUT VALUES(42)");
      statement.execute("INSERT INTO EXTRA VALUES(7)");
      String query = "SELECT * FROM INPUT, EXTRA";
      Files.write(config, ("{\"driver_class\":\"org.h2.Driver\",\"jdbc_url\":\"" + jdbc
          + "\",\"username\":\"sa\",\"password\":\"\",\"queries\":[{\"name\":\"PROBE\","
          + "\"sql\":\"" + query + "\",\"value_columns\":[\"RAW_COUNT\"]}]}" ).getBytes(StandardCharsets.UTF_8));
      AppLogger logger = AppLogger.getSingleton(false);
      ExporterSettings settings = new ExporterSettings(logger, config.toFile());
      settings.getQueryDefinitions();
      provider = new JdbcConnectionProvider(settings);
      CollectorRegistry registry = new CollectorRegistry();
      SqlMetricCollector collector = new SqlMetricCollector(logger, registry, settings, provider,
          new ExporterHealth(registry).registerQuery("PROBE"), 60, 5, false, query, false, "PROBE",
          new String[0], new String[0], new String[0], new String[]{"RAW_COUNT"});
      collector.collectWithin(-1);
      assertEquals(0, health(registry), 0);
      assertFalse(java.util.Collections.list(registry.metricFamilySamples()).stream()
          .anyMatch(f -> f.name.startsWith("PROBE__")));
      statement.execute("ALTER TABLE EXTRA ALTER COLUMN RAW_COUNT RENAME TO OTHER");
      collector.collectWithin(-1);
      assertEquals(1, health(registry), 0);
      assertEquals(42, registry.getSampleValue("PROBE__RAW_COUNT", new String[]{"OTHER"}, new String[]{"7"}), 0);
      statement.execute("DROP TABLE EXTRA");
      collector.collectWithin(-1);
      assertEquals(0, health(registry), 0);
      assertEquals(42, registry.getSampleValue("PROBE__RAW_COUNT", new String[]{"OTHER"}, new String[]{"7"}), 0);
      statement.execute("CREATE TABLE EXTRA(OTHER INT)");
      statement.execute("INSERT INTO EXTRA VALUES(7)");
      collector.collectWithin(-1);
      assertEquals(1, health(registry), 0);
    } finally {
      if (provider != null) provider.close();
      Files.deleteIfExists(config);
    }
  }

  private static Double health(CollectorRegistry registry) {
    return registry.getSampleValue("ograc_query_success", new String[]{"query"}, new String[]{"PROBE"});
  }
}
