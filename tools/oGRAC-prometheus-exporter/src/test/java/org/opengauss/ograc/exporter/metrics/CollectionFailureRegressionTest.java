package org.opengauss.ograc.exporter.metrics;

import com.github.theprez.jcmdutils.AppLogger;
import io.prometheus.client.CollectorRegistry;
import io.prometheus.client.Gauge;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.junit.Test;
import org.opengauss.ograc.exporter.config.ExporterSettings;
import org.opengauss.ograc.exporter.db.JdbcConnectionProvider;
import static org.junit.Assert.*;

public class CollectionFailureRegressionTest {
  @Test public void legacyRowNamesAreUniqueWithinEachSnapshotAndRecoverAfterCollisions() throws Exception {
    try (Fixture f = new Fixture("SELECT NAME, V FROM STATS", true,
        new String[0], new String[0])) {
      f.sql.execute("CREATE TABLE STATS(NAME VARCHAR, V INT)");
      f.sql.execute("INSERT INTO STATS VALUES ('A-B',10)");
      f.collector.collectWithin(-1);
      assertEquals(10, f.registry.getSampleValue("PROBE__AB__V"), 0);
      // A renamed row may reuse the normalized name in a later snapshot.
      f.sql.execute("UPDATE STATS SET NAME='AB', V=11");
      f.collector.collectWithin(-1);
      assertEquals(1, f.health("ograc_query_success"), 0);
      assertEquals(11, f.registry.getSampleValue("PROBE__AB__V"), 0);
      for (String duplicate : new String[]{"A-B", "AB"}) {
        double last = f.health("ograc_query_last_success_timestamp_seconds");
        f.sql.execute("INSERT INTO STATS VALUES ('" + duplicate + "',12)");
        f.collector.collectWithin(-1);
        f.assertFailedAndEmpty();
        assertEquals(last, f.health("ograc_query_last_success_timestamp_seconds"), 0);
        f.sql.execute("DELETE FROM STATS WHERE V=12");
        f.collector.collectWithin(-1);
        assertEquals(1, f.health("ograc_query_success"), 0);
        assertEquals(11, f.registry.getSampleValue("PROBE__AB__V"), 0);
      }
    }
  }

  @Test public void normalizedAndExactDuplicateLabelsFailInsteadOfOverwriting() throws Exception {
    for (String second : new String[]{"a", " a "}) {
      try (Fixture f = new Fixture("SELECT NAME,V FROM STATS ORDER BY V", false,
          new String[]{"V"}, new String[]{"V"})) {
        f.sql.execute("CREATE TABLE STATS(NAME VARCHAR,V INT)");
        f.sql.execute("INSERT INTO STATS VALUES ('a',10),('" + second + "',20)");
        f.collector.collectWithin(-1);
        f.assertFailedAndEmpty();
        f.sql.execute("DELETE FROM STATS WHERE V=20");
        f.collector.collectWithin(-1);
        assertEquals(1, f.health("ograc_query_success"), 0);
        assertEquals(10, f.registry.getSampleValue("PROBE__V_total",
            new String[]{"NAME"},new String[]{"a"}), 0);
      }
    }
  }

  @Test public void resultColumnReorderingRebuildsIndices() throws Exception {
    try (Fixture f = new Fixture("SELECT * FROM STATS", false,
        new String[]{"A"}, new String[]{"A"})) {
      f.sql.execute("CREATE TABLE STATS(NAME VARCHAR,A INT,B INT)");
      f.sql.execute("INSERT INTO STATS VALUES ('x',10,20)");
      f.collector.collectWithin(-1);
      assertEquals(10,f.registry.getSampleValue("PROBE__A_total",
          new String[]{"NAME","B"},new String[]{"x","20"}),0);
      f.sql.execute("DROP TABLE STATS");
      f.sql.execute("CREATE TABLE STATS(NAME VARCHAR,B INT,A BIGINT)");
      f.sql.execute("INSERT INTO STATS VALUES ('x',21,11)");
      f.collector.collectWithin(-1);
      assertEquals(1,f.health("ograc_query_success"),0);
      assertEquals(11,f.registry.getSampleValue("PROBE__A_total",
          new String[]{"NAME","B"},new String[]{"x","21"}),0);
      f.sql.execute("ALTER TABLE STATS DROP COLUMN A");
      f.collector.collectWithin(-1);
      f.assertFailedAndEmpty();
    }
  }

  @Test public void unparseableValuesRemoveOnlyBadSamplesAndRecover() throws Exception {
    for (boolean labelled : new boolean[]{false, true}) {
      String query = labelled ? "SELECT NAME, V, GOOD FROM STATS" : "SELECT V, GOOD FROM STATS";
      try (Fixture f = new Fixture(query, false, new String[]{"V", "GOOD"}, new String[]{"V"})) {
        f.sql.execute("CREATE TABLE STATS(NAME VARCHAR, V VARCHAR, GOOD VARCHAR)");
        f.sql.execute("INSERT INTO STATS VALUES ('row', '10', 20)");
        f.collector.collectWithin(-1);
        String[] names = labelled ? new String[]{"NAME"} : new String[0];
        String[] values = labelled ? new String[]{"row"} : new String[0];
        assertEquals(10, f.registry.getSampleValue("PROBE__V_total", names, values), 0);
        assertNull(f.registry.getSampleValue("PROBE__V", names, values));
        f.collector.collectWithin(-1);
        assertEquals(10, f.registry.getSampleValue("PROBE__V_total", names, values), 0);
        double last = f.health("ograc_query_last_success_timestamp_seconds");
        f.sql.execute("UPDATE STATS SET V='N/A', GOOD=21");
        f.collector.collectWithin(-1);
        assertNull(f.registry.getSampleValue("PROBE__V_total", names, values));
        assertEquals(21, f.registry.getSampleValue("PROBE__GOOD", names, values), 0);
        assertEquals(0, f.health("ograc_query_success"), 0);
        assertEquals(last, f.health("ograc_query_last_success_timestamp_seconds"), 0);
        f.sql.execute("UPDATE STATS SET GOOD='N/A'");
        f.collector.collectWithin(-1);
        assertNull(f.registry.getSampleValue("PROBE__V_total", names, values));
        assertNull(f.registry.getSampleValue("PROBE__GOOD", names, values));
        assertEquals(0, f.health("ograc_query_success"), 0);
        assertEquals(last, f.health("ograc_query_last_success_timestamp_seconds"), 0);
        f.sql.execute("UPDATE STATS SET V='11', GOOD='22'");
        f.collector.collectWithin(-1);
        assertEquals(11, f.registry.getSampleValue("PROBE__V_total", names, values), 0);
        assertEquals(22, f.registry.getSampleValue("PROBE__GOOD", names, values), 0);
        assertEquals(1, f.health("ograc_query_success"), 0);
      }
    }
  }

  @Test public void normalizedColumnCollisionsRejectBothGaugeAndCounterOrderings() throws Exception {
    for (String counter : new String[]{"A-B", "AB"}) {
      try (Fixture f = new Fixture("SELECT 10 AS \"A-B\", 20 AS AB", false,
          new String[]{"A-B", "AB"}, new String[]{counter})) {
        f.collector.collectWithin(-1);
        f.assertFailedAndEmpty();
      }
    }
    // Inferred numeric columns must receive the same protection.
    try (Fixture f = new Fixture("SELECT 10 AS \"A-B\", 20 AS AB", false,
        new String[0], new String[0])) {
      f.collector.collectWithin(-1);
      f.assertFailedAndEmpty();
    }
  }

  @Test public void registryConflictDoesNotUnregisterAnotherQueriesMetric() throws Exception {
    try (Fixture f = new Fixture("SELECT 10 AS V", false,
        new String[]{"V"}, new String[]{"V"})) {
      Gauge.build().name("PROBE__V_total").help("Existing query").register(f.registry).set(7);
      f.collector.collectWithin(-1);
      assertEquals(0, f.health("ograc_query_success"), 0);
      assertEquals(7, f.registry.getSampleValue("PROBE__V_total"), 0);
    }
  }

  private static final class Fixture implements AutoCloseable {
    final Path config;
    private final Connection connection;
    final Statement sql;
    final JdbcConnectionProvider provider;
    final CollectorRegistry registry = new CollectorRegistry();
    final SqlMetricCollector collector;

    @SuppressWarnings("unchecked")
    Fixture(String query, boolean multi, String[] values, String[] counters) throws Exception {
      config = Files.createTempFile("collection-regression", ".json");
      String jdbc = "jdbc:h2:mem:" + java.util.UUID.randomUUID();
      connection = DriverManager.getConnection(jdbc, "sa", "");
      sql = connection.createStatement();
      JSONObject root = new JSONObject();
      root.put("driver_class", "org.h2.Driver"); root.put("jdbc_url", jdbc);
      root.put("username", "sa"); root.put("password", "");
      JSONObject definition = SqlCollectionTestSupport.query("PROBE", query);
      definition.put("value_columns", SqlCollectionTestSupport.array(values));
      definition.put("counter_columns", SqlCollectionTestSupport.array(counters));
      JSONArray queries = new JSONArray(); queries.add(definition); root.put("queries", queries);
      Files.write(config, root.toJSONString().getBytes(StandardCharsets.UTF_8));
      AppLogger logger = AppLogger.getSingleton(false);
      ExporterSettings settings = new ExporterSettings(logger, config.toFile());
      settings.getQueryDefinitions();
      provider = new JdbcConnectionProvider(settings);
      collector = new SqlMetricCollector(logger, registry, settings, provider,
          new ExporterHealth(registry).registerQuery("PROBE"), 60, 5, multi, query, false,
          "PROBE", new String[0], new String[0], new String[0], values);
    }

    double health(String name) {
      return registry.getSampleValue(name, new String[]{"query"}, new String[]{"PROBE"});
    }
    void assertFailedAndEmpty() {
      assertEquals(0, health("ograc_query_success"), 0);
      assertFalse(java.util.Collections.list(registry.metricFamilySamples()).stream()
          .anyMatch(f -> f.name.startsWith("PROBE__")));
    }
    public void close() throws Exception {
      collector.stop(); sql.close(); connection.close(); Files.deleteIfExists(config);
    }
  }
}
