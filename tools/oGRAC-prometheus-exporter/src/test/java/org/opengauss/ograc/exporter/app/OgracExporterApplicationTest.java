package org.opengauss.ograc.exporter.app;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import com.github.theprez.jcmdutils.AppLogger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;

public class OgracExporterApplicationTest {
  @Rule
  public TemporaryFolder temp = new TemporaryFolder();

  @Test
  public void checkConfigValidatesWithoutConnectingToDatabase() throws Exception {
    File config = temp.newFile("config.json");
    String json = "{\"port\":9853,\"driver_class\":\"org.h2.Driver\","
        + "\"jdbc_url\":\"jdbc:h2:mem:does_not_exist;IFEXISTS=TRUE\","
        + "\"username\":\"sa\",\"password\":\"\","
        + "\"queries\":[{\"name\":\"probe\",\"sql\":\"SELECT 1\"}]}";
    Files.write(config.toPath(), json.getBytes(StandardCharsets.UTF_8));

    String previous = System.getProperty("ogracexporter.config");
    System.setProperty("ogracexporter.config", config.getAbsolutePath());
    try {
      OgracExporterApplication app = new OgracExporterApplication(AppLogger.getSingleton(false));
      assertEquals(0, app.run(new String[] { "--check-config" }));
    } finally {
      if (previous == null) {
        System.clearProperty("ogracexporter.config");
      } else {
        System.setProperty("ogracexporter.config", previous);
      }
    }
  }

  @Test
  public void checkConfigSupportsSharedQueriesAndInlineTargets() throws Exception {
    File queryConfig = temp.newFile("queries.json");
    Files.write(queryConfig.toPath(), "{\"queries\":[{\"name\":\"probe\",\"sql\":\"SELECT 1\"}]}"
        .getBytes(StandardCharsets.UTF_8));
    File config = temp.newFile("multi.json");
    String json = "{\"port\":9853,\"query_config_file\":\"queries.json\",\"targets\":["
        + "{\"id\":\"db_a\",\"driver_class\":\"org.h2.Driver\","
        + "\"jdbc_url\":\"jdbc:h2:mem:db_a\",\"username\":\"sa\",\"password\":\"\"},"
        + "{\"id\":\"db_b\",\"driver_class\":\"org.h2.Driver\","
        + "\"jdbc_url\":\"jdbc:h2:mem:db_b\",\"username\":\"sa\",\"password\":\"\"}]}";
    Files.write(config.toPath(), json.getBytes(StandardCharsets.UTF_8));

    String previous = System.getProperty("ogracexporter.config");
    System.setProperty("ogracexporter.config", config.getAbsolutePath());
    try {
      OgracExporterApplication app = new OgracExporterApplication(AppLogger.getSingleton(false));
      assertEquals(0, app.run(new String[] { "--check-config" }));
    } finally {
      if (previous == null) {
        System.clearProperty("ogracexporter.config");
      } else {
        System.setProperty("ogracexporter.config", previous);
      }
    }
  }
}
