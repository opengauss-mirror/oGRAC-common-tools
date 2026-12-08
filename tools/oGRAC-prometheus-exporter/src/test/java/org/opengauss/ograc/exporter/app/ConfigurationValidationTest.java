package org.opengauss.ograc.exporter.app;

import com.github.theprez.jcmdutils.AppLogger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;
import org.junit.Assume;
import static org.junit.Assert.*;

public class ConfigurationValidationTest {
  private static final String CONNECTION = "\"driver_class\":\"org.h2.Driver\","
      + "\"jdbc_url\":\"jdbc:h2:mem:config_validation;IFEXISTS=TRUE\",";
  private static final String CREDENTIALS = "\"username\":\"sa\",\"password\":\"\",";

  @Test public void checksCredentialPresenceTypeAndUsernameContent() throws Exception {
    Assume.assumeTrue(System.getenv("OGRAC_USER") == null && System.getenv("OGRAC_PASSWORD") == null);
    String queries = "\"queries\":[{\"sql\":\"SELECT 1\"}]}";
    assertEquals(0, check("{" + CONNECTION + CREDENTIALS + queries));
    for (String invalid : new String[]{null, "null", "12", "true", "[]", "{}", "\"\"", "\"   \""}) {
      String field = invalid == null ? "" : "\"username\":" + invalid + ",";
      assertEquals("username=" + invalid, 1,
          check("{" + CONNECTION + field + "\"password\":\"\"," + queries));
    }
    for (String invalid : new String[]{null, "null", "12", "true", "[]", "{}"}) {
      String field = invalid == null ? "" : "\"password\":" + invalid + ",";
      assertEquals("password type=" + invalid, 1,
          check("{" + CONNECTION + "\"username\":\"sa\"," + field + queries));
    }
  }

  @Test public void validatesQueryStructureAndEnabledSqlWithoutConnecting() throws Exception {
    String base = "{" + CONNECTION + CREDENTIALS;
    assertEquals(1, check("{" + CONNECTION + "\"username\":\"sa\",\"password\":\"\"}"));
    for (String invalid : new String[]{"null", "{}", "3", "\"bad\"", "[null]", "[1]", "[[]]"})
      assertEquals(invalid, 1, check(base + "\"queries\":" + invalid + "}"));
    for (String sql : new String[]{null, "null", "12", "false", "[]", "{}", "\"\"", "\"   \""}) {
      String field = sql == null ? "" : ",\"sql\":" + sql;
      assertEquals("sql=" + sql, 1,
          check(base + "\"queries\":[{\"name\":\"bad\"" + field + "}]}"));
    }
    assertEquals(0, check(base + "\"queries\":[]}"));
    assertEquals(0, check(base + "\"queries\":[{\"enabled\":false}]}"));
    assertEquals(0, check(base + "\"queries\":[{\"enabled\":false},{\"sql\":\"SELECT 1\"}]}"));
    assertEquals(1, check(base + "\"queries\":[{\"sql\":\"SELECT 1\"},{}]}"));
  }

  public abstract static class AbstractDriver extends org.h2.Driver {}
  public static class NoDefaultConstructorDriver extends org.h2.Driver {
    public NoDefaultConstructorDriver(String ignored) {}
  }

  @Test public void rejectsLoadableClassesThatCannotBeUsedAsJdbcDrivers() throws Exception {
    for (String name : new String[]{"java.lang.String", "java.sql.Driver",
        AbstractDriver.class.getName(), NoDefaultConstructorDriver.class.getName()}) {
      assertEquals(name, 1, check("{\"driver_class\":\"" + name + "\","
          + "\"jdbc_url\":\"jdbc:h2:mem:unused\"," + CREDENTIALS + "\"queries\":[]}"));
    }
    assertEquals(0, check("{" + CONNECTION + CREDENTIALS + "\"queries\":[]}"));
  }

  @Test public void multiTargetValidatesSharedQueriesAndTargetUsername() throws Exception {
    Path queries = Files.createTempFile("shared-validation", ".json");
    try {
      Files.write(queries, "{\"queries\":[{}]}".getBytes(StandardCharsets.UTF_8));
      String prefix = "{\"query_config_file\":\"" + queries.toString().replace("\\", "\\\\")
          + "\",\"targets\":[{\"id\":\"validation_probe_984751\"," + CONNECTION;
      assertEquals(1, check(prefix + "\"username\":\"sa\",\"password\":\"\"}]}"));
      Files.write(queries, "{\"queries\":[]}".getBytes(StandardCharsets.UTF_8));
      assertEquals(1, check(prefix + "\"username\":\"   \",\"password\":\"\"}]}"));
      assertEquals(0, check(prefix + "\"username\":\"sa\",\"password\":\"\"}]}"));
    } finally { Files.deleteIfExists(queries); }
  }

  private static int check(String json) throws Exception {
    Path entry = Files.createTempFile("config-validation", ".json");
    String previous = System.getProperty("ogracexporter.config");
    try {
      Files.write(entry, json.getBytes(StandardCharsets.UTF_8));
      System.setProperty("ogracexporter.config", entry.toString());
      return new OgracExporterApplication(AppLogger.getSingleton(false)).run(new String[]{"--check-config"});
    } finally {
      if (previous == null) System.clearProperty("ogracexporter.config");
      else System.setProperty("ogracexporter.config", previous);
      Files.deleteIfExists(entry);
    }
  }
}
