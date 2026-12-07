#!/usr/bin/env bash
# Run the og_regress smoke suite (28 cases) for a single-node build.
# The runner installs the database, executes the cases, then uninstalls.
#
# Usage: bash run_smoke.sh
# Environment:
#   SRC        oGRAC source tree (default: $HOME/oGRAC), must be named oGRAC
#   DATA_ROOT  regression data dir (default: /home/regress/ograc_data), must be empty
#   LOG_FILE   captured output (default: /tmp/ograc-smoke-<timestamp>.log)
# Destructive: CI/build/script/run_ograc_test.sh creates or reuses user
# ogracdba, chowns the source parent, rewrites /etc/maven/settings.xml and
# /root/.bashrc, and remounts /dev/shm with 10 GB.

set -euo pipefail

SRC=${SRC:-$HOME/oGRAC}
DATA_ROOT=${DATA_ROOT:-/home/regress/ograc_data}
LOG_FILE=${LOG_FILE:-/tmp/ograc-smoke-$(date +%Y%m%d-%H%M%S).log}

[[ "$(id -u)" -eq 0 ]] || { echo "must run as root" >&2; exit 1; }
[[ -d "$SRC/build" ]] || { echo "missing $SRC/build" >&2; exit 1; }
if [[ "$(basename "$SRC")" != "oGRAC" ]]; then
    echo "warning: source dir should be named oGRAC for the smoke runner" >&2
fi
if [[ -d "$DATA_ROOT" && -n "$(ls -A "$DATA_ROOT" 2>/dev/null)" ]]; then
    echo "$DATA_ROOT is not empty; run scripts/cleanup.sh --yes first" >&2
    exit 1
fi

cd "$SRC"
[[ -d output ]] && chmod -R 777 output
[[ -d pkg/test/og_regress ]] || { echo "missing pkg/test/og_regress" >&2; exit 1; }
chmod -R 777 pkg/test/og_regress
if [[ -d CI ]]; then
    find CI -name '*.sh' -exec chmod +x {} +
fi

echo "log: $LOG_FILE"
set +e
OGSQL_SSL_QUIET=TRUE bash CI/build/script/run_ograc_test.sh smoke 2>&1 | tee "$LOG_FILE"
rc=${PIPESTATUS[0]}
set -e
echo "runner rc=$rc"

RESULT="$SRC/regress_output/test_result.txt"
if [[ -f "$RESULT" ]]; then
    echo "result: $(cat "$RESULT")"
    if ! grep -q 'Test Result: Success' "$RESULT"; then
        rc=1
    fi
else
    echo "missing $RESULT" >&2
    rc=1
fi
echo "cases: $SRC/pkg/test/og_regress/results/og_schedule_smoke.log"
echo "diffs: $SRC/pkg/test/og_regress/results/"
exit "$rc"
