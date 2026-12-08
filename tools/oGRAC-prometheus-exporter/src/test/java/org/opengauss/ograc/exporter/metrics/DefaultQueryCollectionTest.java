package org.opengauss.ograc.exporter.metrics;

import com.github.theprez.jcmdutils.AppLogger;
import io.prometheus.client.Collector;
import io.prometheus.client.CollectorRegistry;
import java.io.FileReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.junit.Test;
import org.opengauss.ograc.exporter.config.ExporterSettings;
import org.opengauss.ograc.exporter.db.ConnectionRetryPolicy;
import org.opengauss.ograc.exporter.db.JdbcConnectionProvider;
import static org.junit.Assert.*;

public class DefaultQueryCollectionTest {
  @Test public void lockSnapshotRemovesDisappearedGroupsButSurvivesQueryFailure() throws Exception {
    try (Fixture f = new Fixture("DRC_LOCAL_LOCK_INFO")) {
      f.sql.execute("CREATE TABLE DV_DRC_LOCAL_LOCK_INFO(DRID_TYPE VARCHAR, IS_LOCKED INT, LOCK_MODE INT, COUNT BIGINT)");
      f.sql.execute("INSERT INTO DV_DRC_LOCAL_LOCK_INFO VALUES ('PROFILE',0,2,3),('PROFILE',0,2,4),('DDL',0,1,5)");
      String metric = "DRC_LOCAL_LOCK_INFO__COUNT";
      String[] labels = {"DRID_TYPE", "IS_LOCKED", "LOCK_MODE"};
      f.collect();
      assertEquals(7, f.value(metric, labels, "PROFILE", "0", "2"), 0);
      f.sql.execute("UPDATE DV_DRC_LOCAL_LOCK_INFO SET LOCK_MODE=0 WHERE DRID_TYPE='PROFILE'");
      f.collect();
      assertNull(f.value(metric, labels, "PROFILE", "0", "2"));
      assertEquals(7, f.value(metric, labels, "PROFILE", "0", "0"), 0);
      f.sql.execute("ALTER TABLE DV_DRC_LOCAL_LOCK_INFO RENAME TO SAVED_LOCKS");
      f.collector.collectWithin(-1);
      assertEquals(0, f.registry.getSampleValue("ograc_query_success", new String[]{"query"}, new String[]{"DRC_LOCAL_LOCK_INFO"}), 0);
      assertEquals(7, f.value(metric, labels, "PROFILE", "0", "0"), 0);
      f.sql.execute("ALTER TABLE SAVED_LOCKS RENAME TO DV_DRC_LOCAL_LOCK_INFO");
      f.sql.execute("DELETE FROM DV_DRC_LOCAL_LOCK_INFO");
      f.collect();
      assertNull(f.value(metric, labels, "PROFILE", "0", "0"));
      assertNull(f.value(metric, labels, "DDL", "0", "1"));
      f.sql.execute("INSERT INTO DV_DRC_LOCAL_LOCK_INFO VALUES ('DDL',0,2,9)");
      f.collect();
      assertEquals(9, f.value(metric, labels, "DDL", "0", "2"), 0);
    }
  }

  @Test public void bufferWaitCountAndTimeAreDatabaseOwnedCumulativeCounters() throws Exception {
    try (Fixture f = new Fixture("WAIT_STATS")) {
      f.sql.execute("CREATE TABLE DV_WAIT_STATS(CLASS VARCHAR, COUNT BIGINT, TIME BIGINT)");
      f.sql.execute("INSERT INTO DV_WAIT_STATS VALUES ('DATA BLOCK',10,1000)");
      f.collect();
      String[] labels = {"CLASS"};
      assertEquals(10, f.value("WAIT_STATS__COUNT_total", labels, "DATA BLOCK"), 0);
      assertEquals(1000, f.value("WAIT_STATS__TIME_total", labels, "DATA BLOCK"), 0);
      assertNull(f.value("WAIT_STATS__TIME", labels, "DATA BLOCK"));
      java.util.Enumeration<Collector.MetricFamilySamples> families = f.registry.metricFamilySamples();
      int counters = 0;
      while (families.hasMoreElements()) {
        Collector.MetricFamilySamples family = families.nextElement();
        if (family.name.startsWith("WAIT_STATS__")) {
          assertEquals(Collector.Type.COUNTER, family.type); counters++;
        }
      }
      assertEquals(2, counters);
      f.sql.execute("UPDATE DV_WAIT_STATS SET COUNT=12, TIME=1500");
      f.collect();
      // Repeated collection publishes the source total; it must not add it again.
      assertEquals(1500, f.value("WAIT_STATS__TIME_total", labels, "DATA BLOCK"), 0);
      f.collect();
      assertEquals(1500, f.value("WAIT_STATS__TIME_total", labels, "DATA BLOCK"), 0);
      f.sql.execute("UPDATE DV_WAIT_STATS SET TIME=-1");
      f.collector.collectWithin(-1);
      assertNull(f.value("WAIT_STATS__TIME_total", labels, "DATA BLOCK"));
      assertEquals(12, f.value("WAIT_STATS__COUNT_total", labels, "DATA BLOCK"), 0);
      assertEquals(0, f.registry.getSampleValue("ograc_query_success",
          new String[]{"query"}, new String[]{"WAIT_STATS"}), 0);
    }
  }

  @Test public void checkpointWaitsKeepOriginalQueryAndDefaultQueryCount() throws Exception {
    try (Fixture f = new Fixture("CKPT_STATUS")) {
      f.sql.execute("CREATE TABLE DV_CKPT_STATS(TYPE VARCHAR, FLUSH_PAGES BIGINT,"
          + " TASK_COUNT BIGINT, RUN_TIME DOUBLE, WAIT_COUNT BIGINT, CLEAN_EDP BIGINT)");
      f.sql.execute("INSERT INTO DV_CKPT_STATS VALUES ('FULL',10,2,0.5,15,3), ('TIMED',20,4,1.0,15,6)");
      f.collect();
      assertEquals(10, f.value("CKPT_STATUS__FLUSH_PAGES_total", new String[]{"TYPE"}, "FULL"), 0);
      assertEquals(15, f.value("CKPT_STATUS__WAIT_COUNT_total", new String[]{"TYPE"}, "FULL"), 0);
      assertEquals(15, f.value("CKPT_STATUS__WAIT_COUNT_total", new String[]{"TYPE"}, "TIMED"), 0);
    }
    try (FileReader reader = new FileReader("config/exporter/config.json")) {
      JSONArray queries = (JSONArray) ((JSONObject) new JSONParser().parse(reader)).get("queries");
      assertEquals(22, queries.size());
      int enabled = 0;
      for (Object item : queries) {
        JSONObject q = (JSONObject) item;
        assertNotEquals("CKPT_GLOBAL_STATS", q.get("name"));
        if (!Boolean.FALSE.equals(q.get("enabled"))) enabled++;
      }
      assertEquals(21, enabled);
    }
  }
  @Test public void latchWaitTimeSourceIsExportedAsSleepCount() throws Exception {
    try (Fixture f = new Fixture("LATCH_STATS")) {
      f.sql.execute("CREATE TABLE DV_LATCHS(NAME VARCHAR, GETS BIGINT, MISSES BIGINT,"
          + " SPIN_GETS BIGINT, WAIT_TIME BIGINT)");
      f.sql.execute("INSERT INTO DV_LATCHS VALUES ('HEAP',100,20,5,7)");
      f.collect();
      assertEquals(7, f.value("LATCH_STATS__SLEEPS_total", new String[]{"NAME"}, "HEAP"), 0);
      assertNull(f.value("LATCH_STATS__WAIT_TIME_total", new String[]{"NAME"}, "HEAP"));
      f.sql.execute("UPDATE DV_LATCHS SET WAIT_TIME=9");
      f.collect();
      assertEquals(9, f.value("LATCH_STATS__SLEEPS_total", new String[]{"NAME"}, "HEAP"), 0);
      // A truncated negative source count must not be repaired or published as a valid counter.
      f.sql.execute("UPDATE DV_LATCHS SET WAIT_TIME=-1");
      f.collector.collectWithin(-1);
      assertNull(f.value("LATCH_STATS__SLEEPS_total", new String[]{"NAME"}, "HEAP"));
      assertEquals(100, f.value("LATCH_STATS__GETS_total", new String[]{"NAME"}, "HEAP"), 0);
      assertEquals(0, f.registry.getSampleValue("ograc_query_success",
          new String[]{"query"}, new String[]{"LATCH_STATS"}), 0);
    }
  }

  @Test public void bufferPagesSumEveryPoolWithTheSameType() throws Exception {
    try (Fixture f = new Fixture("BUFFER_PAGE_STATS")) {
      f.sql.execute("CREATE TABLE DV_BUFFER_PAGE_STATS(POOL_ID INT, TYPE VARCHAR,"
          + " CNUM_TOTAL INT, CNUM_CLEAN INT, CNUM_DIRTY INT)");
      f.sql.execute("INSERT INTO DV_BUFFER_PAGE_STATS VALUES"
          + " (0,'HEAP',10,8,2),(1,'HEAP',20,15,5),(1,'BTREE',40,30,10)");
      f.collect();
      assertEquals(30, f.value("BUFFER_PAGE_STATS__CNUM_TOTAL", new String[]{"TYPE"}, "HEAP"), 0);
      assertEquals(23, f.value("BUFFER_PAGE_STATS__CNUM_CLEAN", new String[]{"TYPE"}, "HEAP"), 0);
      assertEquals(7, f.value("BUFFER_PAGE_STATS__CNUM_DIRTY", new String[]{"TYPE"}, "HEAP"), 0);
      assertEquals(40, f.value("BUFFER_PAGE_STATS__CNUM_TOTAL", new String[]{"TYPE"}, "BTREE"), 0);
      f.sql.execute("UPDATE DV_BUFFER_PAGE_STATS SET CNUM_TOTAL=25 WHERE POOL_ID=1 AND TYPE='HEAP'");
      f.collect();
      assertEquals(35, f.value("BUFFER_PAGE_STATS__CNUM_TOTAL", new String[]{"TYPE"}, "HEAP"), 0);
    }
  }

  @Test public void localLocksSumCountsButKeepStatesAndModesSeparate() throws Exception {
    try (Fixture f = new Fixture("DRC_LOCAL_LOCK_INFO")) {
      f.sql.execute("CREATE TABLE DV_DRC_LOCAL_LOCK_INFO(DRID_TYPE VARCHAR,"
          + " IS_LOCKED INT, LOCK_MODE INT, COUNT INT)");
      f.sql.execute("INSERT INTO DV_DRC_LOCAL_LOCK_INFO VALUES"
          + " ('TABLE',1,2,3),('TABLE',1,2,7),('TABLE',0,2,5),('TABLE',1,3,11)");
      f.collect();
      String[] labels = {"DRID_TYPE", "IS_LOCKED", "LOCK_MODE"};
      assertEquals(10, f.value("DRC_LOCAL_LOCK_INFO__COUNT", labels, "TABLE", "1", "2"), 0);
      assertEquals(5, f.value("DRC_LOCAL_LOCK_INFO__COUNT", labels, "TABLE", "0", "2"), 0);
      assertEquals(11, f.value("DRC_LOCAL_LOCK_INFO__COUNT", labels, "TABLE", "1", "3"), 0);
      assertNull(f.registry.getSampleValue("DRC_LOCAL_LOCK_INFO__IS_LOCKED"));
    }
  }

  @Test public void dssReadClearDeltasRemainGaugesWhenTheyDecrease() throws Exception {
    try (Fixture f = new Fixture("DSS_TIME_STATS")) {
      String[] columns = f.query.getValueColumns();
      StringBuilder ddl = new StringBuilder("CREATE TABLE DV_DSS_TIME_STATS(");
      StringBuilder values = new StringBuilder();
      for (String column : columns) {
        if (values.length() > 0) { ddl.append(','); values.append(','); }
        ddl.append(column).append(" BIGINT"); values.append("100");
      }
      f.sql.execute(ddl.append(')').toString());
      f.sql.execute("INSERT INTO DV_DSS_TIME_STATS VALUES(" + values + ")");
      f.collect();
      assertEquals(100, f.registry.getSampleValue("DSS_TIME_STATS__PWRITE_WAIT_COUNT"), 0);
      f.sql.execute("UPDATE DV_DSS_TIME_STATS SET PWRITE_WAIT_COUNT=11");
      f.collect();
      assertEquals(11, f.registry.getSampleValue("DSS_TIME_STATS__PWRITE_WAIT_COUNT"), 0);
      assertNull(f.registry.getSampleValue("DSS_TIME_STATS__PWRITE_WAIT_COUNT_total"));
      java.util.Enumeration<Collector.MetricFamilySamples> families = f.registry.metricFamilySamples();
      int gauges = 0;
      while (families.hasMoreElements()) {
        Collector.MetricFamilySamples family = families.nextElement();
        if (family.name.startsWith("DSS_TIME_STATS__")) {
          assertEquals(Collector.Type.GAUGE, family.type); gauges++;
        }
      }
      assertEquals(columns.length, gauges);
    }
  }

  private static final class Fixture implements AutoCloseable {
    final Path config;
    final Connection connection;
    final Statement sql;
    final ExporterSettings.QueryDefinition query;
    final JdbcConnectionProvider provider;
    final CollectorRegistry registry = new CollectorRegistry();
    final SqlMetricCollector collector;

    Fixture(String name) throws Exception {
      JSONObject selected = null;
      try (FileReader reader = new FileReader("config/exporter/config.json")) {
        JSONObject defaults = (JSONObject) new JSONParser().parse(reader);
        for (Object item : (JSONArray) defaults.get("queries")) {
          JSONObject q = (JSONObject) item;
          if (name.equals(q.get("name"))) selected = q;
        }
      }
      assertNotNull(selected);
      String jdbc = "jdbc:h2:mem:defaults_" + name;
      connection = DriverManager.getConnection(jdbc, "sa", "");
      sql = connection.createStatement();
      JSONObject settingsJson = new JSONObject();
      settingsJson.put("driver_class", "org.h2.Driver"); settingsJson.put("jdbc_url", jdbc);
      settingsJson.put("username", "sa"); settingsJson.put("password", "");
      JSONArray queries = new JSONArray(); queries.add(selected); settingsJson.put("queries", queries);
      config = Files.createTempFile("default-query", ".json");
      Files.write(config, settingsJson.toJSONString().getBytes(StandardCharsets.UTF_8));
      AppLogger logger = AppLogger.getSingleton(false);
      ExporterSettings settings = new ExporterSettings(logger, config.toFile());
      query = settings.getQueryDefinitions().get(0);
      provider = new JdbcConnectionProvider(settings, new ConnectionRetryPolicy(System::nanoTime));
      collector = new SqlMetricCollector(logger, registry, settings, provider,
          new ExporterHealth(registry).registerQuery(name), 60, 5, false, query.getSql(), false,
          query.getGaugePrefix(), new String[0], new String[0], query.getSqlLabelColumns(), query.getValueColumns());
    }

    void collect() throws Exception {
      collector.collectWithin(-1);
      assertEquals(1, registry.getSampleValue("ograc_query_success", new String[]{"query"},
          new String[]{query.getName()}), 0);
    }
    Double value(String metric, String[] labels, String... values) {
      return registry.getSampleValue(metric, labels, values);
    }
    public void close() throws Exception {
      provider.discardConnection(); sql.close(); connection.close(); Files.deleteIfExists(config);
    }
  }
}
