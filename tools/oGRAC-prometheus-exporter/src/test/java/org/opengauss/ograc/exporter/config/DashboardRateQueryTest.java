package org.opengauss.ograc.exporter.config;

import java.io.FileReader;
import java.io.Reader;
import java.util.HashMap;
import java.util.Map;

import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.junit.Test;

import static org.junit.Assert.*;

public class DashboardRateQueryTest {
  @Test
  public void counterQueriesKeepLegacyHistoryFallback() throws Exception {
    for (JSONObject panel : loadPanels().values()) {
      for (Object target : targets(panel)) {
        String expression = (String) ((JSONObject) target).get("expr");
        if (expression != null && java.util.regex.Pattern
            .compile("[A-Za-z_]+__[A-Za-z_]+_total\\{").matcher(expression).find()) {
          assertTrue("Missing historical fallback: " + panel.get("title"), expression.contains(" or "));
          if (expression.contains("_counter_total{")) {
            assertTrue("Mixed rows must not fall back while new data exists",
                expression.contains("unless on()"));
          }
        }
      }
    }
  }

  @Test
  public void drcTablesHideJobAndComparisonUsesResourceUsage() throws Exception {
    Map<Long, JSONObject> panels = loadPanels();
    for (long id : new long[] {955, 956}) {
      boolean hidden = false;
      for (Object item : (JSONArray) panels.get(id).get("transformations")) {
        JSONObject transform = (JSONObject) item;
        if ("organize".equals(transform.get("id"))) {
          JSONObject options = (JSONObject) transform.get("options");
          hidden = Boolean.TRUE.equals(((JSONObject) options.get("excludeByName")).get("job"));
        }
      }
      assertTrue("job must be hidden in " + id, hidden);
    }
    JSONObject target = (JSONObject) targets(panels.get(957L)).get(0);
    assertEquals("DRC_RES_RATIO__USED{instance=\"$instance\", DRC_RESOURCE=~\"GLOBAL_LOCK|LOCAL_LOCK|LOCK_ITEM\"}",
        target.get("expr"));
    assertEquals("{{DRC_RESOURCE}}", target.get("legendFormat"));
  }
  @Test
  public void cumulativeMetricsUseAverageRatesRatherThanCachedSampleInstantRates() throws Exception {
    Map<Long, JSONObject> panels = loadPanels();
    for (JSONObject panel : panels.values()) {
      for (Object value : targets(panel)) {
        String expression = (String) ((JSONObject) value).get("expr");
        if (expression == null) {
          continue;
        }
        assertFalse("Unexpected irate in " + panel.get("title"), expression.contains("irate("));
      }
    }
    for (long id : new long[] {68, 67, 50, 119, 120, 121, 123, 52, 204, 124, 127,
        303, 411, 412, 433, 444, 441, 442, 502, 503, 506, 510, 601, 602, 604, 701, 702, 703, 801}) {
      for (Object value : targets(panels.get(id))) {
        String expression = (String) ((JSONObject) value).get("expr");
        assertTrue("Missing rate in panel " + id, expression.contains("rate("));
        assertTrue("Missing five-minute window in panel " + id, expression.contains("[5m]"));
      }
    }
  }

  @Test
  public void snapshotGaugesRemainDirectQueries() throws Exception {
    Map<Long, JSONObject> panels = loadPanels();
    for (long id : new long[] {508, 951, 952, 953, 954}) {
      for (Object value : targets(panels.get(id))) {
        String expression = (String) ((JSONObject) value).get("expr");
        assertFalse("Gauge must not be differentiated: " + id, expression.contains("rate("));
      }
    }
    boolean foundFreePages = false;
    for (Object value : targets(panels.get(603L))) {
      String expression = (String) ((JSONObject) value).get("expr");
      if (expression.contains("undo free pages")) {
        foundFreePages = true;
        assertFalse(expression.contains("rate("));
      }
    }
    assertTrue(foundFreePages);
  }

  private static Map<Long, JSONObject> loadPanels() throws Exception {
    org.junit.Assume.assumeTrue("Database dashboard is distributed separately",
        new java.io.File("config/grafana/detail.json").isFile());
    try (Reader reader = new FileReader("config/grafana/detail.json")) {
      JSONObject dashboard = (JSONObject) new JSONParser().parse(reader);
      Map<Long, JSONObject> panels = new HashMap<>();
      collect((JSONArray) dashboard.get("panels"), panels);
      return panels;
    }
  }

  private static void collect(JSONArray items, Map<Long, JSONObject> panels) {
    for (Object item : items) {
      JSONObject panel = (JSONObject) item;
      panels.put(((Number) panel.get("id")).longValue(), panel);
      if (panel.get("panels") instanceof JSONArray) {
        collect((JSONArray) panel.get("panels"), panels);
      }
    }
  }

  private static JSONArray targets(JSONObject panel) {
    return panel.get("targets") instanceof JSONArray ? (JSONArray) panel.get("targets") : new JSONArray();
  }
}
