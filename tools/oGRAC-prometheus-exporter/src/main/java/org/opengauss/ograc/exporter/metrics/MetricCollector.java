package org.opengauss.ograc.exporter.metrics;

import java.sql.SQLException;

public interface MetricCollector {
  void collectWithin(int millisTolerance) throws SQLException;
}
