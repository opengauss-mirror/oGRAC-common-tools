package org.opengauss.ograc.exporter.db;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

public final class ConnectionRetryPolicy {
  private final LongSupplier clock;
  private int failures;
  private long retryAt;

  public ConnectionRetryPolicy() {
    this(System::nanoTime);
  }

  public ConnectionRetryPolicy(LongSupplier clock) {
    this.clock = clock;
  }

  // One gate per target prevents independent SQL collectors from creating a retry storm.
  synchronized Connection connect(Driver driver, String url, Properties properties) throws SQLException {
    if (failures > 0 && clock.getAsLong() - retryAt < 0) {
      throw new SQLTransientConnectionException("Target connection retry is in backoff", "08001");
    }
    try {
      Connection connection = driver.connect(url, properties);
      if (connection == null) {
        throw new SQLException("Configured JDBC driver does not accept the target URL", "08001");
      }
      failures = 0;
      return connection;
    } catch (SQLException failure) {
      failures = Math.min(failures + 1, 5);
      long seconds = Math.min(5L << (failures - 1), 60L);
      retryAt = clock.getAsLong() + TimeUnit.SECONDS.toNanos(seconds);
      throw failure;
    }
  }
}
