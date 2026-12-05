package org.opengauss.ograc.exporter.config;

import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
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
        303, 411, 412, 433, 502, 503, 506, 510, 601, 602, 604, 701, 702, 703, 801}) {
      for (Object value : targets(panels.get(id))) {
        String expression = (String) ((JSONObject) value).get("expr");
        assertTrue("Missing rate in panel " + id, expression.contains("rate("));
        assertTrue("Missing five-minute window in panel " + id, expression.contains("[5m]"));
      }
    }
  }

  @Test
  public void bufferWaitRatePanelDescribesCountRatherThanDuration() throws Exception {
    JSONObject panel = loadPanels().get(502L);
    assertEquals("Buffer Wait \u7b49\u5f85\u6b21\u6570\u901f\u7387", panel.get("title"));
    assertEquals("ops", ((JSONObject) ((JSONObject) panel.get("fieldConfig")).get("defaults")).get("unit"));
    String expression = (String) ((JSONObject) targets(panel).get(0)).get("expr");
    assertTrue(expression.contains("rate(WAIT_STATS__COUNT_total"));
    assertFalse(expression.contains("WAIT_STATS__TIME"));
  }

  @Test
  public void checkpointWaitsAreGlobalAndLatchSleepsAreCounts() throws Exception {
    Map<Long, JSONObject> panels = loadPanels();
    String waits = (String) ((JSONObject) targets(panels.get(803L)).get(0)).get("expr");
    assertFalse(waits.contains("CKPT_GLOBAL_STATS"));
    assertTrue(waits.contains("max without (TYPE)"));
    assertFalse(waits.contains("sum("));
    String rate = (String) ((JSONObject) targets(panels.get(805L)).get(2)).get("expr");
    assertFalse(rate.contains("CKPT_GLOBAL_STATS"));
    assertTrue(rate.contains("max without (TYPE)"));
    JSONObject sleeps = (JSONObject) targets(panels.get(503L)).get(3);
    assertTrue(sleeps.get("expr").toString().contains("LATCH_STATS__SLEEPS_total"));
    assertEquals("{{NAME}} sleeps/s", sleeps.get("legendFormat"));
    assertEquals("ops", ((JSONObject) ((JSONObject) panels.get(503L).get("fieldConfig"))
        .get("defaults")).get("unit"));
  }

  @Test
  public void dssReadClearValuesAreNotTreatedAsCumulativeCounters() throws Exception {
    Map<Long, JSONObject> panels = loadPanels();
    for (long id : new long[] {441, 442, 443, 444}) {
      for (Object value : targets(panels.get(id))) {
        String expression = (String) ((JSONObject) value).get("expr");
        assertTrue(expression.contains("DSS_TIME_STATS__"));
        assertFalse(expression.contains("rate("));
        assertFalse(expression.contains("_total"));
        if (id == 443 || id == 444) assertTrue(expression.contains(" > 0"));
      }
    }
    assertEquals(1, targets(panels.get(956L)).size());
    assertTrue(((JSONObject) targets(panels.get(956L)).get(0)).get("expr").toString()
        .contains("DRC_LOCAL_LOCK_INFO__COUNT"));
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
    try (Reader reader = Files.newBufferedReader(Paths.get("config/grafana/detail.json"), StandardCharsets.UTF_8)) {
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
