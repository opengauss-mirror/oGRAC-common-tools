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
}
