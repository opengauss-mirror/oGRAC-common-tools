package org.opengauss.ograc.exporter.config;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import com.github.theprez.jcmdutils.AppLogger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.opengauss.ograc.exporter.app.OgracExporterApplication;

import static org.junit.Assert.*;

public class ConfigurationEncodingTest {
  @Rule
  public TemporaryFolder temp = new TemporaryFolder();

  private static final String CONNECTION = "\"driver_class\":\"org.h2.Driver\","
      + "\"jdbc_url\":\"jdbc:h2:mem:encoding;IFEXISTS=TRUE\","
      + "\"username\":\"sa\",\"password\":\"中文密码\"";
  private static final String QUERIES = "\"queries\":[{\"sql\":\"SELECT 1\"}]";

  @Test
  public void utf8PreservesUnicodeWithAndWithoutLeadingBom() throws Exception {
    for (String bom : new String[] { "", "\uFEFF" }) {
      File file = temp.newFile();
      Files.write(file.toPath(), (bom + "{" + CONNECTION + "," + QUERIES + "}")
          .getBytes(StandardCharsets.UTF_8));
      ExporterSettings settings = new ExporterSettings(AppLogger.getSingleton(false), file);
      assertEquals("中文密码", settings.getPassword());
      assertEquals(1, settings.getQueryDefinitions().size());
      assertEquals(0, check(file));
    }
  }

  @Test
  public void checkConfigAcceptsBomInEntrySharedAndTargetQueryFiles() throws Exception {
    File queries = temp.newFile("queries.json");
    File entry = temp.newFile("entry.json");
    for (String entryBom : new String[] { "", "\uFEFF" }) {
      for (String queryBom : new String[] { "", "\uFEFF" }) {
        Files.write(queries.toPath(), (queryBom + "{" + QUERIES + "}").getBytes(StandardCharsets.UTF_8));
        for (String querySource : new String[] {
            "\"query_config_file\":\"queries.json\",\"targets\":[{\"id\":\"db\"," + CONNECTION + "}]",
            "\"targets\":[{\"id\":\"db\",\"config_file\":\"queries.json\"," + CONNECTION + "}]" }) {
          Files.write(entry.toPath(), (entryBom + "{" + querySource + "}").getBytes(StandardCharsets.UTF_8));
          assertEquals(0, check(entry));
        }
      }
    }
  }

  @Test
  public void rejectsInvalidUtf8WithoutSilentlyReplacingPasswordCharacters() throws Exception {
    String json = "{" + CONNECTION + "," + QUERIES + "}";
    for (String encoding : new String[] { "GB18030", "UTF-16LE", "UTF-16BE" }) {
      File file = temp.newFile();
      Files.write(file.toPath(), json.getBytes(Charset.forName(encoding)));
      try {
        new ExporterSettings(AppLogger.getSingleton(false), file);
        fail("Expected rejection of " + encoding);
      } catch (IOException expected) {
        assertTrue(expected.getMessage().contains("Invalid UTF-8"));
        assertTrue(expected.getMessage().contains(file.getAbsolutePath()));
        assertFalse(expected.getMessage().contains("中文密码"));
      }
      assertEquals(1, check(file));
    }
  }

  private int check(File file) throws Exception {
    String previous = System.getProperty("ogracexporter.config");
    System.setProperty("ogracexporter.config", file.getAbsolutePath());
    try {
      return new OgracExporterApplication(AppLogger.getSingleton(false)).run(new String[] { "--check-config" });
    } finally {
      if (previous == null) System.clearProperty("ogracexporter.config");
      else System.setProperty("ogracexporter.config", previous);
    }
  }
}
