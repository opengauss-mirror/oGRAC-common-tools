package org.opengauss.ograc.exporter.metrics;

import com.github.theprez.jcmdutils.AppLogger;
import io.prometheus.client.CollectorRegistry;
import org.json.simple.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;
import static org.opengauss.ograc.exporter.metrics.SqlCollectionTestSupport.array;

public class QueryConfigurationLoggingTest {
  @Test @SuppressWarnings("unchecked")
  public void noNumericColumnsDoNotExposeSqlTextInDefaultWarnings() throws Exception {
    for (boolean labelled : new boolean[]{false, true}) {
      JSONObject query = SqlCollectionTestSupport.query("AUDIT", "SELECT 'PRIVATE_SQL_LITERAL' AS TXT");
      if (labelled) query.put("label_columns", array("TXT"));
      CapturingLogger logger = new CapturingLogger();
      SqlCollectionTestSupport.collect(query, logger);
      String output = logger.errors.toString();
      assertTrue(output, output.contains("No value metrics target=single query=AUDIT reason=no_value_columns"));
      assertFalse(output, output.contains("PRIVATE_SQL_LITERAL"));
      assertFalse(output, output.contains("SELECT"));
    }
  }
  @Test public void diagnosticsAreSingleLineAndDoNotExposeArbitraryDatabaseErrors() throws Exception {
    String errors = run("SELECT 42 AS READS", "BAD\nFIELD");
    assertTrue(errors, errors.contains("Invalid query configuration target=single query=AUDIT detail="));
    assertTrue(errors, errors.contains("value_columns"));
    assertTrue(errors, errors.contains("BAD FIELD"));
    assertFalse(errors.contains("BAD\nFIELD"));
    String databaseErrors = run("SELECT 'DO_NOT_LOG_DB_TEXT' FROM DOES_NOT_EXIST", "READS");
    assertTrue(databaseErrors.contains("Collection failed"));
    assertFalse(databaseErrors.contains("DO_NOT_LOG_DB_TEXT"));
    assertFalse(databaseErrors.contains("Invalid query configuration"));
  }

  @SuppressWarnings("unchecked")
  private static String run(String sql, String value) throws Exception {
    JSONObject query = SqlCollectionTestSupport.query("AUDIT", sql);
    query.put("value_columns", array(value));
    CapturingLogger logger = new CapturingLogger();
    CollectorRegistry registry = SqlCollectionTestSupport.collect(query, logger);
    assertEquals(0, registry.getSampleValue("ograc_query_success", new String[]{"query"}, new String[]{"AUDIT"}), 0);
    return logger.errors.toString();
  }
  private static final class CapturingLogger extends AppLogger {
    final StringBuilder errors = new StringBuilder();
    private final OutputHandler handler = new OutputHandler() {
      public void printf(String format, Object... args) { errors.append(String.format(format, args)); }
      public void println(String line) { errors.append(line).append('\n'); }
    };
    protected OutputHandler getErr() { return handler; }
    protected OutputHandler getOut() { return handler; }
    public boolean isVerbose() { return false; }
  }
}
