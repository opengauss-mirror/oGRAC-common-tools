package org.opengauss.ograc.exporter.config;

import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.Reader;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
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
  private static final int DEFAULT_QUERY_TIMEOUT_SECONDS = 5;
  private static final int MAX_QUERY_TIMEOUT_SECONDS = Integer.MAX_VALUE / 1000;
  private static final String DEFAULT_DRIVER_CLASS = "org.opengauss.Driver";
  private static final Pattern PROM_LABEL_NAME = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_]*");
  private final JSONObject m_json;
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
    m_logger = _logger;
    m_file = _file;
    try (Reader reader = new FileReader(_file)) {
      JSONParser parser = new JSONParser();
      m_json = (JSONObject) parser.parse(reader);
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
      Object intervalObj = query.get("interval");
      if (null == intervalObj) {
        m_logger.printfln_verbose("INFO: No interval found for query '%s' in config file %s", sql, m_file.getAbsolutePath());
        intervalObj = (long)Integer.MAX_VALUE;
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

      final long interval = (long) intervalObj;
      LabelArrays labels = buildQueryLabels(query);
      String[] sqlLabelCols = parseSqlLabelColumns(query);
      String[] valueCols = parseValueColumns(query);
      int timeout = timeoutSeconds(query, defaultTimeout, "query " + uniqueName);
      ret.add(new QueryDefinition(uniqueName, isMultiRow, sql, interval, timeout, isIncludeHostname, gaugePrefix, labels.names, labels.values,
          sqlLabelCols, valueCols));
    }
    return ret;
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

    String envHostname = System.getenv("OGRAC_HOSTNAME");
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

    String envPassword = System.getenv("OGRAC_PASSWORD");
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
    String envUsername = System.getenv("OGRAC_USER");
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
    String portEnv = System.getenv("OGRAC_EXPORTER_PORT");
    if (StringUtils.isEmpty(portEnv)) {
      portEnv = System.getenv("PORT");
    }
    if (StringUtils.isNonEmpty(portEnv)) {
      try {
        return Integer.parseInt(portEnv);
      } catch (NumberFormatException e) {
        _logger.printfln_warn("Invalid exporter port in environment variable: " + portEnv);
      }
    }
    String portProp = System.getProperty("ogracexporter.port", "");
    if (StringUtils.isNonEmpty(portProp)) {
      try {
        return Integer.parseInt(portProp);
      } catch (NumberFormatException e) {
        _logger.printfln_warn("Invalid port number in 'ogracexporter.port' property: " + portProp);
      }
    }
    Object val = m_json.get("port");
    try {
      return ((Number) val).intValue();
    } catch (Exception e) {
      _logger.printfln_err("Unable to use default port. Falling back to tool default");
      return DEFAULT_PORT;
    }
  }

  public String getDriverUrl() {
    if (StringUtils.isNonEmpty(m_driverUrl)) {
      return m_driverUrl;
    }
    String envJdbcUrl = System.getenv("OGRAC_JDBC_URL");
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
    String envDriverClass = System.getenv("OGRAC_DRIVER_CLASS");
    if (StringUtils.isNonEmpty(envDriverClass)) {
      return m_driverClass = envDriverClass;
    }
    Object val = m_json.get("driver_class");
    if (null == val) {
      return m_driverClass = DEFAULT_DRIVER_CLASS;
    }
    return m_driverClass = val.toString();
  }
}
