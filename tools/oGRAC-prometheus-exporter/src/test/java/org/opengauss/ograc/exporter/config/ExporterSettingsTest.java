package org.opengauss.ograc.exporter.config;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import com.github.theprez.jcmdutils.AppLogger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;

public class ExporterSettingsTest {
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

  private List<ExporterSettings.QueryDefinition> parse(String json) throws Exception {
    File config = temp.newFile();
    Files.write(config.toPath(), json.getBytes(StandardCharsets.UTF_8));
    return new ExporterSettings(AppLogger.getSingleton(false), config).getQueryDefinitions();
  }
}
