package org.opengauss.ograc.exporter.metrics;

import java.util.LinkedList;

/** Splits the documented semicolon-space separator outside quoted text and comments. */
final class SqlStatements {
  private SqlStatements() {}

  static LinkedList<String> split(String sql) {
    LinkedList<String> statements = new LinkedList<>();
    int start = 0, blockDepth = 0;
    char quote = 0;
    boolean lineComment = false, hasSql = false;
    for (int i = 0; i < sql.length(); i++) {
      char c = sql.charAt(i);
      char next = i + 1 < sql.length() ? sql.charAt(i + 1) : 0;
      if (lineComment) {
        if (c == '\n' || c == '\r') lineComment = false;
        continue;
      }
      if (blockDepth > 0) {
        if (c == '/' && next == '*') { blockDepth++; i++; }
        else if (c == '*' && next == '/') { blockDepth--; i++; }
        continue;
      }
      if (quote != 0) {
        if (c == quote) {
          if (next == quote) i++; // SQL doubled-quote escape.
          else quote = 0;
        }
        continue;
      }
      if (c == '-' && next == '-') { lineComment = true; i++; }
      else if (c == '/' && next == '*') { blockDepth = 1; i++; }
      else if (c == '\'' || c == '"' || c == '`') { quote = c; hasSql = true; }
      else if (c == ';' && next == ' ') {
        if (hasSql) statements.add(sql.substring(start, i));
        start = i + 2;
        hasSql = false;
        i++;
      } else if (!Character.isWhitespace(c)) {
        hasSql = true;
      }
    }
    if (hasSql) statements.add(sql.substring(start));
    // Leave invalid/comment-only SQL to JDBC, preserving query-level failure handling.
    if (statements.isEmpty()) statements.add(sql);
    return statements;
  }
}
