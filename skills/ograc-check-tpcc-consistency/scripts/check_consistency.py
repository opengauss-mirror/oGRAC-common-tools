#!/usr/bin/env python3
# Purpose: local read-only TPCC relationship checks. Required: schema, output, DB OS login.
# Side effects: private evidence files only. Uses local OS authentication; no password arguments.
import argparse
import json
import math
import os
from pathlib import Path
import re
import subprocess


def classify(rc, output, expected=1):
    if rc != 0 or re.search(r'OG-\d+|\bERROR\b', output, re.I):
        return 'ERROR'
    counts = re.findall(r'\b(\d+)\s+rows? fetched\b', output, re.I)
    if len(counts) != expected or 'CHECK_FINISHED' not in output:
        return 'ERROR'
    return 'FAIL' if any(int(n) for n in counts) else 'PASS'


def main():
    p = argparse.ArgumentParser(description='Read-only local TPCC relationship checks')
    p.add_argument('--schema', required=True)
    p.add_argument('--out', type=Path, required=True)
    p.add_argument('--timeout', type=float, default=300)
    a = p.parse_args()
    if not re.fullmatch(r'[A-Za-z][A-Za-z0-9_]*', a.schema):
        p.error('schema must be an unquoted SQL identifier')
    if not math.isfinite(a.timeout) or a.timeout <= 0:
        p.error('timeout must be positive and finite')
    sql_dir = Path(__file__).resolve().parent / 'sql'
    names = ['condition' + str(i) for i in range(1, 12)]
    # Validate every resource before invoking the database.
    queries = [(name, (sql_dir / (name + '.sql')).read_text(encoding='utf-8')) for name in names]
    os.umask(0o077)
    a.out.mkdir(parents=True, exist_ok=False)
    results = []
    for name, sql in queries:
        sql = re.sub(r'\bbmsql_\w+\b', lambda m: a.schema.upper() + '.' + m[0], sql, flags=re.I)
        query = a.out / (name + '.sql')
        query.write_text(sql + '\nPROMPT CHECK_FINISHED\nEXIT;\n', encoding='utf-8')
        try:
            proc = subprocess.run(['ogsql', '/', 'as', 'sysdba', '-q', '-f', str(query)],
                                  capture_output=True, text=True, timeout=a.timeout)
            output = proc.stdout + proc.stderr
            status = classify(proc.returncode, output)
        except subprocess.TimeoutExpired:
            output, status = 'Query timed out; completion not established', 'ERROR'
        except OSError:
            output, status = 'ogsql unavailable', 'ERROR'
        (a.out / (name + '.log')).write_text(output, encoding='utf-8')
        results.append(dict(check=name, status=status))
        # Preserve progress even if interrupted during a later query.
        (a.out / 'summary.json').write_text(json.dumps(dict(
            completed=len(results) == len(queries), results=results), indent=2), encoding='utf-8')
        print(name + ': ' + status, flush=True)
    return int(any(r['status'] != 'PASS' for r in results))


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except KeyboardInterrupt:
        raise SystemExit(130)
    except (OSError, ValueError):
        print('ERROR: invalid resources or output directory')
        raise SystemExit(2)
