package org.opengauss.ograc.exporter.db;

import java.sql.Connection;
import java.sql.DriverManager;
import org.junit.Test;
import static org.junit.Assert.*;

public class CollectionConnectionPoolTest {
  @Test public void leasesExclusivelyAndClosesExcessAndReturnedAfterShutdown() throws Exception {
    CollectionConnectionPool pool = new CollectionConnectionPool(1);
    Connection first = DriverManager.getConnection("jdbc:h2:mem:pool");
    Connection second = DriverManager.getConnection("jdbc:h2:mem:pool");
    try {
      pool.release(first);
      assertSame(first, pool.borrow());
      assertNull(pool.borrow());
      pool.release(first);
      pool.release(second);
      assertTrue(second.isClosed());
      assertSame(first, pool.borrow());
      pool.close();
      pool.release(first);
      assertTrue(first.isClosed());
    } finally {
      pool.close(); first.close(); second.close();
    }
  }
}
