package org.opengauss.ograc.exporter.config;

import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.Reader;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.json.simple.parser.ParseException;

import com.github.theprez.jcmdutils.AppLogger;
import com.github.theprez.jcmdutils.StringUtils;

public class ExporterSettings {

  public static final int DEFAULT_PORT = 9853;
  private static final long DEFAULT_INTERVAL_SECONDS = 60;
  private static final long MAX_INTERVAL_SECONDS = 86400;
  private static final int DEFAULT_QUERY_TIMEOUT_SECONDS = 5;
  private static final int MAX_QUERY_TIMEOUT_SECONDS = Integer.MAX_VALUE / 1000;
  public static final String DEFAULT_DRIVER_CLASS = "org.opengauss.Driver";
  private static final String[] RUNTIME_KEYS = { "collection_parallelism",
      "connect_timeout_seconds", "socket_timeout_seconds" };
  private static final String[] REMOVED_RUNTIME_KEYS = { "collection_queue_capacity", "refresh_wait_seconds" };
  private static final int COLLECTION_QUEUE_CAPACITY = 128;
  private static final int REFRESH_WAIT_SECONDS = 10;
  private static final Pattern PROM_LABEL_NAME = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_]*");
  private static final Pattern TARGET_ID = Pattern.compile("[A-Za-z0-9_-]+");
  private final JSONObject m_json;
  private final String m_environmentPrefix;
  private AppLogger m_logger;
  private File m_file;
  private String m_password;
  private String m_username;
  private String m_driverClass;
  private String m_driverUrl;
  private String m_displayHostname;

  public static class QueryDefinition {
    private final String name;
    public final String m_sql;
    public final long m_interval;
    private final int timeoutSeconds;
    private final String m_gaugePrefix;
    private final boolean m_showHostName;
    private final boolean m_isMultiRow;
    private final String[] m_labelNames;
    private final String[] m_labelValues;
    /**
     * Legacy only: when {@code value_columns} is empty, lists SQL columns used as Prometheus labels per row.
     * When {@code value_columns} is non-empty, label columns are inferred (all result columns except value columns)
     * and {@code label_columns} is ignored.
     */
    private final String[] m_sqlLabelColumns;
    /**
     * Metric columns (by name or alias). When non-empty, every other result column is a label (default role).
     * JDBC type is not used to decide metrics vs labels in this mode.
     */
    private final String[] m_valueColumns;

    public QueryDefinition(String name, boolean _isMultiRow, String _sql, long _interval, int timeoutSeconds,
        final boolean _showHostName, final String _gaugePrefix,
        String[] _labelNames, String[] _labelValues, String[] _sqlLabelColumns, String[] _valueColumns) {
      this.name = name;
      m_sql = _sql;
      m_interval = _interval;
      this.timeoutSeconds = timeoutSeconds;
      m_showHostName = _showHostName;
      m_gaugePrefix = _gaugePrefix;
      m_isMultiRow = _isMultiRow;
      m_labelNames = Arrays.copyOf(_labelNames, _labelNames.length);
      m_labelValues = Arrays.copyOf(_labelValues, _labelValues.length);
      m_sqlLabelColumns = _sqlLabelColumns == null ? new String[0]
          : Arrays.copyOf(_sqlLabelColumns, _sqlLabelColumns.length);
      m_valueColumns = _valueColumns == null ? new String[0]
          : Arrays.copyOf(_valueColumns, _valueColumns.length);
    }

    public long getInterval() {
      return m_interval;
    }

    public int getTimeoutSeconds() {
      return timeoutSeconds;
    }

    public String getName() {
      return name;
    }

    public String getSql() {
      return m_sql;
    }

    public boolean getShowHostname() {
      return m_showHostName;
    }

    public String getGaugePrefix() {
      return m_gaugePrefix;
    }

    public boolean isMultiRow() {
      return m_isMultiRow;
    }

    public String[] getLabelNames() {
      return Arrays.copyOf(m_labelNames, m_labelNames.length);
    }

    public String[] getLabelValues() {
      return Arrays.copyOf(m_labelValues, m_labelValues.length);
    }

    public String[] getSqlLabelColumns() {
      return Arrays.copyOf(m_sqlLabelColumns, m_sqlLabelColumns.length);
    }

    public String[] getValueColumns() {
      return Arrays.copyOf(m_valueColumns, m_valueColumns.length);
    }
  }

  public ExporterSettings(final AppLogger _logger, final File _file) throws IOException, ParseException {
    this(_logger, _file, null);
  }

  public ExporterSettings(final AppLogger _logger, final File _file, String targetId)
      throws IOException, ParseException {
    this(_logger, _file, targetId, Collections.emptyMap());
  }

  public ExporterSettings(final AppLogger _logger, final File _file, String targetId,
      Map<String, String> targetOverrides) throws IOException, ParseException {
    m_logger = _logger;
    m_file = _file.getAbsoluteFile();
    m_environmentPrefix = targetId == null ? null
        : targetId.toUpperCase(Locale.ROOT).replace('-', '_');
    try (Reader reader = new FileReader(_file)) {
      JSONParser parser = new JSONParser();
      m_json = (JSONObject) parser.parse(reader);
    }
    rejectRemovedRuntimeParameters(m_json);
    rejectRemovedRuntimeParameters(targetOverrides);
    if (targetId != null) {
      for (String key : RUNTIME_KEYS) {
        if (m_json.containsKey(key)) {
          throw new IllegalArgumentException(key + " must be configured in the multi-target entry file, not "
              + m_file.getAbsolutePath());
        }
      }
    }
    m_json.putAll(targetOverrides);
    // Target overrides are also fingerprint inputs; retain their numeric JSON types.
    for (String key : RUNTIME_KEYS) {
      if (targetOverrides.containsKey(key)) {
        m_json.put(key, Long.valueOf(targetOverrides.get(key)));
      }
    }
  }

  public boolean isMultiTargetConfig() {
    return m_json.containsKey("targets");
  }

  public List<TargetDefinition> getTargets() throws IOException {
    Map<String, String> runtimeParameters = getRuntimeParameters();
    Object targetsValue = m_json.get("targets");
    if (!(targetsValue instanceof JSONArray)) {
      throw new IllegalArgumentException("targets must be a non-empty array");
    }
    JSONArray targets = (JSONArray) targetsValue;
    if (targets.isEmpty()) {
      throw new IllegalArgumentException("targets must be a non-empty array");
    }

    List<TargetDefinition> definitions = new LinkedList<>();
    Set<String> usedIds = new HashSet<>();
    Set<String> usedEnvironmentPrefixes = new HashSet<>();
    for (Object value : targets) {
      if (!(value instanceof JSONObject)) {
        throw new IllegalArgumentException("each targets entry must be an object");
      }
      JSONObject target = (JSONObject) value;
      rejectRemovedRuntimeParameters(target);
      Object idValue = target.get("id");
      Object configValue = target.get("config_file");
      String id = idValue == null ? "" : idValue.toString().trim();
      String configPath = configValue == null ? "" : configValue.toString().trim();
      if (!TARGET_ID.matcher(id).matches()) {
        throw new IllegalArgumentException("target id must contain only letters, digits, '_' or '-': " + id);
      }
      if (!usedIds.add(id)) {
        throw new IllegalArgumentException("duplicate target id: " + id);
      }
      String envPrefix = id.toUpperCase(Locale.ROOT).replace('-', '_');
      if (!usedEnvironmentPrefixes.add(envPrefix)) {
        throw new IllegalArgumentException("target ids produce a duplicate environment prefix: " + id);
      }
      File targetConfig = configPath.isEmpty()
          ? resolveTargetConfigFile(m_json.get("query_config_file"), "query_config_file")
          : resolveTargetConfigFile(configPath, "config_file for target " + id);
      if (targetConfig == null) {
        throw new IllegalArgumentException("target " + id
            + " is missing config_file and root query_config_file");
      }

      Map<String, String> overrides = new LinkedHashMap<>(runtimeParameters);
      for (String key : RUNTIME_KEYS) {
        if (target.containsKey(key)) {
          throw new IllegalArgumentException(key + " must be configured at the top level of the multi-target entry file");
        }
      }
      for (String key : new String[] { "driver_class", "jdbc_url", "username", "password", "hostname" }) {
        Object targetValue = target.get(key);
        if (targetValue == null) {
          continue;
        }
        if (!(targetValue instanceof String)) {
          throw new IllegalArgumentException("target " + id + " field " + key + " must be a string");
        }
        overrides.put(key, targetValue.toString());
      }
      definitions.add(new TargetDefinition(id, targetConfig, overrides));
    }
    return definitions;
  }

  private File resolveTargetConfigFile(Object value, String field) throws IOException {
    String configPath = value == null ? "" : value.toString().trim();
    if (configPath.isEmpty()) {
      return null;
    }
    File configFile = new File(configPath);
    if (!configFile.isAbsolute()) {
      configFile = new File(m_file.getParentFile(), configPath);
    }
    configFile = configFile.getAbsoluteFile();
    if (!configFile.isFile()) {
      throw new IOException(field + " does not exist: " + configFile);
    }
    return configFile;
  }

  public static final class TargetDefinition {
    private final String id;
    private final File configFile;
    private final Map<String, String> overrides;

    private TargetDefinition(String id, File configFile, Map<String, String> overrides) {
      this.id = id;
      this.configFile = configFile;
      this.overrides = Collections.unmodifiableMap(new LinkedHashMap<>(overrides));
    }

    public String getId() {
      return id;
    }

    public File getConfigFile() {
      return configFile;
    }

    public Map<String, String> getOverrides() {
      return overrides;
    }
  }

  public List<QueryDefinition> getQueryDefinitions() {
    List<QueryDefinition> ret = new LinkedList<QueryDefinition>();
    int defaultTimeout = timeoutSeconds(m_json, DEFAULT_QUERY_TIMEOUT_SECONDS, "config");
    Set<String> usedNames = new HashSet<>();
    final JSONArray queries = (JSONArray) m_json.get("queries");
    if (null == queries) {
      m_logger.printfln_err("No queries found in config file %s", m_file.getAbsolutePath());
      return ret;
    }
    int size = queries.size();
    for (int i = 0; i < size; i++) {
      final JSONObject query = (JSONObject) queries.get(i);
      Object enabledObj = query.get("enabled");
      if (null != enabledObj) {
        if(!Boolean.valueOf(enabledObj.toString())) {
          continue;
        }
      }
      boolean isMultiRow = false;
      Object multiRowObj = query.get("multi_row");
      if (null != multiRowObj) {
        isMultiRow  = Boolean.valueOf(multiRowObj.toString());
      }

      final String sql = (String) query.get("sql");
      if (StringUtils.isEmpty(sql)) {
        m_logger.printfln_err("No SQL found for query in config file %s", m_file.getAbsolutePath());
        continue;
      }
      boolean isIncludeHostname = false;
      Object isIncludeHostnameVal = query.get("include_hostname");
      if(null != isIncludeHostnameVal) {
        isIncludeHostname = (Boolean) isIncludeHostnameVal;
      }
      Object gaugePrefixObj = query.get("prefix");
      String gaugePrefix = null == gaugePrefixObj ? null: gaugePrefixObj.toString();
      Object nameObj = query.get("name");
      String name = nameObj == null ? "" : nameObj.toString().trim();
      if (name.isEmpty()) {
        name = StringUtils.isEmpty(gaugePrefix) ? "query_" + (i + 1) : gaugePrefix;
      }
      String uniqueName = name;
      for (int suffix = 2; !usedNames.add(uniqueName); suffix++) {
        uniqueName = name + "#" + suffix;
      }

      final long interval = intervalSeconds(query, uniqueName);
      LabelArrays labels = buildQueryLabels(query);
      String[] sqlLabelCols = parseSqlLabelColumns(query);
      String[] valueCols = parseValueColumns(query);
      validateCounterConfig(query, uniqueName, valueCols, sqlLabelCols);
      int timeout = timeoutSeconds(query, defaultTimeout, "query " + uniqueName);
      ret.add(new QueryDefinition(uniqueName, isMultiRow, sql, interval, timeout, isIncludeHostname, gaugePrefix, labels.names, labels.values,
          sqlLabelCols, valueCols));
    }
    return ret;
  }

  public boolean isCounterColumn(String queryName, String column) {
    JSONObject query = findQueryConfig(queryName);
    if (query != null) {
      Object columns = query.get("counter_columns");
      if (columns == null) { return false; }
      if (!(columns instanceof JSONArray)) {
        throw new IllegalArgumentException("counter_columns must be an array");
      }
      for (Object value : (JSONArray) columns) {
        if (column.equalsIgnoreCase(value.toString())) { return true; }
      }
    }
    return false;
  }

  private JSONObject findQueryConfig(String queryName) {
    JSONArray queries = (JSONArray) m_json.get("queries");
    if (queries == null) { return null; }
    Set<String> used = new HashSet<>();
    for (int i = 0; i < queries.size(); i++) {
      JSONObject query = (JSONObject) queries.get(i);
      Object enabled = query.get("enabled");
      if (enabled != null && !Boolean.parseBoolean(enabled.toString())) { continue; }
      if (StringUtils.isEmpty((String) query.get("sql"))) { continue; }
      Object value = query.get("name");
      String name = value == null ? "" : value.toString().trim();
      if (name.isEmpty()) {
        Object prefix = query.get("prefix");
        name = prefix == null || prefix.toString().isEmpty() ? "query_" + (i + 1) : prefix.toString();
      }
      String unique = name;
      for (int suffix = 2; !used.add(unique); suffix++) { unique = name + "#" + suffix; }
      if (unique.equals(queryName)) { return query; }
    }
    return null;
  }

  private void validateCounterConfig(JSONObject query, String name, String[] values, String[] labels) {
    Object columns = query.get("counter_columns");
    Object rows = query.get("counter_rows");
    if (columns != null && !(columns instanceof JSONArray)) {
      throw new IllegalArgumentException("counter_columns must be an array: " + name);
    }
    if (rows != null && !(rows instanceof JSONObject)) {
      throw new IllegalArgumentException("counter_rows must be an object: " + name);
    }
    Set<String> numeric = new HashSet<>();
    for (String value : values) { numeric.add(value.toUpperCase(Locale.ROOT)); }
    Set<String> counters = new HashSet<>();
    if (columns != null) {
      for (Object column : (JSONArray) columns) {
        if (!(column instanceof String) || column.toString().trim().isEmpty() || numeric.isEmpty()) {
          throw new IllegalArgumentException("counter_columns must reference explicit value_columns: " + name);
        }
        counters.add(column.toString().toUpperCase(Locale.ROOT));
      }
    }
    if (rows != null) {
      boolean hasName = Arrays.asList(labels).contains("NAME");
      if (!hasName) { throw new IllegalArgumentException("counter_rows requires a NAME label: " + name); }
      for (Object key : ((JSONObject) rows).keySet()) {
        Object entries = ((JSONObject) rows).get(key);
        if (!(key instanceof String) || key.toString().trim().isEmpty() || numeric.isEmpty()
            || !key.equals(key.toString().toUpperCase(Locale.ROOT)) || counters.contains(key)
            || !(entries instanceof JSONArray)) {
          throw new IllegalArgumentException("counter_rows must map uppercase value_columns to arrays: " + name);
        }
        for (Object entry : (JSONArray) entries) {
          if (!(entry instanceof String)) {
            throw new IllegalArgumentException("counter_rows NAME values must be strings: " + name);
          }
        }
      }
    }
  }

  public java.util.Set<String> getCounterRows(String queryName, String column) {
    java.util.Set<String> result = new java.util.HashSet<>();
    JSONObject query = findQueryConfig(queryName);
    if (query != null) {
      Object rows = query.get("counter_rows");
      if (rows == null) { return result; }
      if (!(rows instanceof JSONObject)) {
        throw new IllegalArgumentException("counter_rows must map value columns to NAME values");
      }
      Object values = ((JSONObject) rows).get(column.toUpperCase(Locale.ROOT));
      if (values == null) { return result; }
      if (!(values instanceof JSONArray)) {
        throw new IllegalArgumentException("counter_rows values must be arrays");
      }
      for (Object value : (JSONArray) values) { result.add(value.toString()); }
    }
    return result;
  }

  /** Column membership is resolved against JDBC metadata, which also supplies SQL aliases. */
  public Set<String> getCounterColumnNames(String queryName, boolean rowSelectors) {
    JSONObject query = findQueryConfig(queryName);
    Set<String> result = new LinkedHashSet<>();
    if (query == null) return result;
    Object configured = query.get(rowSelectors ? "counter_rows" : "counter_columns");
    if (configured == null) return result;
    Iterable<?> names = rowSelectors ? ((JSONObject) configured).keySet() : (JSONArray) configured;
    for (Object name : names) result.add(name.toString());
    return result;
  }

  public int getCollectionParallelism() { return boundedSetting("collection_parallelism", 4, 16); }
  public int getCollectionQueueCapacity() { return COLLECTION_QUEUE_CAPACITY; }
  public int getRefreshWaitSeconds() { return REFRESH_WAIT_SECONDS; }
  public int getConnectTimeoutSeconds() { return boundedSetting("connect_timeout_seconds", 5, 30); }
  public int getSocketTimeoutSeconds() { return boundedSetting("socket_timeout_seconds", 15, 120); }
  public Map<String, String> getRuntimeParameters() {
    Map<String, String> values = new LinkedHashMap<>();
    values.put("collection_parallelism", Integer.toString(getCollectionParallelism()));
    values.put("connect_timeout_seconds", Integer.toString(getConnectTimeoutSeconds()));
    values.put("socket_timeout_seconds", Integer.toString(getSocketTimeoutSeconds()));
    return Collections.unmodifiableMap(values);
  }
  private static void rejectRemovedRuntimeParameters(Map<?, ?> config) {
    for (String key : REMOVED_RUNTIME_KEYS) {
      if (config.containsKey(key)) {
        int fixedValue = "collection_queue_capacity".equals(key) ? COLLECTION_QUEUE_CAPACITY : REFRESH_WAIT_SECONDS;
        throw new IllegalArgumentException(key + " is no longer configurable; remove it from the configuration"
            + " (fixed value: " + fixedValue + ")");
      }
    }
  }

  private int boundedSetting(String key, int fallback, int maximum) {
    if (!m_json.containsKey(key)) return fallback;
    Object value = m_json.get(key);
    if (!(value instanceof Long) || (Long) value < 1 || (Long) value > maximum)
      throw new IllegalArgumentException(key + " must be an integer between 1 and " + maximum);
    return ((Long) value).intValue();
  }

  private static long intervalSeconds(JSONObject query, String name) {
    if (!query.containsKey("interval")) return DEFAULT_INTERVAL_SECONDS;
    Object value = query.get("interval");
    if (!(value instanceof Long) || (Long) value < 1 || (Long) value > MAX_INTERVAL_SECONDS) {
      throw new IllegalArgumentException("query " + name + ": interval must be an integer between 1 and "
          + MAX_INTERVAL_SECONDS);
    }
    return (Long) value;
  }

  private static int timeoutSeconds(JSONObject config, int fallback, String scope) {
    String key = "timeout_seconds";
    if (!config.containsKey(key)) {
      return fallback;
    }
    Object value = config.get(key);
    if (!(value instanceof Long) || (Long) value < 0 || (Long) value > MAX_QUERY_TIMEOUT_SECONDS) {
      throw new IllegalArgumentException(scope + ": " + key + " must be an integer between 0 and "
          + MAX_QUERY_TIMEOUT_SECONDS);
    }
    return ((Long) value).intValue();
  }

  /**
   * Legacy when {@code value_columns} is empty: {@code label_columns} (alias {@code label_names}) lists label columns;
   * numeric columns outside that set become metrics. Ignored when {@code value_columns} is non-empty.
   */
  private String[] parseSqlLabelColumns(JSONObject _query) {
    Object arr = _query.get("label_columns");
    if (arr == null) {
      arr = _query.get("label_names");
    }
    if (!(arr instanceof JSONArray)) {
      return new String[0];
    }
    JSONArray ja = (JSONArray) arr;
    LinkedList<String> out = new LinkedList<>();
    for (Object o : ja) {
      if (o == null) {
        continue;
      }
      String s = o.toString().trim();
      if (!s.isEmpty()) {
        out.add(s);
      }
    }
    return out.toArray(new String[0]);
  }

  /**
   * {@code value_columns} (alias {@code numeric_columns}): metric columns; every other result column is a label.
   */
  private String[] parseValueColumns(JSONObject _query) {
    Object arr = _query.get("value_columns");
    if (arr == null) {
      arr = _query.get("numeric_columns");
    }
    if (!(arr instanceof JSONArray)) {
      return new String[0];
    }
    JSONArray ja = (JSONArray) arr;
    LinkedList<String> out = new LinkedList<>();
    for (Object o : ja) {
      if (o == null) {
        continue;
      }
      String s = o.toString().trim();
      if (!s.isEmpty()) {
        out.add(s);
      }
    }
    return out.toArray(new String[0]);
  }

  private String hostNameForLabels() {
    return getHostNameForDisplay().replaceAll("\\..*", "");
  }

  private String resolveLabelPlaceholders(String _value) {
    if (_value == null) {
      return "";
    }
    return _value.replace("@hostname", hostNameForLabels());
  }

  private boolean isValidPrometheusLabelName(String _name) {
    if (_name == null || _name.isEmpty() || _name.startsWith("__")) {
      return false;
    }
    return PROM_LABEL_NAME.matcher(_name).matches();
  }

  private static final class LabelArrays {
    final String[] names;
    final String[] values;

    LabelArrays(String[] _names, String[] _values) {
      names = _names;
      values = _values;
    }
  }

  /**
   * Merges optional per-query labels with the built-in host label unless disabled.
   * Keys are sorted for stable Prometheus registration.
   */
  private LabelArrays buildQueryLabels(JSONObject _query) {
    TreeMap<String, String> merged = new TreeMap<>();
    boolean includeBuiltin = true;
    boolean explicitBuiltinFlag = false;
    Object includeBuiltinObj = _query.get("include_builtin_labels");
    if (includeBuiltinObj != null) {
      explicitBuiltinFlag = true;
      includeBuiltin = Boolean.parseBoolean(includeBuiltinObj.toString());
    }
    if (includeBuiltin) {
      merged.put("hostname", hostNameForLabels());
    }
    Object labelsObj = _query.get("labels");
    if (labelsObj instanceof JSONObject) {
      JSONObject lo = (JSONObject) labelsObj;
      for (Object keyObj : lo.keySet()) {
        String name = String.valueOf(keyObj);
        if (!isValidPrometheusLabelName(name)) {
          m_logger.printfln_warn("Skipping invalid Prometheus label name '%s' in query config", name);
          continue;
        }
        Object vo = lo.get(keyObj);
        if (vo == null) {
          continue;
        }
        merged.put(name, resolveLabelPlaceholders(vo.toString()));
      }
    }
    if (merged.isEmpty()) {
      if (explicitBuiltinFlag && !includeBuiltin) {
        return new LabelArrays(new String[0], new String[0]);
      }
      merged.put("hostname", hostNameForLabels());
    }
    String[] names = merged.keySet().toArray(new String[0]);
    String[] values = new String[names.length];
    for (int i = 0; i < names.length; i++) {
      values[i] = merged.get(names[i]);
    }
    return new LabelArrays(names, values);
  }

  public String getHostNameForDisplay() {
    if (StringUtils.isNonEmpty(m_displayHostname)) {
      return m_displayHostname;
    }

    String envHostname = environmentOverride("OGRAC_HOSTNAME");
    if (StringUtils.isNonEmpty(envHostname)) {
      return m_displayHostname = envHostname;
    }
    Object hostname = m_json.get("hostname");
    if (hostname != null && StringUtils.isNonEmpty(hostname.toString())) {
      return m_displayHostname = hostname.toString();
    }
    Object instance = m_json.get("instance");
    if (instance != null && StringUtils.isNonEmpty(instance.toString())) {
      return m_displayHostname = instance.toString();
    }
    try {
      return m_displayHostname = InetAddress.getLocalHost().getHostName();
    } catch (UnknownHostException e) {
      return m_displayHostname = "ograc";
    }
  }

  public String getPassword() throws IOException {
    if (StringUtils.isNonEmpty(m_password)) {
      return m_password;
    }

    String envPassword = environmentOverride("OGRAC_PASSWORD");
    if (StringUtils.isNonEmpty(envPassword)) {
      return m_password = envPassword;
    }
    Object val = m_json.get("password");
    if (null == val) {
      throw new RuntimeException("Missing required config: password (set in config or OGRAC_PASSWORD env)");
    }
    return m_password = val.toString();
  }

  public String getUsername() {
    if (StringUtils.isNonEmpty(m_username)) {
      return m_username;
    }
    String envUsername = environmentOverride("OGRAC_USER");
    if (StringUtils.isNonEmpty(envUsername)) {
      return m_username = envUsername;
    }
    Object val = m_json.get("username");
    if (null == val) {
      throw new RuntimeException("Missing required config: username (set in config or OGRAC_USER env)");
    }
    return m_username = val.toString();
  }

  public int getPort(AppLogger _logger) {
    return getPort(System.getenv(), System.getProperty("ogracexporter.port", ""));
  }

  int getPort(Map<String, String> environment, String property) {
    for (String key : new String[] { "OGRAC_EXPORTER_PORT", "PORT" }) {
      String value = environment.get(key);
      if (StringUtils.isNonEmpty(value)) return parsePort(value, key);
    }
    if (StringUtils.isNonEmpty(property)) return parsePort(property, "ogracexporter.port");
    if (!m_json.containsKey("port")) return DEFAULT_PORT;
    Object value = m_json.get("port");
    if (!(value instanceof Long) || (Long) value < 1 || (Long) value > 65535) {
      throw new IllegalArgumentException("port must be an integer between 1 and 65535");
    }
    return ((Long) value).intValue();
  }

  private static int parsePort(String value, String source) {
    try {
      if (value.matches("[0-9]+")) {
        int port = Integer.parseInt(value);
        if (port >= 1 && port <= 65535) return port;
      }
    } catch (NumberFormatException ignored) {
      // Overflow is reported using the same configuration error as other invalid values.
    }
    throw new IllegalArgumentException(source + " must be an integer between 1 and 65535");
  }

  public String getDriverUrl() {
    if (StringUtils.isNonEmpty(m_driverUrl)) {
      return m_driverUrl;
    }
    String envJdbcUrl = environmentOverride("OGRAC_JDBC_URL");
    if (StringUtils.isNonEmpty(envJdbcUrl)) {
      return m_driverUrl = envJdbcUrl;
    }
    Object val = m_json.get("jdbc_url");
    if (null == val) {
      throw new RuntimeException("Missing required config: jdbc_url (set in config or OGRAC_JDBC_URL env)");
    }
    return m_driverUrl = val.toString();
  }

  public String getDriverClass() {
    if (StringUtils.isNonEmpty(m_driverClass)) {
      return m_driverClass;
    }
    String envDriverClass = environmentOverride("OGRAC_DRIVER_CLASS");
    if (StringUtils.isNonEmpty(envDriverClass)) {
      return m_driverClass = envDriverClass;
    }
    Object val = m_json.get("driver_class");
    if (null == val) {
      return m_driverClass = DEFAULT_DRIVER_CLASS;
    }
    return m_driverClass = val.toString();
  }

  private String environmentOverride(String legacyName) {
    if (m_environmentPrefix == null) {
      return System.getenv(legacyName);
    }
    String suffix = legacyName.substring("OGRAC_".length());
    return System.getenv("OGRAC_TARGET_" + m_environmentPrefix + "_" + suffix);
  }
}
