package org.opengauss.ograc.exporter.app;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.BindException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.AtomicMoveNotSupportedException;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.github.theprez.jcmdutils.AppLogger;
import com.github.theprez.jcmdutils.ConsoleQuestionAsker;
import org.json.simple.parser.ParseException;
import org.json.simple.JSONValue;
import org.json.simple.parser.ContainerFactory;
import org.json.simple.parser.JSONParser;

import io.prometheus.client.CollectorRegistry;
import org.opengauss.ograc.exporter.config.ExporterSettings;
import org.opengauss.ograc.exporter.config.ExporterSettings.QueryDefinition;
import org.opengauss.ograc.exporter.db.ConnectionRetryPolicy;
import org.opengauss.ograc.exporter.db.JdbcConnectionProvider;
import org.opengauss.ograc.exporter.metrics.ExporterHealth;
import org.opengauss.ograc.exporter.metrics.SqlMetricCollector;
import org.opengauss.ograc.exporter.web.MetricsHttpEndpoint;

public class OgracExporterApplication {
  private static final String DEFAULT_CONFIG_FILE = "config.json";
  private static final String DEFAULT_CONFIG_RESOURCE = "/config/exporter/config.json";

  public static void main(String[] args) {
    AppLogger logger = AppLogger.getSingleton(Boolean.getBoolean("ogracexporter.verbose"));
    int exitCode = new OgracExporterApplication(logger).run(args);
    if (exitCode != 0) {
      System.exit(exitCode);
    }
  }

  private org.opengauss.ograc.exporter.metrics.CollectionScheduler scheduler;
  private final AppLogger logger;

  public OgracExporterApplication(AppLogger logger) {
    this.logger = logger;
  }

  public void run() {
    run(new String[0]);
  }

  public int run(String[] args) {
    if (args.length == 1 && "--check-config".equals(args[0])) {
      return checkConfiguration();
    }
    if (args.length != 0) {
      logger.println_err("Usage: java -jar ograc-prometheus-exporter.jar [--check-config]");
      return 2;
    }

    return startExporter();
  }

  private int startExporter() {
    MetricsHttpEndpoint endpoint = null;
    List<ExporterTarget> targets = new LinkedList<>();
    RuntimeConfiguration runtime = null;
    int port = -1;
    try {
      File configFile = resolveConfigFile();
      ExporterSettings rootSettings = new ExporterSettings(logger, configFile);
      rootSettings.getRuntimeParameters();
      port = rootSettings.getPort(logger);
      scheduler = new org.opengauss.ograc.exporter.metrics.CollectionScheduler(
          rootSettings.getCollectionParallelism(), rootSettings.getCollectionQueueCapacity());
      boolean multiTarget = rootSettings.isMultiTargetConfig();
      Map<String, ExporterTarget> initialTargets = new LinkedHashMap<>();

      if (multiTarget) {
        for (ExporterSettings.TargetDefinition definition : rootSettings.getTargets()) {
          ExporterSettings settings = new ExporterSettings(logger, definition.getConfigFile(), definition.getId(),
              definition.getOverrides());
          validateSettings(definition.getId(), settings);
          ExporterTarget target = buildTarget(definition.getId(), settings, new CollectorRegistry(),
              fingerprint(definition.getConfigFile(), definition.getOverrides()));
          targets.add(target);
          initialTargets.put(definition.getId(), target);
        }
      } else {
        validateSettings("single", rootSettings);
        ExporterTarget target = buildTarget(null, rootSettings, new CollectorRegistry(), fingerprint(configFile));
        targets.add(target);
        initialTargets.put("single", target);
      }

      runtime = new RuntimeConfiguration(configFile, port, multiTarget, initialTargets,
          rootSettings.getRuntimeParameters());
      endpoint = new MetricsHttpEndpoint(logger, port, multiTarget,
          toEndpointTargets(initialTargets), runtime::reload);
      endpoint.useScheduler(scheduler, rootSettings.getRefreshWaitSeconds());
      runtime.attachEndpoint(endpoint);
      runtime.startAll();
      scheduler.start();
      endpoint.start();
      logger.println_success(startupBanner(port));
      for (ExporterTarget target : targets) {
        if (target.id != null) {
          logger.printfln("Metrics endpoint for target '%s': http://localhost:%d/metrics/%s",
              target.id, port, target.id);
        }
      }
      endpoint.awaitTermination();
      return 0;
    } catch (Exception e) {
      if (e instanceof BindException) {
        logger.println_err("Port " + port + " is already in use");
      }
      logger.printfln_err("ERROR: %s", e.getLocalizedMessage());
      logger.printExceptionStack_verbose(e);
      if (endpoint != null) {
        endpoint.stopQuietly();
      }
      return 1;
    } finally {
      if (scheduler != null) scheduler.close();
      if (runtime == null) {
        targets.forEach(ExporterTarget::stop);
      } else {
        runtime.stopAll();
      }
    }
  }

  private int checkConfiguration() {
    String currentTarget = "root";
    try {
      ExporterSettings rootSettings = new ExporterSettings(logger, resolveConfigFile(false));
      rootSettings.getRuntimeParameters();
      int port = rootSettings.getPort(logger);
      int targetCount = 0;
      int queryCount = 0;
      if (rootSettings.isMultiTargetConfig()) {
        for (ExporterSettings.TargetDefinition definition : rootSettings.getTargets()) {
          currentTarget = definition.getId();
          ExporterSettings settings = new ExporterSettings(logger, definition.getConfigFile(), definition.getId(),
              definition.getOverrides());
          queryCount += validateSettings(definition.getId(), settings);
          targetCount++;
        }
      } else {
        currentTarget = "single";
        queryCount = validateSettings("single", rootSettings);
        targetCount = 1;
      }
      logger.printfln("Configuration is valid: targets=%d queries=%d port=%d", targetCount, queryCount, port);
      return 0;
    } catch (Exception e) {
      logger.printfln_err("Configuration check failed target=%s detail=%s",
          currentTarget, safeErrorSummary(e));
      logger.printExceptionStack_verbose(e);
      return 1;
    }
  }

  private int validateSettings(String targetId, ExporterSettings settings) throws Exception {
    String driverClass = settings.getDriverClass();
    Class<?> driverType = Class.forName(driverClass, false, OgracExporterApplication.class.getClassLoader());
    if (!java.sql.Driver.class.isAssignableFrom(driverType)
        || driverType.isInterface() || java.lang.reflect.Modifier.isAbstract(driverType.getModifiers())
        || !java.lang.reflect.Modifier.isPublic(driverType.getModifiers())) {
      throw new IllegalArgumentException("driver_class must be a public concrete java.sql.Driver implementation");
    }
    try {
      driverType.getConstructor();
    } catch (NoSuchMethodException absent) {
      throw new IllegalArgumentException("driver_class must have a public no-argument constructor");
    }
    String jdbcUrl = settings.getDriverUrl();
    if (!jdbcUrl.startsWith("jdbc:")) {
      throw new IllegalArgumentException("Target " + targetId + " has an invalid jdbc_url");
    }
    settings.getCollectionParallelism();
    settings.getCollectionQueueCapacity();
    settings.getRefreshWaitSeconds();
    settings.getConnectTimeoutSeconds();
    settings.getSocketTimeoutSeconds();
    settings.getUsername();
    settings.getPassword();
    settings.getHostNameForDisplay();
    return settings.getQueryDefinitions().size();
  }

  private static String safeErrorSummary(Exception exception) {
    if (exception instanceof ParseException) {
      return "JSON parse error at position " + ((ParseException) exception).getPosition();
    }
    String message = exception.getMessage();
    if (message == null || message.isEmpty()) {
      return exception.getClass().getSimpleName();
    }
    String sanitized = message.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ');
    return (exception.getClass().getSimpleName() + ": " + sanitized).substring(0,
        Math.min(exception.getClass().getSimpleName().length() + 2 + sanitized.length(), 200));
  }

  private ExporterTarget buildTarget(String id, ExporterSettings settings, CollectorRegistry registry,
      String fingerprint) throws Exception {
    ExporterHealth health = new ExporterHealth(registry);
    ConnectionRetryPolicy retryPolicy = new ConnectionRetryPolicy();
    JdbcConnectionProvider probeConnection = new JdbcConnectionProvider(settings, retryPolicy);
    org.opengauss.ograc.exporter.db.CollectionConnectionPool pool =
        new org.opengauss.ograc.exporter.db.CollectionConnectionPool(settings.getCollectionParallelism());
    List<SqlMetricCollector> collectors = buildCollectors(registry, settings, health, retryPolicy, pool,
        id == null ? "single" : id);
    return new ExporterTarget(id, registry, health, probeConnection, collectors, logger, fingerprint, pool);
  }

  private List<MetricsHttpEndpoint.Target> toEndpointTargets(Map<String, ExporterTarget> targets) {
    List<MetricsHttpEndpoint.Target> endpointTargets = new LinkedList<>();
    for (Map.Entry<String, ExporterTarget> entry : targets.entrySet()) {
      ExporterTarget target = entry.getValue();
      endpointTargets.add(new MetricsHttpEndpoint.Target(entry.getKey(), target.registry, target.collectors));
    }
    return endpointTargets;
  }

  private String fingerprint(File configFile) throws Exception {
    return fingerprint(configFile, Collections.emptyMap());
  }

  private String fingerprint(File configFile, Map<String, String> overrides) throws Exception {
    MessageDigest messageDigest = MessageDigest.getInstance("SHA-256");
    messageDigest.update(Files.readAllBytes(configFile.toPath()));
    for (Map.Entry<String, String> entry : overrides.entrySet()) {
      messageDigest.update(("\u0000" + entry.getKey() + "=" + entry.getValue()).getBytes(StandardCharsets.UTF_8));
    }
    byte[] digest = messageDigest.digest();
    StringBuilder hex = new StringBuilder();
    for (byte value : digest) {
      hex.append(String.format("%02x", value & 0xff));
    }
    return configFile.getAbsolutePath() + ":" + hex;
  }

  private List<SqlMetricCollector> buildCollectors(CollectorRegistry registry, ExporterSettings settings,
      ExporterHealth health, ConnectionRetryPolicy retryPolicy, org.opengauss.ograc.exporter.db.CollectionConnectionPool pool, String targetId) throws Exception {
    List<SqlMetricCollector> collectors = new LinkedList<>();
    List<QueryDefinition> queryDefinitions = settings.getQueryDefinitions();
    for (QueryDefinition query : queryDefinitions) {
      JdbcConnectionProvider connection = new JdbcConnectionProvider(settings, retryPolicy);
      connection.usePool(pool);
      collectors.add(new SqlMetricCollector(logger, registry, settings,
          connection, health.registerQuery(query.getName()),
          query.getInterval(),
          query.getTimeoutSeconds(),
          query.isMultiRow(),
          query.getSql(),
          query.getShowHostname(),
          query.getGaugePrefix(),
          query.getLabelNames(),
          query.getLabelValues(),
          query.getSqlLabelColumns(),
          query.getValueColumns(),
          targetId,
          query.getName()));
    }
    return collectors;
  }

  private final class ExporterTarget {
    private final org.opengauss.ograc.exporter.db.CollectionConnectionPool pool;
    private final String id;
    private final CollectorRegistry registry;
    private final ExporterHealth health;
    private final JdbcConnectionProvider probeConnection;
    private final List<SqlMetricCollector> collectors;
    private final ScheduledExecutorService probes;
    private final AppLogger logger;
    private final String fingerprint;

    private ExporterTarget(String id, CollectorRegistry registry, ExporterHealth health,
        JdbcConnectionProvider probeConnection, List<SqlMetricCollector> collectors, AppLogger logger,
        String fingerprint, org.opengauss.ograc.exporter.db.CollectionConnectionPool pool) {
      this.pool = pool;
      this.id = id;
      this.registry = registry;
      this.health = health;
      this.probeConnection = probeConnection;
      this.collectors = collectors;
      this.logger = logger;
      this.fingerprint = fingerprint;
      this.probes = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, id == null ? "ograc-db-probe" : "ograc-db-probe-" + id);
        thread.setDaemon(true);
        return thread;
      });
    }

    private void start() {
      probes.scheduleWithFixedDelay(() -> health.probeDatabase(probeConnection, logger,
          id == null ? "single" : id),
          0, 15, TimeUnit.SECONDS);
      collectors.forEach(collector -> scheduler.add(collector, collector.getIntervalSeconds()));
    }

    private void stop() {
      probes.shutdownNow();
      probeConnection.close();
      collectors.forEach(scheduler::remove);
      collectors.forEach(SqlMetricCollector::stop);
      pool.close();
    }
  }

  private final class RuntimeConfiguration {
    private final File configFile;
    private final int port;
    private final boolean multiTarget;
    private final Map<String, String> runtimeParameters;
    private Map<String, ExporterTarget> currentTargets;
    private MetricsHttpEndpoint endpoint;

    private RuntimeConfiguration(File configFile, int port, boolean multiTarget,
        Map<String, ExporterTarget> initialTargets, Map<String, String> runtimeParameters) {
      this.configFile = configFile;
      this.port = port;
      this.multiTarget = multiTarget;
      this.runtimeParameters = runtimeParameters;
      this.currentTargets = Collections.unmodifiableMap(new LinkedHashMap<>(initialTargets));
    }

    private void attachEndpoint(MetricsHttpEndpoint endpoint) {
      this.endpoint = endpoint;
    }

    private void startAll() {
      currentTargets.values().forEach(ExporterTarget::start);
    }

    private synchronized String reload() throws Exception {
      Map<String, ExporterTarget> nextTargets = new LinkedHashMap<>();
      List<ExporterTarget> newlyBuilt = new LinkedList<>();
      String currentTarget = "root";
      try {
        LinkedHashMap<String, TargetSpec> specs = readTargetSpecs();
        for (Map.Entry<String, TargetSpec> entry : specs.entrySet()) {
          String key = entry.getKey();
          TargetSpec spec = entry.getValue();
          currentTarget = key;
          String fingerprint = fingerprint(spec.configFile, spec.overrides);
          ExporterTarget existing = currentTargets.get(key);
          if (existing != null && existing.fingerprint.equals(fingerprint)) {
            nextTargets.put(key, existing);
            continue;
          }

          ExporterSettings settings = spec.targetId == null
              ? new ExporterSettings(logger, spec.configFile)
              : new ExporterSettings(logger, spec.configFile, spec.targetId, spec.overrides);
          validateSettings(key, settings);
          ExporterTarget replacement = buildTarget(spec.targetId, settings, new CollectorRegistry(), fingerprint);
          newlyBuilt.add(replacement);
          nextTargets.put(key, replacement);
        }

        newlyBuilt.forEach(ExporterTarget::start);
        endpoint.replaceTargets(toEndpointTargets(nextTargets));
        Map<String, ExporterTarget> previousTargets = currentTargets;
        currentTargets = Collections.unmodifiableMap(new LinkedHashMap<>(nextTargets));
        int changed = newlyBuilt.size();
        for (Map.Entry<String, ExporterTarget> entry : previousTargets.entrySet()) {
          if (nextTargets.get(entry.getKey()) != entry.getValue()) {
            entry.getValue().stop();
            if (!nextTargets.containsKey(entry.getKey())) {
              changed++;
            }
          }
        }
        logger.printfln("Configuration reloaded targets=%d changed=%d", nextTargets.size(), changed);
        return "Configuration reloaded: targets=" + nextTargets.size() + " changed=" + changed;
      } catch (Exception e) {
        newlyBuilt.forEach(ExporterTarget::stop);
        logger.printfln_err("Configuration reload rejected target=%s detail=%s",
            currentTarget, safeErrorSummary(e));
        throw e;
      }
    }

    private LinkedHashMap<String, TargetSpec> readTargetSpecs() throws Exception {
      ExporterSettings rootSettings = new ExporterSettings(logger, configFile);
      if (!runtimeParameters.equals(rootSettings.getRuntimeParameters())) {
        throw new IllegalArgumentException("Changing runtime parameters requires restart");
      }
      if (rootSettings.isMultiTargetConfig() != multiTarget) {
        throw new IllegalArgumentException("Changing between single-target and multi-target mode requires restart");
      }
      if (rootSettings.getPort(logger) != port) {
        throw new IllegalArgumentException("Changing the HTTP port requires restart");
      }

      LinkedHashMap<String, TargetSpec> specs = new LinkedHashMap<>();
      if (multiTarget) {
        for (ExporterSettings.TargetDefinition definition : rootSettings.getTargets()) {
          specs.put(definition.getId(), new TargetSpec(definition.getId(), definition.getConfigFile(),
              definition.getOverrides()));
        }
      } else {
        specs.put("single", new TargetSpec(null, configFile, Collections.emptyMap()));
      }
      return specs;
    }

    private synchronized void stopAll() {
      currentTargets.values().forEach(ExporterTarget::stop);
    }
  }

  private static final class TargetSpec {
    private final String targetId;
    private final File configFile;
    private final Map<String, String> overrides;

    private TargetSpec(String targetId, File configFile, Map<String, String> overrides) {
      this.targetId = targetId;
      this.configFile = configFile;
      this.overrides = overrides;
    }
  }

  private File resolveConfigFile() throws IOException {
    return resolveConfigFile(true);
  }

  private File resolveConfigFile(boolean allowTemplatePrompt) throws IOException {
    File configFile = new File(System.getProperty("ogracexporter.config", DEFAULT_CONFIG_FILE));
    if (configFile.exists()) {
      logger.printfln("Using config file: %s", configFile.toString());
      return configFile.getAbsoluteFile();
    }

    if (!allowTemplatePrompt) {
      throw new IOException("Configuration file not found: " + configFile.getAbsolutePath());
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
    return writeTemplate(destination, in);
  }

  @SuppressWarnings({ "unchecked", "rawtypes" })
  File writeTemplate(File destination, InputStream input) throws IOException {
    // Parse and format completely before creating any file. Preserve object key order.
    StringBuilder content = new StringBuilder();
    try (InputStreamReader reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
      Object parsed = new JSONParser().parse(reader, new ContainerFactory() {
        public Map createObjectContainer() { return new LinkedHashMap<>(); }
        public List creatArrayContainer() { return new LinkedList<>(); }
      });
      if (!(parsed instanceof Map)) throw new IOException("Bundled query template must be an object");
      Map<String, Object> template = new LinkedHashMap<>();
      template.put("port", ExporterSettings.DEFAULT_PORT);
      template.put("driver_class", ExporterSettings.DEFAULT_DRIVER_CLASS);
      template.put("jdbc_url", "jdbc:oGRAC://<DB_IP>:20033");
      template.put("username", "YOUR_DB_USER");
      template.put("password", "CHANGE_ME");
      template.put("hostname", "cluster-a-db1");
      template.putAll((Map<String, Object>) parsed);
      appendJson(content, template, 0);
      content.append('\n');
    } catch (ParseException e) {
      throw new IOException("Invalid bundled query template", e);
    }
    Path target = destination.toPath().toAbsolutePath();
    Path temporary = Files.createTempFile(target.getParent(), ".ograc-config-", ".tmp");
    try {
      Files.write(temporary, content.toString().getBytes(StandardCharsets.UTF_8));
      try {
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
      }
    } finally {
      Files.deleteIfExists(temporary);
    }
    return destination;
  }

  private static void appendJson(StringBuilder out, Object value, int depth) {
    boolean object = value instanceof Map;
    if (!object && !(value instanceof List)) {
      out.append(JSONValue.toJSONString(value));
      return;
    }
    out.append(object ? '{' : '[');
    Iterable<?> entries = object ? ((Map<?, ?>) value).entrySet() : (List<?>) value;
    boolean first = true;
    for (Object entry : entries) {
      if (!first) out.append(',');
      out.append('\n');
      for (int i = 0; i <= depth; i++) out.append("  ");
      Object child = entry;
      if (object) {
        Map.Entry<?, ?> field = (Map.Entry<?, ?>) entry;
        out.append(JSONValue.toJSONString(field.getKey())).append(": ");
        child = field.getValue();
      }
      appendJson(out, child, depth + 1);
      first = false;
    }
    if (!first) {
      out.append('\n');
      for (int i = 0; i < depth; i++) out.append("  ");
    }
    out.append(object ? '}' : ']');
  }
}
