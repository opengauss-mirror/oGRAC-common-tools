package org.opengauss.ograc.exporter.metrics;

import java.io.IOException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import com.github.theprez.jcmdutils.AppLogger;
import io.prometheus.client.CollectorRegistry;
import io.prometheus.client.Gauge;
import org.opengauss.ograc.exporter.db.JdbcConnectionProvider;
import org.opengauss.ograc.exporter.db.QueryDeadline;

public final class ExporterHealth {
  private final Gauge databaseUp;
  private final Gauge querySuccess;
  private final Gauge lastSuccess;
  private final Gauge duration;
  private volatile long lastProbeFailureLogMillis;

  public ExporterHealth(CollectorRegistry registry) {
    databaseUp = gauge(registry, "ograc_db_up", "Whether the latest oGRAC connectivity probe succeeded.");
    querySuccess = queryGauge(registry, "ograc_query_success", "Whether the latest collection attempt succeeded.");
    lastSuccess = queryGauge(registry, "ograc_query_last_success_timestamp_seconds",
        "Unix timestamp of the last successful collection, or zero before the first success.");
    duration = queryGauge(registry, "ograc_query_duration_seconds",
        "Elapsed time of the latest completed collection attempt in seconds.");
  }

  public Query registerQuery(String name) {
    return new Query(querySuccess.labels(name), lastSuccess.labels(name), duration.labels(name));
  }

  public void probeDatabase(JdbcConnectionProvider provider, AppLogger logger) {
    probeDatabase(provider, logger, "single");
  }

  public void probeDatabase(JdbcConnectionProvider provider, AppLogger logger, String targetId) {
    try {
      Connection connection = provider.getConnection();
      boolean up;
      try (QueryDeadline deadline = new QueryDeadline(connection, 5);
          Statement statement = connection.createStatement()) {
        deadline.applyTo(statement);
        try (ResultSet result = statement.executeQuery("SELECT 1 FROM SYS.SYS_DUMMY")) {
          up = result.next() && result.getInt(1) == 1;
        }
      }
      databaseUp.set(up ? 1 : 0);
    } catch (SQLException | IOException | RuntimeException e) {
      databaseUp.set(0);
      provider.discardConnection();
      long now = System.currentTimeMillis();
      if (now - lastProbeFailureLogMillis >= 60_000) {
        logger.printfln_err("Database probe failed target=%s error_type=%s sql_state=%s",
            logValue(targetId), e.getClass().getSimpleName(), sqlState(e));
        lastProbeFailureLogMillis = now;
      }
    }
  }

  private static Gauge gauge(CollectorRegistry registry, String name, String help) {
    return Gauge.build().name(name).help(help).register(registry);
  }

  private static Gauge queryGauge(CollectorRegistry registry, String name, String help) {
    return Gauge.build().name(name).help(help).labelNames("query").register(registry);
  }

  private static String sqlState(Throwable error) {
    for (Throwable current = error; current != null && current.getCause() != current; current = current.getCause()) {
      if (current instanceof SQLException) {
        String state = ((SQLException) current).getSQLState();
        return state == null ? "none" : logValue(state);
      }
    }
    return "none";
  }

  private static String logValue(String value) {
    if (value == null || value.isEmpty()) {
      return "unknown";
    }
    return value.replace('\r', ' ').replace('\n', ' ').replace(' ', '_');
  }

  public static final class Query {
    private final Gauge.Child success;
    private final Gauge.Child lastSuccess;
    private final Gauge.Child duration;

    private Query(Gauge.Child success, Gauge.Child lastSuccess, Gauge.Child duration) {
      this.success = success;
      this.lastSuccess = lastSuccess;
      this.duration = duration;
    }

    void record(boolean succeeded, long completedAtMillis, long elapsedNanos) {
      duration.set(elapsedNanos / 1_000_000_000.0);
      if (succeeded) {
        lastSuccess.set(completedAtMillis / 1000.0);
      }
      success.set(succeeded ? 1 : 0);
    }
  }
}
