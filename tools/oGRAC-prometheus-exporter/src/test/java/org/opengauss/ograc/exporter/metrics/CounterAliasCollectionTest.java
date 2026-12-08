package org.opengauss.ograc.exporter.metrics;

import com.github.theprez.jcmdutils.AppLogger;
import io.prometheus.client.CollectorRegistry;
import org.junit.Test;
import org.json.simple.JSONObject;
import static org.junit.Assert.*;
import static org.opengauss.ograc.exporter.metrics.SqlCollectionTestSupport.array;

public class CounterAliasCollectionTest {
  @SuppressWarnings("unchecked")
  @Test public void unnamedQueriesWithBlankPrefixesKeepCounterTypeAndValidation() throws Exception {
    for (String prefix : new String[]{null, "", " \t "}) {
      for (boolean rows : new boolean[]{false, true}) {
        for (int value : new int[]{42, -1}) {
          JSONObject query = SqlCollectionTestSupport.query("", "SELECT 'commits' AS NAME, " + value + " AS V");
          query.remove("name");
          if (prefix == null) query.remove("prefix");
          else query.put("prefix", prefix);
          query.put("value_columns", array("V"));
          if (rows) {
            JSONObject selectors = new JSONObject(); selectors.put("V", array("commits"));
            query.put("counter_rows", selectors);
          } else query.put("counter_columns", array("V"));
          CollectorRegistry registry = SqlCollectionTestSupport.collect(query, AppLogger.getSingleton(false));
          Double sample = registry.getSampleValue(rows ? "V_counter_total" : "V_total",
              new String[]{"NAME"}, new String[]{"commits"});
          assertEquals(value < 0 ? null : Double.valueOf(value), sample);
          assertEquals(Double.valueOf(value < 0 ? 0 : 1), registry.getSampleValue("ograc_query_success",
              new String[]{"query"}, new String[]{"query_1"}));
          if (!rows || value < 0) assertNull(registry.getSampleValue("V",
              new String[]{"NAME"}, new String[]{"commits"}));
        }
      }
    }
  }

  @Test public void originalAndAliasNamesResolveWholeColumnAndRowCounters() throws Exception {
    for (String value : new String[]{"RAW_COUNT", "ALIAS_COUNT"}) {
      for (String counter : new String[]{"RAW_COUNT", "ALIAS_COUNT"}) {
        for (boolean rows : new boolean[]{false, true}) {
          CollectorRegistry registry = collect(value, rows ? null : counter, rows ? counter : null);
          String metric = "PROBE__ALIAS_COUNT" + (rows ? "_counter_total" : "_total");
          assertEquals(42, registry.getSampleValue(metric,
              new String[]{"NAME", "OTHER"}, new String[]{"commits", "7"}), 0);
          if (rows) {
            assertNull(registry.getSampleValue(metric,
                new String[]{"NAME", "OTHER"}, new String[]{"sessions", "8"}));
            assertEquals(3, registry.getSampleValue("PROBE__ALIAS_COUNT",
                new String[]{"NAME", "OTHER"}, new String[]{"sessions", "8"}), 0);
          } else assertNull(registry.getSampleValue("PROBE__ALIAS_COUNT"));
          assertEquals(1, health(registry), 0);
        }
      }
    }
  }

  @Test @SuppressWarnings("unchecked")
  public void invalidNamesAndCountersOutsideSelectedValuesFailCollection() throws Exception {
    for (String bad : new String[]{"MISSING", "OTHER"}) {
      for (boolean rows : new boolean[]{false, true}) {
        CollectorRegistry registry = collect("RAW_COUNT", rows ? null : bad, rows ? bad : null);
        assertEquals(0, health(registry), 0);
        assertNull(registry.getSampleValue("PROBE__ALIAS_COUNT_total"));
      }
    }
    assertEquals(0, health(collect("ALIASCOUNT", "RAW_COUNT", null)), 0);
    JSONObject query = SqlCollectionTestSupport.query("PROBE", "SELECT 42 AS \"_total\"");
    query.remove("prefix");
    query.put("value_columns", array("_total")); query.put("counter_columns", array("_total"));
    CollectorRegistry registry = SqlCollectionTestSupport.collect(query, AppLogger.getSingleton(false));
    assertEquals(0, health(registry), 0);
    assertNull(registry.getSampleValue("_total"));
  }

  @Test public void aliasesCannotHideOverlapBetweenWholeColumnAndRowCounters() throws Exception {
    assertEquals(0, health(collect("RAW_COUNT", "RAW_COUNT", "ALIAS_COUNT")), 0);
  }

  @SuppressWarnings("unchecked")
  @Test public void mixedCountersRequireAnActualSqlNameLabel() throws Exception {
    Object[][] cases = {{"SELECT 42 AS READS", false, false},
        {"SELECT 7 AS NAME, 42 AS READS", true, false},
        {"SELECT 42 AS READS", false, true},
        {"SELECT 'commits' AS NAME, 42 AS READS", false, true}};
    for (Object[] input : cases) {
      JSONObject query = SqlCollectionTestSupport.query("PROBE", (String) input[0]);
      query.put("value_columns", (Boolean) input[1] ? array("READS", "NAME") : array("READS"));
      query.put("label_columns", array("NAME"));
      if ((Boolean) input[2]) {
        JSONObject labels = new JSONObject(); labels.put("NAME", "commits"); query.put("labels", labels);
      }
      JSONObject selectors = new JSONObject(); selectors.put("READS", array("commits"));
      query.put("counter_rows", selectors);
      CollectorRegistry registry = SqlCollectionTestSupport.collect(query, AppLogger.getSingleton(false));
      assertEquals(0, health(registry), 0);
      assertFalse(java.util.Collections.list(registry.metricFamilySamples()).stream()
          .anyMatch(f -> f.name.startsWith("PROBE__")));
    }
  }

  private static Double health(CollectorRegistry registry) {
    return registry.getSampleValue("ograc_query_success", new String[]{"query"}, new String[]{"PROBE"});
  }

  @SuppressWarnings("unchecked")
  private static CollectorRegistry collect(String value, String counter, String rows) throws Exception {
    JSONObject query = SqlCollectionTestSupport.query("PROBE", "SELECT NAME, RAW_COUNT AS ALIAS_COUNT, OTHER FROM STATS");
    query.put("label_columns", array("NAME")); query.put("value_columns", array(value));
    if (counter != null) query.put("counter_columns", array(counter));
    if (rows != null) {
      JSONObject selectors = new JSONObject(); selectors.put(rows, array("commits")); query.put("counter_rows", selectors);
    }
    return SqlCollectionTestSupport.collect(query, AppLogger.getSingleton(false),
        "CREATE TABLE STATS(NAME VARCHAR, RAW_COUNT BIGINT, OTHER INT)",
        "INSERT INTO STATS VALUES ('commits',42,7),('sessions',3,8)");
  }
}
