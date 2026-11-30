package org.opengauss.ograc.exporter.web;

import java.io.IOException;
import java.sql.SQLException;
import java.util.LinkedList;
import java.util.List;

import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.UnavailableException;

import org.eclipse.jetty.security.ConstraintMapping;
import org.eclipse.jetty.security.ConstraintSecurityHandler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.servlet.ServletContextHandler;
import org.eclipse.jetty.servlet.ServletHolder;
import org.eclipse.jetty.util.security.Constraint;

import com.github.theprez.jcmdutils.AppLogger;

import io.prometheus.client.CollectorRegistry;
import io.prometheus.client.exporter.MetricsServlet;
import org.opengauss.ograc.exporter.metrics.MetricCollector;

public class MetricsHttpEndpoint {
  private final List<MetricCollector> collectors;
  private final AppLogger logger;
  private final Server server;

  public MetricsHttpEndpoint(AppLogger logger, CollectorRegistry registry, int port, List<MetricCollector> collectors) {
    this.logger = logger;
    this.collectors = collectors;
    this.server = new Server(port);

    ServletContextHandler context = new ServletContextHandler();
    context.setContextPath("/");
    context.setSecurityHandler(traceRejector());
    server.setHandler(context);

    MetricsServlet metricsServlet = new MetricsServlet(registry);
    context.addServlet(new ServletHolder(metricsServlet), "/metrics");
    context.addServlet(refreshingServlet(metricsServlet), "/metrics_now");
    context.addServlet(new ServletHolder(metricsServlet), "/");
  }

  public void awaitTermination() throws InterruptedException {
    server.join();
  }

  public void start() throws Exception {
    server.start();
  }

  public void stopQuietly() {
    try {
      server.stop();
    } catch (Exception e) {
      logger.printfln_err("ERROR: %s", e.getLocalizedMessage());
      logger.printExceptionStack_verbose(e);
    }
  }

  private void refreshAllCollectors() throws IOException {
    List<Thread> refreshThreads = new LinkedList<Thread>();
    for (MetricCollector collector : collectors) {
      Thread t = new Thread(new Runnable() {
        public void run() {
          try {
            collector.collectWithin(5000);
          } catch (SQLException e) {
            logger.exception(e);
          }
        }
      }, "metrics-refresh");
      refreshThreads.add(t);
      t.start();
    }

    for (Thread t : refreshThreads) {
      try {
        t.join();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException(e);
      }
    }
  }

  private ServletHolder refreshingServlet(MetricsServlet metricsServlet) {
    return new ServletHolder(metricsServlet) {
      public synchronized void handle(Request baseRequest, ServletRequest request, ServletResponse response)
          throws javax.servlet.ServletException, UnavailableException, IOException {
        refreshAllCollectors();
        super.handle(baseRequest, request, response);
      }
    };
  }

  private ConstraintSecurityHandler traceRejector() {
    ConstraintSecurityHandler constraintHandler = new ConstraintSecurityHandler();
    Constraint constraint = new Constraint();
    constraint.setAuthenticate(true);

    ConstraintMapping mapping = new ConstraintMapping();
    mapping.setPathSpec("/");
    mapping.setMethod("TRACE");
    mapping.setConstraint(constraint);
    constraintHandler.addConstraintMapping(mapping);
    return constraintHandler;
  }
}
