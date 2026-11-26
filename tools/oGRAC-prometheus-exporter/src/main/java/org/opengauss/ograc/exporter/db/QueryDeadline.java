package org.opengauss.ograc.exporter.db;

import java.io.IOException;
import java.net.Socket;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.opengauss.jdbc.ORConnection;

public final class QueryDeadline implements AutoCloseable {
  private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1, task -> {
    Thread thread = new Thread(task, "ograc-query-deadline");
    thread.setDaemon(true);
    return thread;
  });

  static {
    TIMER.setRemoveOnCancelPolicy(true);
  }

  private final int seconds;
  private final ScheduledFuture<?> deadline;
  private boolean finished;
  private boolean expired;

  public QueryDeadline(Connection connection, int seconds) {
    this(seconds > 0 && connection instanceof ORConnection
        ? ((ORConnection) connection).getORStream().getSocket() : null, seconds);
  }

  QueryDeadline(Socket socket, int seconds) {
    this.seconds = seconds;
    // The oGRAC protocol driver stores Statement.setQueryTimeout but does not enforce it.
    if (seconds > 0 && socket != null) {
      deadline = TIMER.schedule(() -> expire(socket), seconds, TimeUnit.SECONDS);
    } else {
      deadline = null;
    }
  }

  public void applyTo(Statement statement) throws SQLException {
    if (seconds > 0 && deadline == null) {
      statement.setQueryTimeout(seconds);
    }
  }

  private synchronized void expire(Socket socket) {
    if (!finished) {
      expired = true;
      try {
        socket.close();
      } catch (IOException ignored) {
        // A concurrent network failure may already have closed the socket.
      }
    }
  }

  public synchronized SQLException translate(SQLException failure) {
    return expired && !(failure instanceof SQLTimeoutException)
        ? new SQLTimeoutException("oGRAC query exceeded " + seconds + "s", failure) : failure;
  }

  @Override
  public synchronized void close() throws SQLTimeoutException {
    finished = true;
    if (deadline != null) {
      deadline.cancel(false);
    }
    if (expired) {
      throw new SQLTimeoutException("oGRAC query exceeded " + seconds + "s");
    }
  }
}
