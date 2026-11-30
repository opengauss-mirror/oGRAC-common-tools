package org.opengauss.ograc.exporter.db;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.util.Properties;

import org.opengauss.ograc.exporter.config.ExporterSettings;

public class JdbcConnectionProvider {
  private CollectionConnectionPool pool;
  public void usePool(CollectionConnectionPool pool) { this.pool = pool; }
  public synchronized void releaseConnection() {
    Connection current = connection;
    connection = null;
    if (current == null) return;
    if (pool != null && !closed) pool.release(current);
    else { try { current.close(); } catch (SQLException ignored) { } }
  }
  private volatile Connection connection;
  private volatile boolean closed;
  private final ExporterSettings settings;
  private final Driver driver;
  private final ConnectionRetryPolicy retryPolicy;

  public JdbcConnectionProvider(final ExporterSettings _config)
      throws InstantiationException, IllegalAccessException, IllegalArgumentException, InvocationTargetException,
      NoSuchMethodException, SecurityException, ClassNotFoundException, SQLException, IOException {
    this(_config, new ConnectionRetryPolicy());
  }

  public JdbcConnectionProvider(final ExporterSettings _config, ConnectionRetryPolicy retryPolicy)
      throws InstantiationException, IllegalAccessException, IllegalArgumentException, InvocationTargetException,
      NoSuchMethodException, SecurityException, ClassNotFoundException, SQLException, IOException {
    driver = (Driver) Class.forName(_config.getDriverClass()).getDeclaredConstructor().newInstance();
    settings = _config;
    this.retryPolicy = retryPolicy;
  }

  public Connection getConnection() throws SQLException, IOException {
    if (closed) {
      throw new SQLException("JDBC connection provider is closed");
    }
    Connection current = connection;
    if (current != null && !current.isClosed()) {
      return current;
    }

    if (pool != null) {
      synchronized (this) {
        if (closed) throw new SQLException("JDBC connection provider is closed");
        connection = pool.borrow();
        if (connection != null) return connection;
      }
    }
    Properties props = new Properties();
    props.setProperty("connectTimeout", Integer.toString(settings.getConnectTimeoutSeconds()));
    if (settings.getDriverUrl().startsWith("jdbc:oGRAC:"))
      props.setProperty("loginTimeout", Integer.toString(settings.getConnectTimeoutSeconds() * 1000));
    props.setProperty("socketTimeout", Integer.toString(settings.getSocketTimeoutSeconds()));
    props.setProperty("user", settings.getUsername());
    props.setProperty("password", settings.getPassword());

    Connection opened = retryPolicy.connect(driver, settings.getDriverUrl(), props);
    synchronized (this) {
      if (closed) {
        opened.close();
        throw new SQLException("JDBC connection provider is closed");
      }
      current = connection;
      if (current != null && !current.isClosed()) {
        opened.close();
        return current;
      }
      connection = opened;
      return opened;
    }
  }

  public synchronized void discardConnection() {
    Connection current = connection;
    connection = null;
    if (current != null) {
      try {
        current.close();
      } catch (SQLException ignored) {
        // The connection is already unusable; the next attempt opens a new one.
      }
    }
  }

  public void close() {
    closed = true;
    discardConnection();
  }
}
