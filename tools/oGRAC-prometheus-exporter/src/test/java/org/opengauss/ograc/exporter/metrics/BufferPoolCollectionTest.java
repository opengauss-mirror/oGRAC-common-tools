package org.opengauss.ograc.exporter.metrics;

import com.github.theprez.jcmdutils.AppLogger;
import io.prometheus.client.CollectorRegistry;
import java.io.File;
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

public class BufferPoolCollectionTest {
  @Test
  public void defaultQueryKeepsPoolsWithSameNameSeparate() throws Exception {
    AppLogger logger = AppLogger.getSingleton(false);
    ExporterSettings defaults = new ExporterSettings(logger,
        new File("config/exporter/config.json"));
    ExporterSettings.QueryDefinition q = defaults.getQueryDefinitions().stream()
        .filter(item -> item.getName().equals("BUFFER_POOL_STATS")).findFirst().get();
    String jdbc = "jdbc:h2:mem:pool_labels";
    Path config = Files.createTempFile("pool-labels", ".json");
    JdbcConnectionProvider provider = null;
    try (Connection connection = DriverManager.getConnection(jdbc, "sa", "");
         Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE DV_BUFFER_POOL_STATS(ID INT, NAME VARCHAR, SET_MSIZE INT,"
          + " CNUM_REPL INT, CNUM_WRITE INT, CNUM_FREE INT, CNUM_PINNED INT, CNUM_RO INT,"
          + " RECYCLED INT, WRITE_LEN INT)");
      statement.execute("INSERT INTO DV_BUFFER_POOL_STATS VALUES"
          + " (0,'DATA BUFFER POOL',100,0,20,30,10,0,0,0),"
          + " (1,'DATA BUFFER POOL',200,0,70,40,15,0,0,0)");
      Files.write(config, ("{\"driver_class\":\"org.h2.Driver\",\"jdbc_url\":\"" + jdbc
          + "\",\"username\":\"sa\",\"password\":\"\"}").getBytes(StandardCharsets.UTF_8));
      ExporterSettings settings = new ExporterSettings(logger, config.toFile());
      provider = new JdbcConnectionProvider(settings, new ConnectionRetryPolicy(System::nanoTime));
      CollectorRegistry registry = new CollectorRegistry();
      SqlMetricCollector collector = new SqlMetricCollector(logger, registry, settings, provider,
          new ExporterHealth(registry).registerQuery(q.getName()), 60, 5, false, q.getSql(), false,
          q.getGaugePrefix(), new String[0], new String[0], q.getSqlLabelColumns(), q.getValueColumns());
      collector.collectWithin(-1);
      assertEquals(20, value(registry, "0"), 0);
      assertEquals(70, value(registry, "1"), 0);
      statement.execute("UPDATE DV_BUFFER_POOL_STATS SET CNUM_WRITE=21 WHERE ID=0");
      collector.collectWithin(-1);
      assertEquals(21, value(registry, "0"), 0);
      assertEquals(70, value(registry, "1"), 0);
      assertNull(registry.getSampleValue("BUFFER_POOL_STATS__ID"));
    } finally {
      if (provider != null) { provider.discardConnection(); }
      Files.deleteIfExists(config);
    }
  }

  private static Double value(CollectorRegistry registry, String id) {
    return registry.getSampleValue("BUFFER_POOL_STATS__CNUM_WRITE",
        new String[] {"ID", "NAME"}, new String[] {id, "DATA BUFFER POOL"});
  }
}
