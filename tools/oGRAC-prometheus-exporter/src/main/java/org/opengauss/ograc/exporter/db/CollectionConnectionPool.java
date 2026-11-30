package org.opengauss.ograc.exporter.db;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayDeque;

/** Idle connections shared by the bounded collection workers, never by active tasks. */
public final class CollectionConnectionPool implements AutoCloseable {
  private final ArrayDeque<Connection> idle = new ArrayDeque<>();
  private final int capacity;
  private boolean closed;
  public CollectionConnectionPool(int capacity) { this.capacity = capacity; }

  synchronized Connection borrow() throws SQLException {
    if (closed) throw new SQLException("Collection connection pool is closed");
    while (!idle.isEmpty()) {
      Connection connection = idle.removeFirst();
      if (!connection.isClosed()) return connection;
    }
    return null;
  }

  synchronized void release(Connection connection) {
    if (closed || idle.size() >= capacity) closeConnection(connection);
    else idle.addLast(connection);
  }

  private static void closeConnection(Connection connection) {
    try { connection.close(); } catch (SQLException ignored) { }
  }

  @Override public synchronized void close() {
    closed = true;
    while (!idle.isEmpty()) closeConnection(idle.removeFirst());
  }
}
