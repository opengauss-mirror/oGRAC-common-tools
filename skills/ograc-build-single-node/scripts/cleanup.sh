#!/usr/bin/env bash
# Clean up a failed or interrupted smoke run so it can be rerun.
#
# Usage: bash cleanup.sh --yes
# Environment:
#   SRC           oGRAC source tree (default: $HOME/oGRAC)
#   INSTALL_USER  deployment user created by the smoke runner (default: ogracdba)
#   DATA_ROOT     regression data dir (default: /home/regress/ograc_data)
# Destructive: stops this user's ogracd/cms processes, removes regression data
# and $INSTALL_USER/og_regress, and uninstalls the single-node instance.

set -euo pipefail

SRC=${SRC:-$HOME/oGRAC}
INSTALL_USER=${INSTALL_USER:-ogracdba}
DATA_ROOT=${DATA_ROOT:-/home/regress/ograc_data}
USER_HOME=$(getent passwd "$INSTALL_USER" 2>/dev/null | cut -d: -f6 || true)
USER_HOME=${USER_HOME:-/home/$INSTALL_USER}

if [[ ${1:-} != "--yes" ]]; then
    echo "refusing to clean without --yes" >&2
    echo "will stop ogracd/cms of '$INSTALL_USER', remove $DATA_ROOT/* and $USER_HOME/og_regress" >&2
    exit 2
fi
[[ "$(id -u)" -eq 0 ]] || { echo "must run as root" >&2; exit 1; }

# Only touch processes owned by the smoke test user.
mapfile -t pids < <(
    {
        pgrep -u "$INSTALL_USER" -x ogracd 2>/dev/null || true
        pgrep -u "$INSTALL_USER" -x cms 2>/dev/null || true
    } | sort -u
)
if [[ ${#pids[@]} -gt 0 ]]; then
    echo "kill: ${pids[*]}"
    kill -9 "${pids[@]}" 2>/dev/null || true
else
    echo "no ogracd/cms process owned by $INSTALL_USER"
fi

rm -rf "$USER_HOME/og_regress"
if [[ -d "$DATA_ROOT" ]]; then
    find "$DATA_ROOT" -mindepth 1 -delete
fi
if [[ -f "$SRC/pkg/install/install.py" ]]; then
    chown root:root "$SRC/pkg/install/install.py"
fi
if [[ -f "$USER_HOME/.bashrc" ]]; then
    sed -i '/OGDB/d; /og_regress/d; /ograc_data/d' "$USER_HOME/.bashrc"
fi

if id "$INSTALL_USER" >/dev/null 2>&1 && [[ -f "$SRC/build/local_install.sh" ]]; then
    if ! ( cd "$SRC" && sh build/local_install.sh clean -u "$INSTALL_USER" ); then
        echo "local_install.sh clean failed; check ownership of $USER_HOME/logs" >&2
    fi
fi
echo "cleanup done"
