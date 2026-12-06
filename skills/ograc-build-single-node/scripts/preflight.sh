#!/usr/bin/env bash
# Read-only preflight checks for building oGRAC single-node and running the
# og_regress smoke suite. No system changes.
#
# Usage: bash preflight.sh
# Environment:
#   SRC        oGRAC source tree (default: $HOME/oGRAC)
#   DATA_ROOT  regression data dir (default: /home/regress/ograc_data)
# Exit code: number of FAIL items (0 = ready to build).

set -uo pipefail

SRC=${SRC:-$HOME/oGRAC}
DATA_ROOT=${DATA_ROOT:-/home/regress/ograc_data}
MIN_MEM_GB=16
MIN_DISK_GB=50
MIN_BISON=3.6.4

fails=0
warns=0
ok()      { printf '[OK]   %s\n' "$*"; }
warn()    { printf '[WARN] %s\n' "$*"; warns=$((warns + 1)); }
bad()     { printf '[FAIL] %s\n' "$*"; fails=$((fails + 1)); }
section() { printf '\n== %s ==\n' "$*"; }

version_ge() {
    local actual=$1 required=$2
    [[ "$(printf '%s\n%s\n' "$required" "$actual" | sort -V | head -1)" == "$required" ]]
}

section "用户与系统"
if [[ "$(id -u)" -eq 0 ]]; then
    ok "当前用户为 root"
else
    bad "需要 root 执行编译、安装与 smoke"
fi
if [[ -r /etc/os-release ]]; then
    # shellcheck disable=SC1091
    . /etc/os-release
    case "${ID:-}" in
        openEuler) ok "OS: ${PRETTY_NAME:-openEuler}" ;;
        *) warn "OS: ${PRETTY_NAME:-unknown}；官方支持 openEuler 20.03/22.03/24.03" ;;
    esac
else
    warn "无法读取 /etc/os-release"
fi
case "${LANG:-}" in
    en_US*|C|POSIX) ok "locale: ${LANG:-}" ;;
    *) warn "locale=${LANG:-unset}；建议 en_US.UTF-8，中文 locale 可能影响启动" ;;
esac

section "资源"
mem_gb=$(awk '/MemTotal/ {printf "%d", $2 / 1024 / 1024}' /proc/meminfo 2>/dev/null || echo 0)
if (( mem_gb >= MIN_MEM_GB )); then
    ok "内存 ${mem_gb} GB"
else
    bad "内存 ${mem_gb} GB < ${MIN_MEM_GB} GB"
fi
if [[ -d /home ]]; then
    disk_gb=$(df -Pk /home | awk 'NR == 2 {printf "%d", $4 / 1024 / 1024}')
    if (( disk_gb >= MIN_DISK_GB )); then
        ok "/home 可用 ${disk_gb} GB"
    else
        bad "/home 可用 ${disk_gb} GB < ${MIN_DISK_GB} GB"
    fi
else
    bad "/home 不存在；安装目录必须在 /home/ 下"
fi

section "依赖"
for cmd in git python3 cmake make flex gcc g++ patch xz unzip; do
    if command -v "$cmd" >/dev/null 2>&1; then
        ok "$cmd: $(command -v "$cmd")"
    else
        warn "未找到 $cmd"
    fi
done
if command -v bison >/dev/null 2>&1; then
    bison_version=$(bison --version | head -1 | awk '{print $NF}')
    if version_ge "$bison_version" "$MIN_BISON"; then
        ok "bison ${bison_version}"
    else
        bad "bison ${bison_version} < ${MIN_BISON}"
    fi
else
    bad "未找到 bison（需 >= ${MIN_BISON}，可执行 build/prepare_bison.sh）"
fi

section "安全策略"
if command -v getenforce >/dev/null 2>&1; then
    [[ "$(getenforce)" == "Disabled" ]] && ok "SELinux 已关闭" || warn "SELinux 未关闭: $(getenforce)"
else
    warn "无 getenforce，跳过 SELinux 检查"
fi
if command -v systemctl >/dev/null 2>&1; then
    if [[ "$(systemctl is-active firewalld 2>/dev/null || true)" == "active" ]]; then
        warn "firewalld 正在运行"
    else
        ok "firewalld 未运行"
    fi
fi

section "源码与数据目录"
if [[ -d "$SRC/.git" ]]; then
    ok "源码树: $SRC"
else
    bad "源码目录不存在或不是 git 仓库: $SRC"
fi
if [[ -d "$SRC" && "$(basename "$SRC")" != "oGRAC" ]]; then
    warn "源码目录名为 $(basename "$SRC")；smoke 脚本按 oGRAC 推断路径，建议改名"
fi
if [[ -d "$SRC/build" ]]; then
    ok "存在 $SRC/build"
else
    bad "缺少 $SRC/build"
fi
if [[ -d "$SRC" ]] && git -C "$SRC" submodule status open_source 2>/dev/null | grep -q .; then
    ok "子模块 open_source 已初始化"
else
    warn "子模块 open_source 可能未初始化: git -C $SRC submodule update --init --depth 1 open_source"
fi
if [[ -d "$DATA_ROOT" ]]; then
    if [[ -z "$(ls -A "$DATA_ROOT" 2>/dev/null)" ]]; then
        ok "$DATA_ROOT 为空"
    else
        bad "$DATA_ROOT 非空；smoke 安装要求该目录为空"
    fi
else
    ok "$DATA_ROOT 尚未创建（脚本会自动创建）"
fi
if pgrep -x ogracd >/dev/null 2>&1 || pgrep -x cms >/dev/null 2>&1; then
    warn "检测到 ogracd/cms 进程；重跑前执行 scripts/cleanup.sh --yes"
else
    ok "无残留 ogracd/cms 进程"
fi

printf '\n结果: %d FAIL, %d WARN\n' "$fails" "$warns"
exit "$fails"
