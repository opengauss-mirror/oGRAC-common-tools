package org.opengauss.ograc.exporter.db;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.util.Collections;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

import com.github.theprez.jcmdutils.AppLogger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.opengauss.ograc.exporter.config.ExporterSettings;

import static org.junit.Assert.*;

public class ConnectionRetryPolicyTest {
  @Rule public TemporaryFolder temp = new TemporaryFolder();

  public static final class RejectingDriver implements Driver {
    static int attempts;
    public Connection connect(String url, Properties props) throws SQLException {
      attempts++;
      throw new SQLException("Simulated login rejection", "28000");
    }
    public boolean acceptsURL(String url) { return url.startsWith("jdbc:reject:"); }
    public DriverPropertyInfo[] getPropertyInfo(String url, Properties props) { return new DriverPropertyInfo[0]; }
    public int getMajorVersion() { return 1; }
    public int getMinorVersion() { return 0; }
    public boolean jdbcCompliant() { return false; }
    public Logger getParentLogger() { return Logger.getGlobal(); }
  }

  @Test
  public void providersDoNotRegisterDriversAndShareTargetBackoff() throws Exception {
    File config = temp.newFile("config.json");
    Files.write(config.toPath(), ("{\"driver_class\":\"" + RejectingDriver.class.getName()
        + "\",\"jdbc_url\":\"jdbc:reject:target\",\"username\":\"monitor\",\"password\":\"\"}")
        .getBytes(StandardCharsets.UTF_8));
    ExporterSettings settings = new ExporterSettings(AppLogger.getSingleton(false), config);
    int registered = Collections.list(DriverManager.getDrivers()).size();
    AtomicLong now = new AtomicLong();
    ConnectionRetryPolicy policy = new ConnectionRetryPolicy(now::get);
    RejectingDriver.attempts = 0;
    try (ProviderCloser first = new ProviderCloser(new JdbcConnectionProvider(settings, policy));
        ProviderCloser second = new ProviderCloser(new JdbcConnectionProvider(settings, policy))) {
      assertEquals(registered, Collections.list(DriverManager.getDrivers()).size());
      fails(first.provider);
      fails(second.provider);
      assertEquals(1, RejectingDriver.attempts);
      now.addAndGet(TimeUnit.SECONDS.toNanos(5));
      fails(second.provider);
      assertEquals(2, RejectingDriver.attempts);
      now.addAndGet(TimeUnit.SECONDS.toNanos(9));
      fails(first.provider);
      assertEquals(2, RejectingDriver.attempts);
      now.addAndGet(TimeUnit.SECONDS.toNanos(1));
      fails(first.provider);
      assertEquals(3, RejectingDriver.attempts);
      // A different target must not inherit this target's failure state.
      try (ProviderCloser other = new ProviderCloser(new JdbcConnectionProvider(settings))) {
        fails(other.provider);
        assertEquals(4, RejectingDriver.attempts);
      }
    }
  }

  @Test
  public void successResetsBackoff() throws Exception {
    AtomicLong now = new AtomicLong();
    ConnectionRetryPolicy policy = new ConnectionRetryPolicy(now::get);
    Driver rejecting = new RejectingDriver();
    try { policy.connect(rejecting, "jdbc:reject:a", new Properties()); fail(); }
    catch (SQLException expected) { assertEquals("28000", expected.getSQLState()); }
    now.addAndGet(TimeUnit.SECONDS.toNanos(5));
    Driver h2 = new org.h2.Driver();
    try (Connection ignored = policy.connect(h2, "jdbc:h2:mem:retry", new Properties())) {
      assertFalse(ignored.isClosed());
    }
    // A new failure after success must start at five seconds again.
    try { policy.connect(rejecting, "jdbc:reject:a", new Properties()); fail(); }
    catch (SQLException expected) { assertEquals("28000", expected.getSQLState()); }
    now.addAndGet(TimeUnit.SECONDS.toNanos(5));
    try (Connection ignored = policy.connect(h2, "jdbc:h2:mem:retry", new Properties())) {
      assertFalse(ignored.isClosed());
    }
  }

  @Test
  public void retryDelayIsCappedAtSixtySeconds() throws Exception {
    AtomicLong now = new AtomicLong();
    ConnectionRetryPolicy policy = new ConnectionRetryPolicy(now::get);
    RejectingDriver.attempts = 0;
    for (int seconds : new int[] {5, 10, 20, 40, 60, 60}) {
      int before = RejectingDriver.attempts;
      try { policy.connect(new RejectingDriver(), "jdbc:reject:a", new Properties()); fail(); }
      catch (SQLException expected) { assertEquals("28000", expected.getSQLState()); }
      assertEquals(before + 1, RejectingDriver.attempts);
      now.addAndGet(TimeUnit.SECONDS.toNanos(seconds) - 1);
      try { policy.connect(new RejectingDriver(), "jdbc:reject:a", new Properties()); fail(); }
      catch (SQLException expected) { assertEquals("08001", expected.getSQLState()); }
      assertEquals(before + 1, RejectingDriver.attempts);
      now.incrementAndGet();
    }
  }

  @Test
  public void concurrentFailuresOnlyAttemptOneConnectionDuringBackoff() throws Exception {
    ConnectionRetryPolicy policy = new ConnectionRetryPolicy(() -> 0L);
    java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(8);
    RejectingDriver.attempts = 0;
    try {
      java.util.List<java.util.concurrent.Callable<Void>> tasks = new java.util.ArrayList<>();
      for (int i = 0; i < 40; i++) {
        tasks.add(() -> {
          try { policy.connect(new RejectingDriver(), "jdbc:reject:a", new Properties()); fail(); }
          catch (SQLException expected) { }
          return null;
        });
      }
      for (java.util.concurrent.Future<Void> result : executor.invokeAll(tasks)) {
        result.get();
      }
      assertEquals(1, RejectingDriver.attempts);
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  private void fails(JdbcConnectionProvider provider) throws Exception {
    try { provider.getConnection(); fail("Expected connection rejection"); }
    catch (SQLException expected) { }
  }

  private static final class ProviderCloser implements AutoCloseable {
    final JdbcConnectionProvider provider;
    ProviderCloser(JdbcConnectionProvider provider) { this.provider = provider; }
    public void close() { provider.close(); }
  }
}
