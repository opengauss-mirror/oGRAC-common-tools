package org.opengauss.ograc.exporter.db;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.sql.SQLTimeoutException;

import org.junit.Test;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class QueryDeadlineTest {
  @Test
  public void expirationUnblocksSocketReadAndReportsTimeout() throws Exception {
    InetAddress loopback = InetAddress.getLoopbackAddress();
    try (ServerSocket server = new ServerSocket(0, 1, loopback);
        Socket socket = new Socket(loopback, server.getLocalPort());
        Socket peer = server.accept()) {
      socket.setSoTimeout(5000);
      InputStream input = socket.getInputStream();
      try (QueryDeadline deadline = new QueryDeadline(socket, 1)) {
        input.read();
        fail("Deadline should interrupt the read");
      } catch (SocketException expected) {
        assertTrue(socket.isClosed());
        assertTrue(expected.getSuppressed()[0] instanceof SQLTimeoutException);
      }
    }
  }

  @Test
  public void finishingBeforeDeadlineDoesNotCloseSocket() throws Exception {
    try (Socket socket = new Socket()) {
      new QueryDeadline(socket, 1).close();
      Thread.sleep(1200);
      assertTrue(!socket.isClosed());
    }
  }
}
