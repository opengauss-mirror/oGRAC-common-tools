#!/usr/bin/env python3
# Purpose: local longrun monitoring. Required: explicit CLI scope and DB login environment.
# Side effects: private output files; optional log copy and bounded gstack attach. No mail.
import argparse
import datetime
import json
import math
import os
from pathlib import Path
import re
import shutil
import subprocess
import time


def run(argv, timeout):
    try:
        p = subprocess.run(argv, capture_output=True, text=True, timeout=timeout)
        return p.returncode, p.stdout + p.stderr
    except (OSError, subprocess.TimeoutExpired):
        return 1, 'Command unavailable or timed out'


def cms_issues(output, nodes):
    rows = {}
    for line in output.splitlines():
        cols = line.split()
        if len(cols) >= 3 and cols[1].lower() in ('db', 'dss'):
            key = (cols[0], cols[1].lower())
            if key in rows:
                return ['CMS duplicate resource row']
            rows[key] = cols[2].upper()
    return ['CMS {} {}: {}'.format(n, r, rows.get((n, r), 'MISSING'))
            for n in nodes for r in ('db', 'dss')
            if rows.get((n, r)) not in ('ONLINE', 'NORMAL')]


def dss_issues(output, threshold):
    values = []
    for line in output.splitlines():
        if re.match(r'^\s*vg\S*\s', line, re.I):
            match = re.search(r'(\d+(?:\.\d+)?)%\s*$', line)
            if not match:
                return ['DSS usage UNKNOWN: unsupported VG row']
            values.append(float(match[1]))
    if not values:
        return ['DSS usage UNKNOWN: no VG rows']
    if any(v > 100 for v in values):
        return ['DSS usage UNKNOWN: invalid percentage']
    return ['DSS usage >= threshold'] if max(values) >= threshold else []


def verify_pid(pid, exe):
    proc = Path('/proc') / str(pid)
    if proc.stat().st_uid != os.getuid() or (proc / 'exe').resolve() != exe.resolve():
        raise ValueError('PID owner/executable mismatch')
    return proc


def memory(proc):
    data = {}
    for name in ('status', 'smaps_rollup', 'numa_maps'):
        data[name] = (proc / name).read_text()
    data['system'] = Path('/proc/meminfo').read_text()
    # Keep raw numa_maps: page sizes may differ by mapping; do not assume 64 KiB.
    return data


def main():
    p = argparse.ArgumentParser(description='Local oGRAC monitor; no external notifications')
    p.add_argument('--nodes', required=True)
    p.add_argument('--fs', action='append', required=True)
    p.add_argument('--out', type=Path, required=True)
    p.add_argument('--interval', type=float, default=60)
    p.add_argument('--count', type=int, default=0)
    p.add_argument('--timeout', type=float, default=20)
    p.add_argument('--min-free-gb', type=float, default=100)
    p.add_argument('--dss-percent', type=float, default=80)
    p.add_argument('--log-dir', type=Path)
    p.add_argument('--backup-on-abnormal', action='store_true')
    p.add_argument('--pid', type=int)
    p.add_argument('--exe', type=Path)
    p.add_argument('--stack-every', type=float, default=0)
    a = p.parse_args()
    nodes = a.nodes.split(',')
    if (any(not n.isdigit() for n in nodes) or len(set(nodes)) != len(nodes)
            or a.count < 0 or bool(a.pid) != bool(a.exe)
            or (a.stack_every and not a.pid)
            or (a.backup_on_abnormal and not a.log_dir)):
        p.error('invalid scope or missing paired options')
    if any(not math.isfinite(v) or v <= 0 for v in
           (a.interval, a.timeout, a.min_free_gb, a.dss_percent)) or not 0 < a.dss_percent <= 100:
        p.error('interval, timeout and thresholds must be positive finite values')
    if not math.isfinite(a.stack_every) or a.stack_every < 0:
        p.error('stack interval must be nonnegative and finite')
    if a.log_dir and (not a.log_dir.is_dir() or (a.out.resolve() == a.log_dir.resolve() or a.log_dir.resolve() in a.out.resolve().parents)):
        p.error('log directory must exist and must not contain output')
    os.umask(0o077)
    a.out.mkdir(parents=True, exist_ok=False)
    failed, backed_up, round_no, last_stack = False, False, 0, float('-inf')
    while a.count == 0 or round_no < a.count:
        stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S.%fZ')
        rc, cms = run(['cms', 'stat', '-res'], a.timeout)
        resource_issues = ['CMS command failed'] if rc else cms_issues(cms, nodes)
        rc, dss = run(['dsscmd', 'lsvg', '-m', 'G'], a.timeout)
        issues = resource_issues + (['DSS command failed'] if rc else dss_issues(dss, a.dss_percent))
        for fs in a.fs:
            try:
                if shutil.disk_usage(fs).free < a.min_free_gb * 1024 ** 3:
                    issues.append('filesystem low space: ' + fs)
            except OSError:
                issues.append('filesystem unavailable: ' + fs)
        if a.pid:
            try:
                proc = verify_pid(a.pid, a.exe)
                (a.out / ('memory-' + stamp + '.json')).write_text(json.dumps(memory(proc)))
                if a.stack_every and time.monotonic() - last_stack >= a.stack_every:
                    verify_pid(a.pid, a.exe)
                    rc, stack = run(['gstack', str(a.pid)], a.timeout)
                    (a.out / ('stack-' + stamp + '.log')).write_text(stack)
                    last_stack = time.monotonic()
                    if rc:
                        issues.append('gstack failed or timed out')
            except (OSError, ValueError):
                issues.append('process scope invalid or memory unavailable')
        if resource_issues and a.backup_on_abnormal and not backed_up:
            backed_up = True
            try:
                shutil.copytree(a.log_dir, a.out / ('logs-' + stamp), symlinks=True)
            except (OSError, shutil.Error):
                issues.append('log backup failed; partial evidence retained')
        event = dict(time=stamp, issues=issues, cms=cms, dss=dss)
        with (a.out / 'events.jsonl').open('a', encoding='utf-8') as f:
            f.write(json.dumps(event, ensure_ascii=False) + '\n')
        print(json.dumps(dict(time=stamp, issues=issues)), flush=True)
        failed |= bool(issues)
        round_no += 1
        if a.count == 0 or round_no < a.count:
            time.sleep(a.interval)
    return int(failed)


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except KeyboardInterrupt:
        raise SystemExit(130)
    except (OSError, ValueError):
        print('ERROR: invalid environment or output directory')
        raise SystemExit(2)
