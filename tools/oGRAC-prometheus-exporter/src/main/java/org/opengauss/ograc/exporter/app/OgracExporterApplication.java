package org.opengauss.ograc.exporter.app;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.BindException;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.github.theprez.jcmdutils.AppLogger;
import com.github.theprez.jcmdutils.ConsoleQuestionAsker;

import io.prometheus.client.CollectorRegistry;
import org.opengauss.ograc.exporter.config.ExporterSettings;
import org.opengauss.ograc.exporter.config.ExporterSettings.QueryDefinition;
import org.opengauss.ograc.exporter.db.JdbcConnectionProvider;
import org.opengauss.ograc.exporter.metrics.ExporterHealth;
import org.opengauss.ograc.exporter.metrics.SqlMetricCollector;
import org.opengauss.ograc.exporter.web.MetricsHttpEndpoint;

public class OgracExporterApplication {
  private static final String DEFAULT_CONFIG_FILE = "config.json";
  private static final String DEFAULT_CONFIG_RESOURCE = "/org/opengauss/ograc/exporter/config.json";

  public static void main(String[] args) {
    AppLogger logger = AppLogger.getSingleton(Boolean.getBoolean("ogracexporter.verbose"));
    new OgracExporterApplication(logger).run();
  }

  private final AppLogger logger;

  public OgracExporterApplication(AppLogger logger) {
    this.logger = logger;
  }

  public void run() {
    MetricsHttpEndpoint endpoint = null;
    List<SqlMetricCollector> collectors = new LinkedList<>();
    ScheduledExecutorService probes = Executors.newSingleThreadScheduledExecutor(task -> {
      Thread thread = new Thread(task, "ograc-db-probe");
      thread.setDaemon(true);
      return thread;
    });
    int port = -1;
    try {
      CollectorRegistry registry = CollectorRegistry.defaultRegistry;
      ExporterSettings settings = new ExporterSettings(logger, resolveConfigFile());
      port = settings.getPort(logger);

      ExporterHealth health = new ExporterHealth(registry);
      JdbcConnectionProvider probeConnection = new JdbcConnectionProvider(settings);
      collectors = buildCollectors(registry, settings, health);

      endpoint = new MetricsHttpEndpoint(logger, registry, port, new LinkedList<>(collectors));
      endpoint.start();
      probes.scheduleWithFixedDelay(() -> health.probeDatabase(probeConnection, logger), 0, 15, TimeUnit.SECONDS);
      collectors.forEach(SqlMetricCollector::start);
      logger.println_success(startupBanner(port));
      endpoint.awaitTermination();
    } catch (Exception e) {
      if (e instanceof BindException) {
        logger.println_err("Port " + port + " is already in use");
      }
      logger.printfln_err("ERROR: %s", e.getLocalizedMessage());
      logger.printExceptionStack_verbose(e);
      if (endpoint != null) {
        endpoint.stopQuietly();
      }
    } finally {
      probes.shutdownNow();
      collectors.forEach(SqlMetricCollector::stop);
    }
  }

  private List<SqlMetricCollector> buildCollectors(CollectorRegistry registry, ExporterSettings settings,
      ExporterHealth health) throws Exception {
    List<SqlMetricCollector> collectors = new LinkedList<>();
    List<QueryDefinition> queryDefinitions = settings.getQueryDefinitions();
    for (QueryDefinition query : queryDefinitions) {
      collectors.add(new SqlMetricCollector(logger, registry, settings,
          new JdbcConnectionProvider(settings), health.registerQuery(query.getName()),
          query.getInterval(),
          query.getTimeoutSeconds(),
          query.isMultiRow(),
          query.getSql(),
          query.getShowHostname(),
          query.getGaugePrefix(),
          query.getLabelNames(),
          query.getLabelValues(),
          query.getSqlLabelColumns(),
          query.getValueColumns()));
    }
    return collectors;
  }

  private File resolveConfigFile() throws IOException {
    File configFile = new File(System.getProperty("ogracexporter.config", DEFAULT_CONFIG_FILE));
    if (configFile.exists()) {
      logger.printfln("Using config file: %s", configFile.toString());
      return configFile.getAbsoluteFile();
    }

    ConsoleQuestionAsker asker = ConsoleQuestionAsker.get();
    boolean shouldCreateTemplate = asker.askBooleanQuestion(
        logger, "y", "Configuration file %s not found. Would you like to initialize one with defaults?",
        configFile.toString());

    if (!shouldCreateTemplate) {
      throw new IOException("No configuration file");
    }
    return writeTemplate(configFile);
  }

  private String startupBanner(int port) {
    StringBuilder message = new StringBuilder("\n\n\n");
    message.append("==============================================================\n");
    message.append("Successfully started oGRAC Prometheus exporter on port ").append(port).append("\n");
    message.append("==============================================================\n");
    return message.toString();
  }

  private File writeTemplate(File destination) throws IOException {
    InputStream in = OgracExporterApplication.class.getResourceAsStream(DEFAULT_CONFIG_RESOURCE);
    if (in == null) {
      throw new IOException("Could not find resource to create " + destination.getName());
    }
    try (FileOutputStream out = new FileOutputStream(destination, false)) {
      byte[] buffer = new byte[1024];
      int len;
      while ((len = in.read(buffer)) > 0) {
        out.write(buffer, 0, len);
      }
    }
    return destination;
  }
}
