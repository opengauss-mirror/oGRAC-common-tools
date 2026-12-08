package org.opengauss.ograc.exporter.metrics;

import com.github.theprez.jcmdutils.AppLogger;
import io.prometheus.client.CollectorRegistry;
import java.util.Arrays;
import java.util.Collections;
import org.json.simple.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class SqlStatementsTest {
  @Test public void separatorsInsideQuotesAndCommentsArePreserved() {
    for (String first : new String[]{"SELECT '; ' AS V", "SELECT 'a''; b' AS V",
        "SELECT 1 AS \"a; b\"", "SELECT 1 AS `a; b`",
        "SELECT 1 -- ignored; delimiter\n", "SELECT /* outer /* inner; */ ; */ 1"}) {
      assertEquals(Arrays.asList(first, "SELECT 2"), SqlStatements.split(first + "; SELECT 2"));
    }
    assertEquals(Collections.singletonList("SELECT 1"), SqlStatements.split("SELECT 1; -- trailing; comment"));
    assertEquals(Collections.singletonList("SELECT 1;SELECT 2"), SqlStatements.split("SELECT 1;SELECT 2"));
    assertEquals(Collections.singletonList("/* comment */"), SqlStatements.split("/* comment */"));
  }

  @Test @SuppressWarnings("unchecked")
  public void literalSeparatorAndRealPreQueryCollectNormally() throws Exception {
    JSONObject query = SqlCollectionTestSupport.query("QUOTED", "SELECT 1; SELECT '; ' AS NAME,42 AS V");
    query.put("value_columns", SqlCollectionTestSupport.array("V"));
    CollectorRegistry registry = SqlCollectionTestSupport.collect(query, AppLogger.getSingleton(false));
    assertEquals(42, registry.getSampleValue("QUOTED__V", new String[]{"NAME"}, new String[]{";"}), 0);
    assertEquals(1, registry.getSampleValue("ograc_query_success", new String[]{"query"}, new String[]{"QUOTED"}), 0);
  }
}
