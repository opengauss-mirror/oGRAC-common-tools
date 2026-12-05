package org.opengauss.ograc.exporter.config;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import com.github.theprez.jcmdutils.AppLogger;
import org.opengauss.ograc.exporter.config.ExporterSettings.TargetDefinition;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ExporterSettingsTest {
  @Test
  public void portRejectsInvalidJsonValuesAndAcceptsOnlyIntegerRange() throws Exception {
    java.util.Map<String, String> empty = java.util.Collections.emptyMap();
    assertEquals(ExporterSettings.DEFAULT_PORT, runtimeSettings("{}").getPort(empty, ""));
    for (int port : new int[] { 1, 9853, 65535 }) {
      assertEquals(port, runtimeSettings("{\"port\":" + port + "}").getPort(empty, ""));
    }
    for (String value : new String[] { "0", "-1", "65536", "4294977149", "9853.5",
        "\"8080\"", "null", "true", "[]", "{}" }) {
      try {
        runtimeSettings("{\"port\":" + value + "}").getPort(empty, "");
        org.junit.Assert.fail("Expected invalid port: " + value);
      } catch (IllegalArgumentException expected) {
        assertTrue(expected.getMessage().contains("port must be an integer between 1 and 65535"));
      }
    }
  }

  @Test
  public void portOverridesPreservePrecedenceAndRejectInvalidEffectiveValue() throws Exception {
    ExporterSettings settings = runtimeSettings("{\"port\":9000}");
    java.util.Map<String, String> environment = new java.util.LinkedHashMap<>();
    assertEquals(9001, settings.getPort(environment, "9001"));
    environment.put("PORT", "9002");
    assertEquals(9002, settings.getPort(environment, "9001"));
    environment.put("OGRAC_EXPORTER_PORT", "9003");
    assertEquals(9003, settings.getPort(environment, "9001"));
    for (String source : new String[] { "OGRAC_EXPORTER_PORT", "PORT", "ogracexporter.port" }) {
      for (String value : new String[] { "0", "-1", "65536", "4294967296", "9853.5", "abc", " 8080", "+8080" }) {
        environment.clear();
        String property = "9001";
        if ("ogracexporter.port".equals(source)) property = value;
        else environment.put(source, value);
        try {
          settings.getPort(environment, property);
          org.junit.Assert.fail("Expected invalid port from " + source);
        } catch (IllegalArgumentException expected) {
          assertTrue(expected.getMessage().contains(source));
        }
      }
    }
  }

  @Test(expected = IllegalArgumentException.class)
  public void rejectsCounterColumnOutsideValueColumns() throws Exception {
    parse("{\"queries\":[{\"name\":\"stats\",\"sql\":\"SELECT 1\","
        + "\"value_columns\":[\"VALUE\"],\"counter_columns\":[\"MISSING\"]}]}");
  }

  @Test(expected = IllegalArgumentException.class)
  public void rejectsMixedCounterWithoutNameLabel() throws Exception {
    parse("{\"queries\":[{\"name\":\"stats\",\"sql\":\"SELECT 1\","
        + "\"value_columns\":[\"VALUE\"],\"counter_rows\":{\"VALUE\":[\"commits\"]}}]}");
  }
  @Rule
  public TemporaryFolder temp = new TemporaryFolder();

  @Test
  public void queryCanInheritOverrideOrDisableTimeout() throws Exception {
    List<ExporterSettings.QueryDefinition> queries = parse("{\"timeout_seconds\":8,\"queries\":["
        + "{\"sql\":\"SELECT 1\"},{\"sql\":\"SELECT 2\",\"timeout_seconds\":3},"
        + "{\"sql\":\"SELECT 3\",\"timeout_seconds\":0}]}");
    assertEquals(8, queries.get(0).getTimeoutSeconds());
    assertEquals(3, queries.get(1).getTimeoutSeconds());
    assertEquals(0, queries.get(2).getTimeoutSeconds());
    assertEquals(5, parse("{\"queries\":[{\"sql\":\"SELECT 1\"}]}").get(0).getTimeoutSeconds());
  }

  @Test
  public void intervalDefaultsToSixtySecondsAndValidatesRange() throws Exception {
    assertEquals(60L, parse("{\"queries\":[{\"sql\":\"SELECT 1\"}]}").get(0).getInterval());
    for (long value : new long[] { 1, 60, 300, 86400 }) {
      assertEquals(value, parse("{\"queries\":[{\"sql\":\"SELECT 1\",\"interval\":"
          + value + "}]}").get(0).getInterval());
    }
    for (String value : new String[] { "0", "-1", "86401", "2147483647", "9223372036854775807",
        "null", "1.5", "\"60\"", "true", "[]", "{}" }) {
      try {
        parse("{\"queries\":[{\"name\":\"probe\",\"sql\":\"SELECT 1\",\"interval\":" + value + "}]}");
        org.junit.Assert.fail("Expected invalid interval: " + value);
      } catch (IllegalArgumentException expected) {
        assertTrue(expected.getMessage().contains("query probe: interval must be an integer between 1 and 86400"));
      }
    }
  }

  @Test(expected = IllegalArgumentException.class)
  public void rejectsFractionalTimeout() throws Exception {
    parse("{\"queries\":[{\"sql\":\"SELECT 1\",\"timeout_seconds\":0.5}]}");
  }

  @Test
  public void defaultDrcUsesBoundedFrequencySummaryAndDisablesPageDetails() throws Exception {
    ExporterSettings settings = new ExporterSettings(AppLogger.getSingleton(false),
        new File("config/exporter/config.json"));
    List<ExporterSettings.QueryDefinition> queries = settings.getQueryDefinitions();
    assertTrue(queries.stream().noneMatch(q -> q.getName().equals("DRC_BUF_INFO")));
    ExporterSettings.QueryDefinition summary = queries.stream()
        .filter(q -> q.getName().equals("DRC_BUF_SUMMARY")).findFirst().get();
    assertEquals(300L, summary.getInterval());
    assertEquals(15, summary.getTimeoutSeconds());
    assertEquals(4, summary.getValueColumns().length);
    assertEquals(0, summary.getSqlLabelColumns().length);
    try (java.sql.Connection connection = java.sql.DriverManager.getConnection("jdbc:h2:mem:drc_summary");
        java.sql.Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE DV_DRC_BUF_INFO(CONVERTQ_LEN DOUBLE)");
      try (java.sql.ResultSet rs = statement.executeQuery(summary.getSql())) {
        assertTrue(rs.next());
        for (int i = 1; i <= 4; i++) {
          assertEquals(0.0, rs.getDouble(i), 0.0001);
          assertTrue(!rs.wasNull());
        }
      }
      statement.execute("INSERT INTO DV_DRC_BUF_INFO VALUES (0), (2), (4)");
      try (java.sql.ResultSet rs = statement.executeQuery(summary.getSql())) {
        assertTrue(rs.next());
        assertEquals(3, rs.getInt("PAGE_COUNT"));
        assertEquals(4.0, rs.getDouble("MAX_QUEUE_LEN"), 0.0001);
        assertEquals(2.0, rs.getDouble("AVG_QUEUE_LEN"), 0.0001);
        assertEquals(2, rs.getInt("QUEUED_PAGE_COUNT"));
      }
    }
  }

  @Test
  public void resolvesMultiTargetConfigPathsRelativeToParent() throws Exception {
    File targetConfig = temp.newFile("target.json");
    Files.write(targetConfig.toPath(), "{\"queries\":[]}".getBytes(StandardCharsets.UTF_8));
    File multiConfig = temp.newFile("multi.json");
    Files.write(multiConfig.toPath(), ("{\"query_config_file\":\"unused.json\",\"targets\":["
        + "{\"id\":\"cluster_a_db1\","
        + "\"config_file\":\"target.json\"}]}").getBytes(StandardCharsets.UTF_8));

    ExporterSettings settings = new ExporterSettings(AppLogger.getSingleton(false), multiConfig);
    assertTrue(settings.isMultiTargetConfig());
    List<TargetDefinition> targets = settings.getTargets();
    assertEquals(1, targets.size());
    assertEquals("cluster_a_db1", targets.get(0).getId());
    assertEquals(targetConfig.getAbsolutePath(), targets.get(0).getConfigFile().getAbsolutePath());
  }

  @Test
  public void sharesQueryConfigAndAppliesInlineTargetOverrides() throws Exception {
    File queryConfig = temp.newFile("queries.json");
    Files.write(queryConfig.toPath(), "{\"queries\":[{\"name\":\"probe\",\"sql\":\"SELECT 1\"}]}"
        .getBytes(StandardCharsets.UTF_8));
    File multiConfig = temp.newFile("multi.json");
    Files.write(multiConfig.toPath(), ("{\"query_config_file\":\"queries.json\",\"targets\":["
        + "{\"id\":\"cluster_a_db1\",\"jdbc_url\":\"jdbc:h2:mem:a\","
        + "\"username\":\"user_a\",\"password\":\"secret_a\",\"hostname\":\"db-a\"},"
        + "{\"id\":\"cluster_b_db1\",\"jdbc_url\":\"jdbc:h2:mem:b\","
        + "\"username\":\"user_b\",\"password\":\"secret_b\",\"hostname\":\"db-b\"}]} ")
            .getBytes(StandardCharsets.UTF_8));

    List<TargetDefinition> targets = new ExporterSettings(AppLogger.getSingleton(false), multiConfig).getTargets();
    assertEquals(2, targets.size());
    assertEquals(queryConfig.getAbsolutePath(), targets.get(0).getConfigFile().getAbsolutePath());
    assertEquals(queryConfig.getAbsolutePath(), targets.get(1).getConfigFile().getAbsolutePath());

    ExporterSettings target = new ExporterSettings(AppLogger.getSingleton(false), targets.get(1).getConfigFile(),
        targets.get(1).getId(), targets.get(1).getOverrides());
    assertEquals("jdbc:h2:mem:b", target.getDriverUrl());
    assertEquals("user_b", target.getUsername());
    assertEquals("secret_b", target.getPassword());
    assertEquals("db-b", target.getHostNameForDisplay());
    assertEquals("probe", target.getQueryDefinitions().get(0).getName());
  }

  @Test(expected = IllegalArgumentException.class)
  public void rejectsTargetIdsThatWouldShareEnvironmentOverrides() throws Exception {
    File targetConfig = temp.newFile("target.json");
    File multiConfig = temp.newFile("multi.json");
    Files.write(multiConfig.toPath(), ("{\"targets\":["
        + "{\"id\":\"cluster-a\",\"config_file\":\"target.json\"},"
        + "{\"id\":\"cluster_a\",\"config_file\":\"target.json\"}]}")
            .getBytes(StandardCharsets.UTF_8));
    new ExporterSettings(AppLogger.getSingleton(false), multiConfig).getTargets();
  }

  private List<ExporterSettings.QueryDefinition> parse(String json) throws Exception {
    File config = temp.newFile();
    Files.write(config.toPath(), json.getBytes(StandardCharsets.UTF_8));
    return new ExporterSettings(AppLogger.getSingleton(false), config).getQueryDefinitions();
  }

  @Test
  public void entryRuntimeParametersReachSharedAndIndependentTargets() throws Exception {
    File queries = temp.newFile("shared-runtime.json");
    File custom = temp.newFile("custom-runtime.json");
    byte[] content = "{\"timeout_seconds\":9,\"queries\":[{\"sql\":\"SELECT 1\"}]}"
        .getBytes(StandardCharsets.UTF_8);
    Files.write(queries.toPath(), content);
    Files.write(custom.toPath(), content);
    File entry = temp.newFile("entry-runtime.json");
    Files.write(entry.toPath(), ("{\"collection_parallelism\":2,"
        + "\"connect_timeout_seconds\":6,\"socket_timeout_seconds\":7,"
        + "\"query_config_file\":\"shared-runtime.json\",\"targets\":[{\"id\":\"a\"},"
        + "{\"id\":\"b\",\"config_file\":\"custom-runtime.json\"}]}" ).getBytes(StandardCharsets.UTF_8));
    ExporterSettings root = new ExporterSettings(AppLogger.getSingleton(false), entry);
    for (TargetDefinition definition : root.getTargets()) {
      ExporterSettings target = new ExporterSettings(AppLogger.getSingleton(false),
          definition.getConfigFile(), definition.getId(), definition.getOverrides());
      assertEquals(2, target.getCollectionParallelism());
      assertEquals(128, target.getCollectionQueueCapacity());
      assertEquals(10, target.getRefreshWaitSeconds());
      assertEquals(6, target.getConnectTimeoutSeconds());
      assertEquals(7, target.getSocketTimeoutSeconds());
      assertEquals(9, target.getQueryDefinitions().get(0).getTimeoutSeconds());
    }
  }

  @Test
  public void rejectsRuntimeParametersInQueryFilesWithMigrationMessage() throws Exception {
    for (String key : new String[] { "collection_parallelism", "connect_timeout_seconds", "socket_timeout_seconds" }) {
      File config = temp.newFile();
      Files.write(config.toPath(), ("{\"" + key + "\":4,\"queries\":[]}").getBytes(StandardCharsets.UTF_8));
      try {
        new ExporterSettings(AppLogger.getSingleton(false), config, "db");
        org.junit.Assert.fail("Expected misplaced runtime parameter rejection: " + key);
      } catch (IllegalArgumentException expected) {
        assertTrue(expected.getMessage().contains(key));
        assertTrue(expected.getMessage().contains("multi-target entry file"));
      }
    }
  }

  @Test
  public void targetsUseEntryDefaultsInsteadOfIndependentQueryDefaults() throws Exception {
    File queries = temp.newFile("default-queries.json");
    Files.write(queries.toPath(), "{\"queries\":[]}".getBytes(StandardCharsets.UTF_8));
    File entry = temp.newFile("default-entry.json");
    Files.write(entry.toPath(), ("{\"query_config_file\":\"default-queries.json\","
        + "\"targets\":[{\"id\":\"a\"}]}").getBytes(StandardCharsets.UTF_8));
    ExporterSettings root = new ExporterSettings(AppLogger.getSingleton(false), entry);
    TargetDefinition definition = root.getTargets().get(0);
    ExporterSettings target = new ExporterSettings(AppLogger.getSingleton(false),
        definition.getConfigFile(), definition.getId(), definition.getOverrides());
    assertEquals(root.getRuntimeParameters(), target.getRuntimeParameters());
    assertEquals(4, target.getCollectionParallelism());
    assertEquals(128, target.getCollectionQueueCapacity());
    assertEquals(10, target.getRefreshWaitSeconds());
    assertEquals(5, target.getConnectTimeoutSeconds());
    assertEquals(15, target.getSocketTimeoutSeconds());
  }

  @Test
  public void rejectsRuntimeParametersPlacedInsideTargetDefinition() throws Exception {
    for (String key : new String[] { "collection_parallelism", "connect_timeout_seconds", "socket_timeout_seconds" }) {
      File queries = temp.newFile();
      Files.write(queries.toPath(), "{\"queries\":[]}".getBytes(StandardCharsets.UTF_8));
      File entry = temp.newFile();
      Files.write(entry.toPath(), ("{\"targets\":[{\"id\":\"a\",\"config_file\":\""
          + queries.getName() + "\",\"" + key + "\":4}]}").getBytes(StandardCharsets.UTF_8));
      try {
        new ExporterSettings(AppLogger.getSingleton(false), entry).getTargets();
        org.junit.Assert.fail("Expected invalid scope: " + key);
      } catch (IllegalArgumentException expected) {
        assertTrue(expected.getMessage().contains("top level"));
      }
    }
  }

  @Test
  public void runtimeLimitsAcceptBoundariesAndRejectInvalidValues() throws Exception {
    String[] keys = { "collection_parallelism", "connect_timeout_seconds", "socket_timeout_seconds" };
    int[] maxima = { 16, 30, 120 };
    for (int i = 0; i < keys.length; i++) {
      String key = keys[i];
      for (int value : new int[] { 1, maxima[i] }) {
        ExporterSettings settings = runtimeSettings("{\"" + key + "\":" + value + "}");
        assertEquals(Integer.toString(value), settings.getRuntimeParameters().get(key));
      }
      for (String value : new String[] { "0", "-1", Integer.toString(maxima[i] + 1),
          "null", "1.5", "\"4\"", "true", "[]", "{}" }) {
        try {
          runtimeSettings("{\"" + key + "\":" + value + "}").getRuntimeParameters();
          org.junit.Assert.fail("Expected invalid value: " + key + "=" + value);
        } catch (IllegalArgumentException expected) {
          assertTrue(expected.getMessage().contains("between 1 and " + maxima[i]));
        }
      }
    }
  }

  @Test
  public void retiredSettingsAreRejectedEvenAtTheirFormerDefaults() throws Exception {
    String[] keys = { "collection_queue_capacity", "refresh_wait_seconds" };
    int[] defaults = { 128, 10 };
    File query = temp.newFile();
    Files.write(query.toPath(), "{\"queries\":[]}".getBytes(StandardCharsets.UTF_8));
    for (int i = 0; i < keys.length; i++) {
      String field = "\"" + keys[i] + "\":" + defaults[i];
      for (String config : new String[] { "{" + field + "}",
          "{" + field + ",\"queries\":[]}",
          "{\"targets\":[{\"id\":\"a\",\"config_file\":\"" + query.getName() + "\"," + field + "}]}" }) {
        try {
          ExporterSettings settings = runtimeSettings(config);
          if (settings.isMultiTargetConfig()) settings.getTargets();
          org.junit.Assert.fail("Expected removed parameter rejection: " + keys[i]);
        } catch (IllegalArgumentException expected) {
          assertTrue(expected.getMessage().contains(keys[i]));
          assertTrue(expected.getMessage().contains("remove it"));
          assertTrue(expected.getMessage().contains("fixed value: " + defaults[i]));
        }
      }
    }
  }

  private ExporterSettings runtimeSettings(String json) throws Exception {
    File file = temp.newFile();
    Files.write(file.toPath(), json.getBytes(StandardCharsets.UTF_8));
    return new ExporterSettings(AppLogger.getSingleton(false), file);
  }
}
