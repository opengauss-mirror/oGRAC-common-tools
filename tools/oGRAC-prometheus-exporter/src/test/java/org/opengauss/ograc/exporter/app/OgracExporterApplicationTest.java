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
  public void checkConfigRejectsInvalidQueryIntervalsWithoutConnecting() throws Exception {
    String previous = System.getProperty("ogracexporter.config");
    try {
      for (String interval : new String[] {"1", "86400", "0", "-1", "1.5", "\"60\"", "null", "86401"}) {
        File entry = temp.newFile();
        String json = "{\"driver_class\":\"org.h2.Driver\","
            + "\"jdbc_url\":\"jdbc:h2:mem:interval_check;IFEXISTS=TRUE\","
            + "\"username\":\"sa\",\"password\":\"\",\"queries\":[{\"name\":\"BAD_INT\","
            + "\"sql\":\"SELECT 1\",\"interval\":" + interval + "}]}";
        Files.write(entry.toPath(), json.getBytes(StandardCharsets.UTF_8));
        System.setProperty("ogracexporter.config", entry.getAbsolutePath());
        int expected = interval.equals("1") || interval.equals("86400") ? 0 : 1;
        assertEquals(interval, expected, new OgracExporterApplication(AppLogger.getSingleton(false))
            .run(new String[] {"--check-config"}));
      }
    } finally {
      if (previous == null) System.clearProperty("ogracexporter.config");
      else System.setProperty("ogracexporter.config", previous);
    }
  }

  @Test
  public void checkConfigRejectsInvalidPortWithoutFallingBack() throws Exception {
    File config = temp.newFile("invalid-port.json");
    String previousConfig = System.getProperty("ogracexporter.config");
    String previousPort = System.getProperty("ogracexporter.port");
    String validFields = ",\"driver_class\":\"org.h2.Driver\","
        + "\"jdbc_url\":\"jdbc:h2:mem:port_check;IFEXISTS=TRUE\","
        + "\"username\":\"sa\",\"password\":\"\","
        + "\"queries\":[{\"name\":\"probe\",\"sql\":\"SELECT 1\"}]}";
    System.setProperty("ogracexporter.config", config.getAbsolutePath());
    try {
      System.clearProperty("ogracexporter.port");
      Files.write(config.toPath(), ("{\"port\":9853" + validFields).getBytes(StandardCharsets.UTF_8));
      assertEquals("All non-port settings must be valid", 0,
          new OgracExporterApplication(AppLogger.getSingleton(false)).run(new String[] { "--check-config" }));
      for (String value : new String[] { "0", "65536", "9853.5", "\"8080\"", "null" }) {
        System.clearProperty("ogracexporter.port");
        Files.write(config.toPath(), ("{\"port\":" + value + validFields).getBytes(StandardCharsets.UTF_8));
        assertEquals(1, new OgracExporterApplication(AppLogger.getSingleton(false))
            .run(new String[] { "--check-config" }));
      }
      Files.write(config.toPath(), ("{\"port\":9853" + validFields).getBytes(StandardCharsets.UTF_8));
      System.setProperty("ogracexporter.port", "65536");
      assertEquals(1, new OgracExporterApplication(AppLogger.getSingleton(false))
          .run(new String[] { "--check-config" }));
      System.setProperty("ogracexporter.port", "8080");
      assertEquals("A valid override must pass with the same configuration", 0,
          new OgracExporterApplication(AppLogger.getSingleton(false)).run(new String[] { "--check-config" }));
    } finally {
      if (previousConfig == null) System.clearProperty("ogracexporter.config");
      else System.setProperty("ogracexporter.config", previousConfig);
      if (previousPort == null) System.clearProperty("ogracexporter.port");
      else System.setProperty("ogracexporter.port", previousPort);
    }
  }

  @Test
  public void checkConfigRejectsInvalidEntryRuntimeParameters() throws Exception {
    File queries = temp.newFile("runtime-queries.json");
    Files.write(queries.toPath(), "{\"queries\":[{\"sql\":\"SELECT 1\"}]}".getBytes(StandardCharsets.UTF_8));
    for (String key : new String[] { "collection_parallelism", "collection_queue_capacity",
        "refresh_wait_seconds", "connect_timeout_seconds", "socket_timeout_seconds" }) {
      for (String value : new String[] { "0", "-1", "86401", "1.5", "\"4\"", "true", "null", "[]", "{}" }) {
        File entry = temp.newFile();
        String json = "{\"" + key + "\":" + value
            + ",\"query_config_file\":\"runtime-queries.json\",\"targets\":[{\"id\":\"db\","
            + "\"driver_class\":\"org.h2.Driver\",\"jdbc_url\":\"jdbc:h2:mem:runtime\","
            + "\"username\":\"sa\",\"password\":\"\"}]}";
        Files.write(entry.toPath(), json.getBytes(StandardCharsets.UTF_8));
        String previous = System.getProperty("ogracexporter.config");
        System.setProperty("ogracexporter.config", entry.getAbsolutePath());
        try {
          assertEquals(key + "=" + value, 1,
              new OgracExporterApplication(AppLogger.getSingleton(false)).run(new String[] { "--check-config" }));
        } finally {
          if (previous == null) System.clearProperty("ogracexporter.config");
          else System.setProperty("ogracexporter.config", previous);
        }
      }
    }
  }

  @Test
  public void reloadRejectsRuntimeChangesAndKeepsOriginalConfiguration() throws Exception {
    File entry = temp.newFile("reload-runtime.json");
    Files.write(entry.toPath(), "{\"targets\":[]}".getBytes(StandardCharsets.UTF_8));
    OgracExporterApplication app = new OgracExporterApplication(AppLogger.getSingleton(false));
    org.opengauss.ograc.exporter.config.ExporterSettings settings =
        new org.opengauss.ograc.exporter.config.ExporterSettings(AppLogger.getSingleton(false), entry);
    Class<?> runtime = Class.forName(OgracExporterApplication.class.getName() + "$RuntimeConfiguration");
    java.lang.reflect.Constructor<?> constructor = runtime.getDeclaredConstructor(
        OgracExporterApplication.class, File.class, int.class, boolean.class,
        java.util.Map.class, java.util.Map.class);
    constructor.setAccessible(true);
    Object instance = constructor.newInstance(app, entry, 9853, true,
        java.util.Collections.emptyMap(), settings.getRuntimeParameters());
    java.lang.reflect.Method reload = runtime.getDeclaredMethod("readTargetSpecs");
    reload.setAccessible(true);
    for (String key : settings.getRuntimeParameters().keySet()) {
      int changedValue = Integer.parseInt(settings.getRuntimeParameters().get(key)) + 1;
      Files.write(entry.toPath(), ("{\"" + key + "\":" + changedValue + ",\"targets\":[]}")
          .getBytes(StandardCharsets.UTF_8));
      try {
        reload.invoke(instance);
        org.junit.Assert.fail("Expected restart requirement: " + key);
      } catch (java.lang.reflect.InvocationTargetException expected) {
        org.junit.Assert.assertTrue(expected.getCause().getMessage().contains("requires restart"));
      }
    }
  }

  @Test
  public void generatedStandaloneTemplateStillIncludesConnectionFields() throws Exception {
    File destination = temp.newFile("standalone-template.json");
    java.lang.reflect.Method write = OgracExporterApplication.class.getDeclaredMethod("writeTemplate", File.class);
    write.setAccessible(true);
    write.invoke(new OgracExporterApplication(AppLogger.getSingleton(false)), destination);
    org.opengauss.ograc.exporter.config.ExporterSettings settings =
        new org.opengauss.ograc.exporter.config.ExporterSettings(AppLogger.getSingleton(false), destination);
    org.junit.Assert.assertTrue(settings.getDriverUrl().startsWith("jdbc:"));
    org.junit.Assert.assertFalse(settings.getQueryDefinitions().isEmpty());
    assertEquals("YOUR_DB_USER", settings.getUsername());
    assertEquals("CHANGE_ME", settings.getPassword());
    org.json.simple.JSONObject generated = (org.json.simple.JSONObject) new org.json.simple.parser.JSONParser()
        .parse(new String(Files.readAllBytes(destination.toPath()), StandardCharsets.UTF_8));
    assertEquals((long) org.opengauss.ograc.exporter.config.ExporterSettings.DEFAULT_PORT, generated.get("port"));
    assertEquals(org.opengauss.ograc.exporter.config.ExporterSettings.DEFAULT_DRIVER_CLASS,
        generated.get("driver_class"));
  }

  @Test
  public void malformedTemplateDoesNotCreateOrTruncateDestination() throws Exception {
    OgracExporterApplication app = new OgracExporterApplication(AppLogger.getSingleton(false));
    File absent = new File(temp.getRoot(), "not-created.json");
    File existing = temp.newFile("preserved.json");
    byte[] original = "original configuration".getBytes(StandardCharsets.UTF_8);
    Files.write(existing.toPath(), original);
    for (String malformed : new String[] { "{", "[]", "null" }) {
      for (File destination : new File[] { absent, existing }) {
        try {
          app.writeTemplate(destination, new java.io.ByteArrayInputStream(malformed.getBytes(StandardCharsets.UTF_8)));
          org.junit.Assert.fail("Expected invalid template");
        } catch (java.io.IOException expected) {
          org.junit.Assert.assertFalse(absent.exists());
          org.junit.Assert.assertArrayEquals(original, Files.readAllBytes(existing.toPath()));
        }
      }
    }
    assertEquals(1, temp.getRoot().list().length);
  }

  @Test
  public void generatedTemplatePreservesJsonValuesAndFormatsNestedObjectsInOrder() throws Exception {
    String query = "{\"queries\":[{\"name\":\"示例\",\"sql\":\"SELECT \\\"x\\\"\\nFROM t\","
        + "\"labels\":{\"z\":\"最后\",\"a\":\"最先\"},\"enabled\":true}]}";
    File destination = new File(temp.getRoot(), "formatted.json");
    new OgracExporterApplication(AppLogger.getSingleton(false)).writeTemplate(destination,
        new java.io.ByteArrayInputStream(query.getBytes(StandardCharsets.UTF_8)));
    String output = new String(Files.readAllBytes(destination.toPath()), StandardCharsets.UTF_8);
    org.json.simple.parser.JSONParser parser = new org.json.simple.parser.JSONParser();
    org.json.simple.JSONObject parsed = (org.json.simple.JSONObject) parser.parse(output);
    assertEquals(((org.json.simple.JSONObject) parser.parse(query)).get("queries"), parsed.get("queries"));
    org.junit.Assert.assertTrue(output.startsWith("{\n  \"port\": "));
    org.junit.Assert.assertTrue(output.contains("\n      \"name\": "));
    org.junit.Assert.assertTrue(output.indexOf("\"z\":") < output.indexOf("\"a\":"));
    assertEquals(1, temp.getRoot().list().length);
  }

  @Test
  public void failedTemplateReplacementCleansUpTemporaryFile() throws Exception {
    File directory = temp.newFolder("not-a-file");
    File marker = new File(directory, "keep.txt");
    Files.write(marker.toPath(), new byte[] { 1 });
    try {
      new OgracExporterApplication(AppLogger.getSingleton(false)).writeTemplate(directory,
          new java.io.ByteArrayInputStream("{\"queries\":[]}".getBytes(StandardCharsets.UTF_8)));
      org.junit.Assert.fail("Expected replacement failure");
    } catch (java.io.IOException expected) {
      org.junit.Assert.assertTrue(marker.isFile());
      assertEquals(1, temp.getRoot().list().length);
    }
  }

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
