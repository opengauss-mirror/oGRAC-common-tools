package org.opengauss.ograc.exporter.metrics;

import com.github.theprez.jcmdutils.AppLogger;
import io.prometheus.client.CollectorRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.opengauss.ograc.exporter.config.ExporterSettings;
import org.opengauss.ograc.exporter.db.JdbcConnectionProvider;

/** Shared setup only; each test keeps its query configuration and assertions. */
final class SqlCollectionTestSupport {
  private SqlCollectionTestSupport() {}

  @SuppressWarnings("unchecked")
  static JSONArray array(String... values) {
    JSONArray result = new JSONArray();
    java.util.Collections.addAll(result, values);
    return result;
  }

  @SuppressWarnings("unchecked")
  static JSONObject query(String name, String sql) {
    JSONObject query = new JSONObject();
    query.put("name", name); query.put("prefix", name); query.put("sql", sql);
    query.put("include_builtin_labels", false);
    return query;
  }

  @SuppressWarnings("unchecked")
  static CollectorRegistry collect(JSONObject query, AppLogger logger, String... setupSql) throws Exception {
    Path config = Files.createTempFile("sql-collection-test", ".json");
    String jdbc = "jdbc:h2:mem:test_" + java.util.UUID.randomUUID().toString().replace("-", "");
    JdbcConnectionProvider provider = null;
    try (Connection connection = DriverManager.getConnection(jdbc, "sa", "");
         Statement statement = connection.createStatement()) {
      for (String sql : setupSql) statement.execute(sql);
      JSONObject root = new JSONObject(); JSONArray queries = new JSONArray(); queries.add(query);
      root.put("queries", queries); root.put("driver_class", "org.h2.Driver");
      root.put("jdbc_url", jdbc); root.put("username", "sa"); root.put("password", "");
      Files.write(config, root.toJSONString().getBytes(StandardCharsets.UTF_8));
      ExporterSettings settings = new ExporterSettings(logger, config.toFile());
      ExporterSettings.QueryDefinition definition = settings.getQueryDefinitions().get(0);
      provider = new JdbcConnectionProvider(settings);
      CollectorRegistry registry = new CollectorRegistry();
      SqlMetricCollector collector = new SqlMetricCollector(logger, registry, settings, provider,
          new ExporterHealth(registry).registerQuery(definition.getName()), 60, 5, definition.isMultiRow(),
          definition.getSql(), false, definition.getGaugePrefix(), definition.getLabelNames(), definition.getLabelValues(),
          definition.getSqlLabelColumns(), definition.getValueColumns(), "single", definition.getName());
      collector.collectWithin(-1);
      return registry;
    } finally {
      try { if (provider != null) provider.close(); }
      finally { Files.deleteIfExists(config); }
    }
  }
}
