package org.opengauss.ograc.exporter.db;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

import org.opengauss.ograc.exporter.config.ExporterSettings;

public class JdbcConnectionProvider {
  private Connection connection;
  private final ExporterSettings settings;

  public JdbcConnectionProvider(final ExporterSettings _config)
      throws InstantiationException, IllegalAccessException, IllegalArgumentException, InvocationTargetException,
      NoSuchMethodException, SecurityException, ClassNotFoundException, SQLException, IOException {
    Driver driver = (Driver) Class.forName(_config.getDriverClass()).getDeclaredConstructor().newInstance();
    DriverManager.registerDriver(driver);
    settings = _config;
  }

  public Connection getConnection() throws SQLException, IOException {
    if (connection != null && !connection.isClosed()) {
      return connection;
    }

    Properties props = new Properties();
    props.setProperty("user", settings.getUsername());
    props.setProperty("password", settings.getPassword());

    return connection = DriverManager.getConnection(settings.getDriverUrl(), props);
  }

  public void discardConnection() {
    if (connection != null) {
      try {
        connection.close();
      } catch (SQLException ignored) {
        // The connection is already unusable; the next attempt opens a new one.
      } finally {
        connection = null;
      }
    }
  }
}
