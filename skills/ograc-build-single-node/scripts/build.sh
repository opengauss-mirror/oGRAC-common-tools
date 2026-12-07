#!/usr/bin/env bash
# Build oGRAC from source. Long-running: run it as a background task.
#
# Usage: bash build.sh [pkg-test|release|debug]
#   pkg-test  main binaries + install package + og_regress (recommended)
#   release   main binaries + install package only (no og_regress)
#   debug     release build with USE_PROTECT_VM=OFF
# Default: pkg-test.
#
# Environment:
#   SRC      oGRAC source tree (default: $HOME/oGRAC)
#   LOG_DIR  build log directory (default: $SRC/output/logs)
# Side effect: debug mode rewrites USE_PROTECT_VM in $SRC/build/Makefile.sh.

set -euo pipefail

SRC=${SRC:-$HOME/oGRAC}
MODE=${1:-pkg-test}
LOG_DIR=${LOG_DIR:-$SRC/output/logs}

case "$MODE" in
    pkg-test|release|debug) ;;
    *) echo "usage: $0 [pkg-test|release|debug]" >&2; exit 2 ;;
esac

[[ -d "$SRC/build" ]] || { echo "missing $SRC/build" >&2; exit 1; }
mkdir -p "$LOG_DIR"
LOG="$LOG_DIR/build-$MODE-$(date +%Y%m%d-%H%M%S).log"

cd "$SRC/build"
echo "source: $SRC"
echo "mode  : $MODE"
echo "log   : $LOG"
echo "start : $(date '+%F %T')"

set +e
(
    set -e
    sh local_install.sh prepare
    if [[ "$MODE" == "debug" ]]; then
        sed -i 's/USE_PROTECT_VM=ON/USE_PROTECT_VM=OFF/g' Makefile.sh
    fi
    if [[ "$MODE" == "pkg-test" ]]; then
        sh Makefile.sh make_ograc_pkg_test
    else
        sh local_install.sh compile -b "$MODE"
    fi
) 2>&1 | tee "$LOG"
rc=${PIPESTATUS[0]}
set -e

echo "finish: $(date '+%F %T') rc=$rc"
if [[ $rc -ne 0 ]]; then
    echo "build failed, see $LOG" >&2
    exit "$rc"
fi
for f in "$SRC/output/bin/ogracd" "$SRC/output/bin/cms" "$SRC/output/bin/ogsql"; do
    if [[ -f "$f" ]]; then
        echo "ok: $f"
    else
        echo "missing: $f" >&2
    fi
done
echo "done"
