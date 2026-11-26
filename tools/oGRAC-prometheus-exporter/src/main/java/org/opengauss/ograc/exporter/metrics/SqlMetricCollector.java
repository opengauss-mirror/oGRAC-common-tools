package org.opengauss.ograc.exporter.metrics;

import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

import com.github.theprez.jcmdutils.AppLogger;
import com.github.theprez.jcmdutils.StringUtils;

import io.prometheus.client.CollectorRegistry;
import io.prometheus.client.Gauge;
import org.opengauss.ograc.exporter.config.ExporterSettings;
import org.opengauss.ograc.exporter.db.JdbcConnectionProvider;
import org.opengauss.ograc.exporter.db.QueryDeadline;

public class SqlMetricCollector implements MetricCollector {
  private static final Pattern PROM_LABEL_NAME = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_]*");

  private final Object m_requestLock = new ReentrantLock();
  private final String m_sql;
  private final ExporterHealth.Query health;
  private boolean initialized;

  private final long m_interval;
  private final int timeoutSeconds;

  private PreparedStatement m_statement = null;

  private Map<String, Gauge> m_gauges = new HashMap<String, Gauge>();
  private volatile long m_lastSuccessTs = 0;
  private final AppLogger m_logger;
  private final Thread m_sqlThread;
  private final CollectorRegistry m_registry;
  private boolean m_includeHostname;
  private String m_gaugePrefix;
  private boolean m_isMultiRow;
  private final ExporterSettings m_config;
  private JdbcConnectionProvider m_connMan;
  private final LinkedList<String> m_prepSql;

  /** Static labels from config (names align with first part of m_promLabelNames) */
  private final String[] m_staticLabelValues;
  private final int m_staticLabelCount;

  /** Full Prometheus label name list passed to Gauge.labelNames */
  private String[] m_promLabelNames;

  /** When true, read every row and set labels from SQL columns */
  private boolean m_sqlRowLabelMode;
  /** multi_row legacy or SQL row labels */
  private boolean m_scanAllRows;

  /** 1-based JDBC column indices for each configured sql label column, in config order */
  private int[] m_sqlLabelJdbcIndices;

  /**
   * When non-null, only these 1-based JDBC column indices are gauges; JDBC type is ignored.
   * When null, numeric columns are inferred from {@link ResultSetMetaData}.
   */
  private int[] m_explicitValueJdbcIndices;
  private final String[] staticNames;
  private final String[] sqlLabelCols;
  private final String[] valueCols;

  public SqlMetricCollector(AppLogger _logger, CollectorRegistry _registry, ExporterSettings _config,
      JdbcConnectionProvider _connMan, ExporterHealth.Query health,
      long _interval, int timeoutSeconds,
      boolean _isMultiRow,
      String _sql, boolean _includeHostname, String _gaugePrefix,
      String[] _staticLabelNames, String[] _staticLabelValues,
      String[] _sqlLabelColumns, String[] _valueColumns) {
    m_logger = _logger;
    m_prepSql = new LinkedList<String>(Arrays.asList(_sql.split("; ")));
    m_sql = m_prepSql.removeLast();

    m_interval = _interval;
    this.timeoutSeconds = timeoutSeconds;
    m_registry = _registry;
    m_includeHostname = _includeHostname;
    m_gaugePrefix = _gaugePrefix;
    m_isMultiRow = _isMultiRow;
    m_config = _config;
    m_connMan = _connMan;
    this.health = health;
    m_sqlThread = new Thread(() -> {
      while (!Thread.currentThread().isInterrupted()) {
        try {
          gatherData();
          Thread.sleep(1000 * m_interval);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    }, "ograc-sql-collector");
    m_sqlThread.setDaemon(true);

    staticNames = _staticLabelNames == null ? new String[0]
        : Arrays.copyOf(_staticLabelNames, _staticLabelNames.length);
    m_staticLabelValues = _staticLabelValues == null || _staticLabelValues.length != staticNames.length
        ? new String[staticNames.length]
        : Arrays.copyOf(_staticLabelValues, _staticLabelValues.length);
    m_staticLabelCount = staticNames.length;

    sqlLabelCols = _sqlLabelColumns == null ? new String[0]
        : Arrays.copyOf(_sqlLabelColumns, _sqlLabelColumns.length);
    valueCols = _valueColumns == null ? new String[0]
        : Arrays.copyOf(_valueColumns, _valueColumns.length);

  }

  public void start() {
    m_sqlThread.start();
  }

  public void stop() {
    m_sqlThread.interrupt();
  }

  private void initializeColumns(ResultSetMetaData metadata) throws SQLException {
    int columnCount = metadata.getColumnCount();

    if (valueCols.length > 0) {
      m_explicitValueJdbcIndices = resolveValueColumnIndicesUnique(metadata, columnCount, valueCols);
      Set<Integer> valueIdxSet = new HashSet<>();
      for (int v : m_explicitValueJdbcIndices) {
        valueIdxSet.add(v);
      }
      LinkedList<Integer> labelOrder = new LinkedList<>();
      for (int i = 1; i <= columnCount; i++) {
        if (!valueIdxSet.contains(i)) {
          labelOrder.add(i);
        }
      }
      m_sqlLabelJdbcIndices = new int[labelOrder.size()];
      int p = 0;
      for (Integer idx : labelOrder) {
        m_sqlLabelJdbcIndices[p++] = idx;
      }
      m_sqlRowLabelMode = m_sqlLabelJdbcIndices.length > 0;
      m_scanAllRows = m_isMultiRow || m_sqlRowLabelMode;

      if (m_sqlRowLabelMode) {
        Set<String> usedPromNames = new HashSet<>(Arrays.asList(staticNames));
        LinkedList<String> promNames = new LinkedList<>(Arrays.asList(staticNames));
        for (int idx : m_sqlLabelJdbcIndices) {
          String prom = uniquePrometheusLabelName(metadata, idx, usedPromNames);
          promNames.add(prom);
        }
        m_promLabelNames = promNames.toArray(new String[0]);
      } else {
        m_promLabelNames = staticNames;
      }

      for (int idx : m_explicitValueJdbcIndices) {
        String columnName = metadata.getColumnName(idx);
        String columnLabel = metadata.getColumnLabel(idx);
        String columnTypeStr = metadata.getColumnTypeName(idx);
        String gaugeName = getGaugeName(columnName, null);
        m_logger.printfln_verbose(
            "registering collector: column %s of type %s (gauge name '%s') [value_columns; rest are labels]",
            columnName, columnTypeStr, gaugeName);
        getGauge(gaugeName, columnLabel);
      }
      if (m_gauges.isEmpty()) {
        m_logger.println_warn("No value columns registered for SQL: " + m_sql);
      }
    } else if (sqlLabelCols.length > 0) {
      m_explicitValueJdbcIndices = null;
      m_sqlLabelJdbcIndices = new int[sqlLabelCols.length];
      Set<String> usedPromNames = new HashSet<>(Arrays.asList(staticNames));
      LinkedList<String> promNames = new LinkedList<>(Arrays.asList(staticNames));
      for (int k = 0; k < sqlLabelCols.length; k++) {
        Integer idx = findColumnIndex(metadata, columnCount, sqlLabelCols[k]);
        if (idx == null) {
          throw new SQLException("label_columns: no column matching '" + sqlLabelCols[k] + "' in query metadata");
        }
        m_sqlLabelJdbcIndices[k] = idx;
        String prom = uniquePrometheusLabelName(metadata, idx, usedPromNames);
        promNames.add(prom);
      }
      m_promLabelNames = promNames.toArray(new String[0]);
      m_sqlRowLabelMode = true;
      m_scanAllRows = m_isMultiRow || m_sqlRowLabelMode;

      Set<Integer> labelIdxSet = new HashSet<>();
      for (int j : m_sqlLabelJdbcIndices) {
        labelIdxSet.add(j);
      }
      for (int i = 1; i <= columnCount; i++) {
        if (labelIdxSet.contains(i)) {
          continue;
        }
        if (!isResultColumnNumeric(metadata, i)) {
          continue;
        }
        String columnName = metadata.getColumnName(i);
        String columnLabel = metadata.getColumnLabel(i);
        String columnTypeStr = metadata.getColumnTypeName(i);
        String gaugeName = getGaugeName(columnName, null);
        m_logger.printfln_verbose("registering collector: column %s of type %s (gauge name '%s')", columnName,
            columnTypeStr, gaugeName);
        getGauge(gaugeName, columnLabel);
      }
      if (m_gauges.isEmpty()) {
        m_logger.println_warn("No numeric value columns for SQL (after excluding label_columns): " + m_sql);
      }
    } else {
      m_sqlLabelJdbcIndices = new int[0];
      m_explicitValueJdbcIndices = null;
      m_promLabelNames = staticNames;
      m_sqlRowLabelMode = false;
      m_scanAllRows = m_isMultiRow;

      if (!m_isMultiRow) {
        for (int i = 1; i <= columnCount; i++) {
          String columnName = metadata.getColumnName(i);
          String columnTypeStr = metadata.getColumnTypeName(i);
          String columnLabel = metadata.getColumnLabel(i);
          if (!isResultColumnNumeric(metadata, i)) {
            continue;
          }
          String gaugeName = getGaugeName(columnName, null);
          m_logger.printfln_verbose("registering collector: column %s of type %s (gauge name '%s')", columnName,
              columnTypeStr, gaugeName);
          getGauge(gaugeName, columnLabel);
        }
        if (m_gauges.isEmpty()) {
          m_logger.println_warn("No numeric data for SQL: " + m_sql);
          return;
        }
      }
    }

    
  }

  private static Integer findColumnIndex(ResultSetMetaData _meta, int _columnCount, String _wanted)
      throws SQLException {
    for (int i = 1; i <= _columnCount; i++) {
      String label = _meta.getColumnLabel(i);
      String name = _meta.getColumnName(i);
      if (_wanted.equalsIgnoreCase(label) || _wanted.equalsIgnoreCase(name)) {
        return i;
      }
    }
    return null;
  }

  /** Resolves {@code value_columns} to unique 1-based JDBC indices, preserving first-seen order. */
  private static int[] resolveValueColumnIndicesUnique(ResultSetMetaData _meta, int _columnCount, String[] _valueCols)
      throws SQLException {
    LinkedHashSet<Integer> seen = new LinkedHashSet<>();
    for (String vc : _valueCols) {
      Integer idx = findColumnIndex(_meta, _columnCount, vc);
      if (idx == null) {
        throw new SQLException("value_columns: no column matching '" + vc + "' in query metadata");
      }
      seen.add(idx);
    }
    int[] out = new int[seen.size()];
    int p = 0;
    for (Integer i : seen) {
      out[p++] = i;
    }
    return out;
  }

  private boolean isValueColumnIndex(ResultSetMetaData _meta, int _columnIndex) throws SQLException {
    if (m_explicitValueJdbcIndices != null) {
      for (int j : m_explicitValueJdbcIndices) {
        if (j == _columnIndex) {
          return true;
        }
      }
      return false;
    }
    return isResultColumnNumeric(_meta, _columnIndex);
  }

  private static String uniquePrometheusLabelName(ResultSetMetaData _meta, int _colIdx, Set<String> _used)
      throws SQLException {
    String base = sanitizePrometheusLabelName(_meta.getColumnLabel(_colIdx));
    if (base.isEmpty()) {
      base = sanitizePrometheusLabelName(_meta.getColumnName(_colIdx));
    }
    if (base.isEmpty() || !isValidPrometheusLabelName(base)) {
      base = "col_" + _colIdx;
    }
    String candidate = base;
    int n = 0;
    while (_used.contains(candidate)) {
      candidate = base + "_" + (++n);
    }
    _used.add(candidate);
    return candidate;
  }

  private static String sanitizePrometheusLabelName(String _raw) {
    if (_raw == null) {
      return "";
    }
    return _raw.replaceAll("[^_a-zA-Z0-9]", "_").replaceAll("^[^a-zA-Z_]+", "");
  }

  private static boolean isValidPrometheusLabelName(String _n) {
    return _n != null && !_n.isEmpty() && !_n.startsWith("__") && PROM_LABEL_NAME.matcher(_n).matches();
  }

  private static String sanitizeLabelValue(String _v) {
    if (_v == null) {
      return "";
    }
    return _v.replace('\n', ' ').replace('\r', ' ').trim();
  }

  private Gauge getGauge(String _gaugeName, final String _help) {
    Gauge gauge = m_gauges.get(_gaugeName);
    if (null != gauge) {
      return gauge;
    }
    m_logger.printfln_verbose("registering gauge: %s", _gaugeName);
    Gauge.Builder builder = Gauge.build().name(_gaugeName).help(_help);
    if (m_promLabelNames.length > 0) {
      builder.labelNames(m_promLabelNames);
    }
    Gauge ret = builder.register(m_registry);
    m_gauges.put(_gaugeName, ret);
    return ret;
  }

  private String getGaugeName(String _columnName, String _rowName) {
    String ret = "";
    if (m_includeHostname) {
      ret += m_config.getHostNameForDisplay().replaceAll("\\..*", "") + "__";
    }
    if (StringUtils.isNonEmpty(m_gaugePrefix)) {
      ret += m_gaugePrefix + "__";
    }
    if (StringUtils.isNonEmpty(_rowName)) {
      ret += _rowName + "__";
    }
    ret += _columnName;
    return ret.replaceAll("[^_A-Za-z0-9]", "");
  }

  private void gatherData() {
    synchronized (m_requestLock) {
      long started = System.nanoTime();
      m_logger.println_verbose("gathering metrics..." + m_sql);
      boolean succeeded = false;
      try {
        QueryDeadline deadline = new QueryDeadline(m_connMan.getConnection(), timeoutSeconds);
        try (QueryDeadline ignored = deadline) {
          for (String stmt : m_prepSql) {
            try (Statement s = m_connMan.getConnection().createStatement()) {
              deadline.applyTo(s);
              s.executeQuery(stmt);
            }
          }
          collectResult(deadline);
        } catch (SQLException e) {
          throw deadline.translate(e);
        }
        m_lastSuccessTs = System.currentTimeMillis();
        succeeded = true;
      } catch (Exception e) {
        m_logger.println_err("ERROR!! ABORTING COLLECTION!! Cause: " + e.getLocalizedMessage());
        m_logger.exception(e);
        if (e instanceof SQLException || e instanceof IOException) {
          m_statement = null;
          m_connMan.discardConnection();
        }
        for (Gauge gauge : m_gauges.values()) {
          m_registry.unregister(gauge);
        }
        m_gauges.clear();
        initialized = false;
      } finally {
        health.record(succeeded, m_lastSuccessTs, System.nanoTime() - started);
      }
    }
  }

  private void collectResult(QueryDeadline deadline) throws SQLException, IOException {
    PreparedStatement statement = getStatement();
    deadline.applyTo(statement);
    try (ResultSet rs = statement.executeQuery()) {
      ResultSetMetaData meta = rs.getMetaData();
      if (!initialized) {
        initializeColumns(meta);
        initialized = true;
      }
      int columnCount = meta.getColumnCount();

      if (m_sqlRowLabelMode) {
        Set<Integer> labelIdxSet = new HashSet<>();
        for (int j : m_sqlLabelJdbcIndices) {
          labelIdxSet.add(j);
        }
        while (rs.next()) {
          String[] fullLabelValues = new String[m_promLabelNames.length];
          System.arraycopy(m_staticLabelValues, 0, fullLabelValues, 0, m_staticLabelCount);
          for (int k = 0; k < m_sqlLabelJdbcIndices.length; k++) {
            int col = m_sqlLabelJdbcIndices[k];
            String cell = rs.getString(col);
            fullLabelValues[m_staticLabelCount + k] = sanitizeLabelValue(cell);
          }
          if (m_explicitValueJdbcIndices != null) {
            for (int idx : m_explicitValueJdbcIndices) {
              String columnName = meta.getColumnName(idx);
              Gauge gauge = m_gauges.get(getGaugeName(columnName, null));
              if (gauge == null) {
                continue;
              }
              Double value = extractNumericCell(rs, idx);
              if (value == null) {
                continue;
              }
              if (m_promLabelNames.length == 0) {
                gauge.set(value);
              } else {
                gauge.labels(fullLabelValues).set(value);
              }
            }
          } else {
            for (int i = 1; i <= columnCount; i++) {
              if (labelIdxSet.contains(i)) {
                continue;
              }
              if (!isResultColumnNumeric(meta, i)) {
                continue;
              }
              String columnName = meta.getColumnName(i);
              Gauge gauge = m_gauges.get(getGaugeName(columnName, null));
              if (gauge == null) {
                continue;
              }
              Double value = extractNumericCell(rs, i);
              if (value == null) {
                continue;
              }
              if (m_promLabelNames.length == 0) {
                gauge.set(value);
              } else {
                gauge.labels(fullLabelValues).set(value);
              }
            }
          }
        }
      } else {
        while (rs.next()) {
          String multiRowName = "";
          for (int i = 1; i <= columnCount; i++) {
            String columnName = meta.getColumnName(i);
            final Gauge gauge;
            if (m_isMultiRow) {
              if (1 == i) {
                multiRowName = rs.getString(i);
                continue;
              }
              if (!isValueColumnIndex(meta, i)) {
                continue;
              }
              String gaugeName = getGaugeName(columnName, multiRowName);
              gauge = getGauge(gaugeName, columnName);
            } else {
              if (!isValueColumnIndex(meta, i)) {
                continue;
              }
              gauge = m_gauges.get(getGaugeName(columnName, null));
              if (null == gauge) {
                continue;
              }
            }
            Double value = extractNumericCell(rs, i);
            if (value == null) {
              m_logger.println_warn("Column " + i + " has no parseable numeric value, skipping");
              continue;
            }

            if (m_promLabelNames.length == 0) {
              gauge.set(value);
            } else {
              gauge.labels(m_staticLabelValues).set(value);
            }
          }
          if (!m_scanAllRows) {
            break;
          }
        }
      }
    }
  }

  private PreparedStatement getStatement() throws SQLException, IOException {
    if (m_statement == null || m_statement.isClosed()) {
      m_statement = m_connMan.getConnection().prepareStatement(m_sql);
    }
    return m_statement;
  }

  public void collectWithin(int _millisTolerance) throws SQLException {
    if (System.currentTimeMillis() - m_lastSuccessTs > _millisTolerance) {
      gatherData();
    }
  }

  /**
   * JDBC {@code getColumnType} codes that are unambiguously numeric.
   */
  private static boolean isJdbcTypeCodeNumeric(int _columnType) {
    switch (_columnType) {
      case java.sql.Types.BIGINT:
      case java.sql.Types.INTEGER:
      case java.sql.Types.DOUBLE:
      case java.sql.Types.FLOAT:
      case java.sql.Types.NUMERIC:
      case java.sql.Types.REAL:
      case java.sql.Types.SMALLINT:
      case java.sql.Types.TINYINT:
      case java.sql.Types.DECIMAL:
        return true;
      default:
        return false;
    }
  }

  /**
   * Some drivers (e.g. openGauss / PostgreSQL family) report aggregates or aliases as
   * {@link java.sql.Types#OTHER} while still returning numeric Java classes; use class and type names as fallback.
   */
  private static boolean isResultColumnNumeric(ResultSetMetaData _meta, int _columnIndex) throws SQLException {
    int jdbcType = _meta.getColumnType(_columnIndex);
    if (isJdbcTypeCodeNumeric(jdbcType)) {
      return true;
    }
    if (jdbcType == java.sql.Types.OTHER || jdbcType == java.sql.Types.JAVA_OBJECT
        || jdbcType == java.sql.Types.DISTINCT) {
      String className = null;
      try {
        className = _meta.getColumnClassName(_columnIndex);
      } catch (SQLException ignored) {
        // some drivers omit class name for OTHER
      }
      if (isNumericJavaClassName(className)) {
        return true;
      }
      return isJdbcTypeNameNumeric(_meta.getColumnTypeName(_columnIndex));
    }
    return false;
  }

  private static boolean isNumericJavaClassName(String _className) {
    if (_className == null || _className.isEmpty()) {
      return false;
    }
    switch (_className) {
      case "java.lang.Byte":
      case "java.lang.Short":
      case "java.lang.Integer":
      case "java.lang.Long":
      case "java.lang.Float":
      case "java.lang.Double":
      case "java.math.BigDecimal":
      case "java.math.BigInteger":
        return true;
      default:
        return false;
    }
  }

  private static String jdbcTypeNameToken(String _typeName) {
    if (_typeName == null) {
      return "";
    }
    String t = _typeName.trim().toLowerCase(Locale.ROOT);
    int paren = t.indexOf('(');
    if (paren > 0) {
      t = t.substring(0, paren).trim();
    }
    int dot = t.lastIndexOf('.');
    if (dot >= 0) {
      t = t.substring(dot + 1);
    }
    return t;
  }

  private static boolean isJdbcTypeNameNumeric(String _typeName) {
    String t = jdbcTypeNameToken(_typeName);
    if (t.isEmpty()) {
      return false;
    }
    switch (t) {
      case "int2":
      case "int4":
      case "int8":
      case "integer":
      case "bigint":
      case "smallint":
      case "tinyint":
      case "numeric":
      case "decimal":
      case "float":
      case "float4":
      case "float8":
      case "double":
      case "double precision":
      case "real":
      case "money":
      case "oid":
      case "number":
        return true;
      default:
        return false;
    }
  }

  /**
   * Reads a numeric value for a column; returns null if the cell cannot be interpreted as a number.
   */
  private static Double extractNumericCell(ResultSet _rs, int _columnIndex) throws SQLException {
    Object obj = _rs.getObject(_columnIndex);
    if (obj == null) {
      return 0.0;
    }
    if (obj instanceof Number) {
      return ((Number) obj).doubleValue();
    }
    if (obj instanceof String) {
      String s = ((String) obj).trim();
      if (s.isEmpty()) {
        return 0.0;
      }
      try {
        return Double.parseDouble(s);
      } catch (NumberFormatException e) {
        return null;
      }
    }
    if (obj instanceof Boolean) {
      return ((Boolean) obj) ? 1.0 : 0.0;
    }
    return null;
  }
}
