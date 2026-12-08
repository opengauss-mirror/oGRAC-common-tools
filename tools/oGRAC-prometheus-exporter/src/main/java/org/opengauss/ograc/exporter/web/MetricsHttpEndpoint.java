package org.opengauss.ograc.exporter.web;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;

import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.UnavailableException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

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
  private static final String RELOAD_TOKEN_ENV = "OGRAC_EXPORTER_RELOAD_TOKEN";
  private org.opengauss.ograc.exporter.metrics.CollectionScheduler scheduler =
      new org.opengauss.ograc.exporter.metrics.CollectionScheduler(4, 128);
  private boolean ownsScheduler = true;
  private int refreshWaitSeconds = 10;
  public synchronized void useScheduler(org.opengauss.ograc.exporter.metrics.CollectionScheduler shared, int waitSeconds) {
    if (ownsScheduler) scheduler.close();
    scheduler = shared; ownsScheduler = false; refreshWaitSeconds = waitSeconds;
  }
  private final AppLogger logger;
  private final Server server;
  private final boolean multiTarget;
  private volatile Map<String, Target> targetsById = Collections.emptyMap();
  private volatile Target singleTarget;

  public MetricsHttpEndpoint(AppLogger logger, CollectorRegistry registry, int port, List<MetricCollector> collectors) {
    this.logger = logger;
    this.server = new Server(port);
    this.multiTarget = false;

    ServletContextHandler context = createContext();
    addMetricsRoutes(context, registry, collectors, "/metrics", "/metrics_now");
    context.addServlet(new ServletHolder(new MetricsServlet(registry)), "/");
  }

  public MetricsHttpEndpoint(AppLogger logger, int port, List<Target> targets) {
    this.logger = logger;
    this.server = new Server(port);
    this.multiTarget = true;
    ServletContextHandler context = createContext();
    for (Target target : targets) {
      addMetricsRoutes(context, target.registry, target.collectors,
          "/metrics/" + target.id, "/metrics_now/" + target.id);
    }
  }

  public MetricsHttpEndpoint(AppLogger logger, int port, boolean multiTarget, List<Target> targets,
      ReloadHandler reloadHandler) {
    this(logger, port, multiTarget, targets, reloadHandler, System.getenv(RELOAD_TOKEN_ENV));
  }

  public MetricsHttpEndpoint(AppLogger logger, int port, boolean multiTarget, List<Target> targets,
      ReloadHandler reloadHandler, String reloadToken) {
    this.logger = logger;
    this.server = new Server(port);
    this.multiTarget = multiTarget;
    replaceTargets(targets);

    ServletContextHandler context = createContext();
    if (multiTarget) {
      context.addServlet(new ServletHolder(new TargetMetricsServlet(false)), "/metrics/*");
      context.addServlet(new ServletHolder(new TargetMetricsServlet(true)), "/metrics_now/*");
    } else {
      context.addServlet(new ServletHolder(new SingleMetricsServlet(false)), "/metrics");
      context.addServlet(new ServletHolder(new SingleMetricsServlet(true)), "/metrics_now");
      context.addServlet(new ServletHolder(new SingleMetricsServlet(false)), "/");
    }
    context.addServlet(new ServletHolder(new ReloadServlet(reloadHandler, reloadToken)), "/-/reload");
    if (reloadToken == null || reloadToken.isEmpty()) {
      logger.println_warn("Configuration reload is disabled: " + RELOAD_TOKEN_ENV + " is not configured");
    }
  }

  private ServletContextHandler createContext() {
    ServletContextHandler context = new ServletContextHandler();
    context.setContextPath("/");
    context.setSecurityHandler(traceRejector());
    server.setHandler(context);
    return context;
  }

  private void addMetricsRoutes(ServletContextHandler context, CollectorRegistry registry,
      List<? extends MetricCollector> collectors, String metricsPath, String refreshPath) {
    collectors.forEach(scheduler::addOnDemand);
    MetricsServlet metricsServlet = new MetricsServlet(registry);
    context.addServlet(new ServletHolder(metricsServlet), metricsPath);
    context.addServlet(refreshingServlet(metricsServlet, collectors), refreshPath);
  }

  public static final class Target {
    private final String id;
    private final CollectorRegistry registry;
    private final List<? extends MetricCollector> collectors;
    private final MetricsServlet metricsServlet;

    public Target(String id, CollectorRegistry registry, List<? extends MetricCollector> collectors) {
      this.id = id;
      this.registry = registry;
      this.collectors = collectors;
      this.metricsServlet = new MetricsServlet(registry);
    }
  }

  public interface ReloadHandler {
    String reload() throws Exception;
  }

  public synchronized void replaceTargets(List<Target> targets) {
    Map<String, Target> next = new LinkedHashMap<>();
    for (Target target : targets) {
      if (next.put(target.id, target) != null) {
        throw new IllegalArgumentException("Duplicate endpoint target: " + target.id);
      }
    }
    if (ownsScheduler) {
      java.util.Set<MetricCollector> retained = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
      next.values().forEach(target -> retained.addAll(target.collectors));
      targetsById.values().forEach(target -> target.collectors.forEach(collector -> {
        if (!retained.contains(collector)) scheduler.remove(collector);
      }));
      retained.forEach(scheduler::addOnDemand);
    }
    targetsById = Collections.unmodifiableMap(next);
    if (!multiTarget) {
      singleTarget = next.isEmpty() ? null : next.values().iterator().next();
    }
  }

  public void awaitTermination() throws InterruptedException {
    server.join();
  }

  public void start() throws Exception {
    server.start();
  }

  public void stopQuietly() {
    if (ownsScheduler) scheduler.close();
    try {
      server.stop();
    } catch (Exception e) {
      logger.printfln_err("ERROR: %s", e.getLocalizedMessage());
      logger.printExceptionStack_verbose(e);
    }
  }

  private void refreshCollectors(List<? extends MetricCollector> collectors) throws IOException {
    // Registration belongs to route/target updates: an older HTTP request must
    // never re-register a collector removed by replaceTargets().
    try {
      scheduler.refresh(collectors, 5000, refreshWaitSeconds * 1000L);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException(e);
    }
  }

  private ServletHolder refreshingServlet(MetricsServlet metricsServlet,
      List<? extends MetricCollector> collectors) {
    return new ServletHolder(metricsServlet) {
      public void handle(Request baseRequest, ServletRequest request, ServletResponse response)
          throws javax.servlet.ServletException, UnavailableException, IOException {
        refreshCollectors(collectors);
        super.handle(baseRequest, request, response);
      }
    };
  }

  private final class TargetMetricsServlet extends HttpServlet {
    private final boolean refresh;

    private TargetMetricsServlet(boolean refresh) {
      this.refresh = refresh;
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response)
        throws IOException, javax.servlet.ServletException {
      String pathInfo = request.getPathInfo();
      if (pathInfo == null || pathInfo.length() < 2 || pathInfo.indexOf('/', 1) >= 0) {
        response.sendError(HttpServletResponse.SC_NOT_FOUND);
        return;
      }
      Target target = targetsById.get(pathInfo.substring(1));
      if (target == null) {
        response.sendError(HttpServletResponse.SC_NOT_FOUND);
        return;
      }
      serveTarget(target, refresh, request, response);
    }
  }

  private final class SingleMetricsServlet extends HttpServlet {
    private final boolean refresh;

    private SingleMetricsServlet(boolean refresh) {
      this.refresh = refresh;
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response)
        throws IOException, javax.servlet.ServletException {
      Target target = singleTarget;
      if (target == null) {
        response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        return;
      }
      serveTarget(target, refresh, request, response);
    }
  }

  private void serveTarget(Target target, boolean refresh, HttpServletRequest request,
      HttpServletResponse response) throws IOException, javax.servlet.ServletException {
    if (refresh) {
      refreshCollectors(target.collectors);
    }
    target.metricsServlet.service(request, response);
  }

  private final class ReloadServlet extends HttpServlet {
    private final ReloadHandler reloadHandler;
    private final String expectedToken;

    private ReloadServlet(ReloadHandler reloadHandler, String expectedToken) {
      this.reloadHandler = reloadHandler;
      this.expectedToken = expectedToken;
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
      if (!isLoopback(request.getRemoteAddr())) {
        response.sendError(HttpServletResponse.SC_FORBIDDEN);
        return;
      }
      if (expectedToken == null || expectedToken.isEmpty()) {
        response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE,
            RELOAD_TOKEN_ENV + " is not configured");
        return;
      }
      String authorization = request.getHeader("Authorization");
      String prefix = "Bearer ";
      if (authorization == null || !authorization.startsWith(prefix)
          || !MessageDigest.isEqual(expectedToken.getBytes(StandardCharsets.UTF_8),
              authorization.substring(prefix.length()).getBytes(StandardCharsets.UTF_8))) {
        response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
        return;
      }
      response.setContentType("text/plain; charset=utf-8");
      response.setHeader("Cache-Control", "no-store");
      try {
        response.setStatus(HttpServletResponse.SC_OK);
        response.getWriter().println(reloadHandler.reload());
      } catch (Exception e) {
        logger.printfln_err("Configuration reload rejected error_type=%s", e.getClass().getSimpleName());
        response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
        response.getWriter().println("Configuration reload rejected: " + e.getClass().getSimpleName());
      }
    }

    private boolean isLoopback(String remoteAddress) {
      try {
        return InetAddress.getByName(remoteAddress).isLoopbackAddress();
      } catch (Exception e) {
        return false;
      }
    }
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
