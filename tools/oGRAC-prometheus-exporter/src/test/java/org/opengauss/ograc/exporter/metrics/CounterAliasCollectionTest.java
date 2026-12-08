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
import org.opengauss.ograc.exporter.db.JdbcConnectionProvider;
import static org.junit.Assert.*;

public class CounterAliasCollectionTest {
  @Test public void originalAndAliasNamesAllResolveToTheSameCounter() throws Exception {
    for (String value : new String[]{"RAW_COUNT", "ALIAS_COUNT"}) {
      for (String counter : new String[]{"RAW_COUNT", "ALIAS_COUNT"}) {
        CollectorRegistry registry = collect(value, counter, null);
        assertEquals(42, registry.getSampleValue("PROBE__ALIAS_COUNT_total",
            new String[]{"NAME", "OTHER"}, new String[]{"commits", "7"}), 0);
        assertNull(registry.getSampleValue("PROBE__ALIAS_COUNT"));
        assertEquals(1, health(registry), 0);
      }
    }
  }

  @Test public void rowSelectorsAlsoResolveOriginalAndAliasNames() throws Exception {
    for (String value : new String[]{"RAW_COUNT", "ALIAS_COUNT"}) {
      for (String row : new String[]{"RAW_COUNT", "ALIAS_COUNT"}) {
        CollectorRegistry registry = collect(value, null, row);
        assertEquals(42, registry.getSampleValue("PROBE__ALIAS_COUNT_counter_total",
            new String[]{"NAME", "OTHER"}, new String[]{"commits", "7"}), 0);
        assertNull(registry.getSampleValue("PROBE__ALIAS_COUNT_counter_total",
            new String[]{"NAME", "OTHER"}, new String[]{"sessions", "8"}));
        assertEquals(3, registry.getSampleValue("PROBE__ALIAS_COUNT",
            new String[]{"NAME", "OTHER"}, new String[]{"sessions", "8"}), 0);
        assertEquals(1, health(registry), 0);
      }
    }
  }

  @Test public void invalidNamesAndCountersOutsideSelectedValuesFailCollection() throws Exception {
    for (String bad : new String[]{"MISSING", "OTHER"}) {
      for (boolean rows : new boolean[]{false, true}) {
        CollectorRegistry registry = collect("RAW_COUNT", rows ? null : bad, rows ? bad : null);
        assertEquals(0, health(registry), 0);
        assertNull(registry.getSampleValue("PROBE__ALIAS_COUNT_total"));
      }
    }
    assertEquals(0, health(collect("ALIASCOUNT", "RAW_COUNT", null)), 0);
  }

  @Test public void aliasesCannotHideOverlapBetweenWholeColumnAndRowCounters() throws Exception {
    assertEquals(0, health(collect("RAW_COUNT", "RAW_COUNT", "ALIAS_COUNT")), 0);
  }

  private static Double health(CollectorRegistry registry) {
    return registry.getSampleValue("ograc_query_success", new String[]{"query"}, new String[]{"PROBE"});
  }

  private static CollectorRegistry collect(String value, String counter, String rows) throws Exception {
    String jdbc = "jdbc:h2:mem:alias_" + java.util.UUID.randomUUID().toString().replace("-", "");
    Path config = Files.createTempFile("counter-alias", ".json");
    JdbcConnectionProvider provider = null;
    try (Connection connection = DriverManager.getConnection(jdbc, "sa", "");
         Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE STATS(NAME VARCHAR, RAW_COUNT BIGINT, OTHER INT)");
      statement.execute("INSERT INTO STATS VALUES ('commits',42,7),('sessions',3,8)");
      String sql = "SELECT NAME, RAW_COUNT AS ALIAS_COUNT, OTHER FROM STATS";
      String extra = counter == null ? "" : ",\"counter_columns\":[\"" + counter + "\"]";
      if (rows != null) extra += ",\"counter_rows\":{\"" + rows + "\":[\"commits\"]}";
      Files.write(config, ("{\"driver_class\":\"org.h2.Driver\",\"jdbc_url\":\"" + jdbc
          + "\",\"username\":\"sa\",\"password\":\"\",\"queries\":[{\"name\":\"PROBE\","
          + "\"sql\":\"" + sql + "\",\"label_columns\":[\"NAME\"],\"value_columns\":[\"" + value + "\"]"
          + extra + "}]}").getBytes(StandardCharsets.UTF_8));
      AppLogger logger = AppLogger.getSingleton(false);
      ExporterSettings settings = new ExporterSettings(logger, config.toFile());
      settings.getQueryDefinitions();
      provider = new JdbcConnectionProvider(settings);
      CollectorRegistry registry = new CollectorRegistry();
      SqlMetricCollector collector = new SqlMetricCollector(logger, registry, settings, provider,
          new ExporterHealth(registry).registerQuery("PROBE"), 60, 5, false, sql, false, "PROBE",
          new String[0], new String[0], new String[]{"NAME"}, new String[]{value});
      collector.collectWithin(-1);
      return registry;
    } finally {
      if (provider != null) provider.close();
      Files.deleteIfExists(config);
    }
  }
}
