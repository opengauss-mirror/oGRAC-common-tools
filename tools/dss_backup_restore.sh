#!/bin/bash

#================================================================
# 脚本名称: dss_backup_restore.sh
# 功能描述: openGauss DSS 裸设备文件备份与恢复工具
# 用法:     ./dss_backup_restore.sh [-j N] [-J M] {backup|restore} [+vg_name]
#================================================================

set -o pipefail

# ======================== 配置区 ========================
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CONFIG_FILE="${SCRIPT_DIR}/dss_mapping.conf"
LOG_FILE="${SCRIPT_DIR}/dss_operation_$(date +%Y%m%d_%H%M%S).log"
DSS_CMD="dsscmd"
# 文件级并行度（同一 VG 内）：-j / PARALLEL_JOBS，默认 4
PARALLEL_JOBS="${PARALLEL_JOBS:-4}"
# VG 级并行度（处理全部 VG 时）：-J / VG_PARALLEL_JOBS，默认 2
VG_PARALLEL_JOBS="${VG_PARALLEL_JOBS:-2}"

# 颜色输出
RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
NC='\033[0m'

# ======================== 函数区 ========================

log() {
    local msg="[$(date '+%Y-%m-%d %H:%M:%S')] $1"
    {
        flock -x 9
        echo -e "$msg" | tee -a "$LOG_FILE"
    } 9>"${LOG_FILE}.lock"
}

check_positive_int() {
    local name=$1
    local value=$2
    if ! [[ "$value" =~ ^[1-9][0-9]*$ ]]; then
        log "${RED}[ERROR] 无效的 ${name}=${value}，必须为正整数${NC}"
        exit 1
    fi
}

check_env() {
    if ! command -v $DSS_CMD &> /dev/null; then
        log "${RED}[ERROR] 未找到命令: $DSS_CMD，请检查环境变量${NC}"
        exit 1
    fi

    if [[ ! -f "$CONFIG_FILE" ]]; then
        log "${RED}[ERROR] 配置文件不存在: $CONFIG_FILE${NC}"
        exit 1
    fi

    check_positive_int "PARALLEL_JOBS" "$PARALLEL_JOBS"
    check_positive_int "VG_PARALLEL_JOBS" "$VG_PARALLEL_JOBS"
}

declare -A VG_MAP
load_config() {
    while IFS=: read -r vg path || [[ -n "$vg" ]]; do
        [[ "$vg" =~ ^#.*$ || -z "$vg" ]] && continue
        vg=$(echo "$vg" | xargs)
        path=$(echo "$path" | xargs)
        VG_MAP["$vg"]="$path"
    done < "$CONFIG_FILE"

    if [[ ${#VG_MAP[@]} -eq 0 ]]; then
        log "${RED}[ERROR] 配置文件中没有有效的映射关系${NC}"
        exit 1
    fi
}

get_file_list() {
    local vg=$1
    local files=()

    local output
    output=$($DSS_CMD ls -p "$vg" 2>&1)
    if [[ $? -ne 0 ]]; then
        log "${RED}[ERROR] 查询 $vg 失败: $output${NC}"
        return 1
    fi

    while read -r line; do
        [[ "$line" =~ ^type ]] && continue
        [[ "$line" =~ ^Succeed ]] && continue
        [[ -z "$line" ]] && continue

        local ftype fname
        ftype=$(echo "$line" | awk '{print $1}')
        fname=$(echo "$line" | awk '{print $6}')

        if [[ "$ftype" == "-" && ! "$fname" =~ ^\. ]]; then
            files+=("$fname")
        fi
    done <<< "$output"

    echo "${files[@]}"
}

# 通用并行槽位等待，max_jobs 为允许的后台任务上限
_wait_for_job_slot() {
    local max_jobs=$1
    while true; do
        local running
        running=$(jobs -rp | wc -l)
        if [[ "$running" -lt "$max_jobs" ]]; then
            break
        fi
        if wait -n 2>/dev/null; then
            :
        else
            sleep 0.2
        fi
    done
}

_collect_parallel_results() {
    local result_dir=$1
    local fail_prefix=${2:-}
    local success=0 fail=0

    for result_file in "$result_dir"/*; do
        [[ -f "$result_file" ]] || continue
        if [[ "$(cat "$result_file")" == "ok" ]]; then
            ((success++))
        else
            ((fail++))
            log "${RED}  [FAIL] ${fail_prefix}$(cat "$result_file")${NC}"
        fi
    done

    rm -rf "$result_dir"
    PARALLEL_SUCCESS=$success
    PARALLEL_FAIL=$fail
}

_backup_one_file() {
    local vg=$1
    local local_dir=$2
    local fname=$3
    local result_file=$4

    log "  [${vg}] 备份文件: $fname"
    if $DSS_CMD cp -s "${vg}/${fname}" -d "${local_dir}/${fname}" >> "$LOG_FILE" 2>&1; then
        echo "ok" > "$result_file"
    else
        echo "备份失败: ${vg}/${fname}" > "$result_file"
    fi
}

_restore_one_file() {
    local vg=$1
    local filepath=$2
    local fname=$3
    local result_file=$4

    log "  [${vg}] 恢复文件: $fname"

    local check_output
    check_output=$($DSS_CMD ls -p "${vg}/${fname}" 2>&1)
    if echo "$check_output" | grep -q "Succeed to ls file info"; then
        log "${YELLOW}  [${vg}] 文件已存在，先删除: ${vg}/${fname}${NC}"
        if ! $DSS_CMD rm -p "${vg}/${fname}" >> "$LOG_FILE" 2>&1; then
            echo "删除旧文件失败: ${vg}/${fname}" > "$result_file"
            return
        fi
    fi

    if $DSS_CMD cp -s "$filepath" -d "${vg}/${fname}" >> "$LOG_FILE" 2>&1; then
        echo "ok" > "$result_file"
    else
        echo "恢复失败: $fname -> ${vg}/${fname}" > "$result_file"
    fi
}

run_parallel_backup() {
    local vg=$1
    shift
    local local_dir=$1
    shift
    local files=("$@")
    local total=${#files[@]}
    local result_dir idx=0
    local pids=()

    result_dir=$(mktemp -d "${SCRIPT_DIR}/.backup_parallel.XXXXXX")
    log "${GREEN}[${vg}] 并行备份 ${total} 个文件，文件并行度: ${PARALLEL_JOBS}${NC}"

    for fname in "${files[@]}"; do
        _wait_for_job_slot "$PARALLEL_JOBS"
        _backup_one_file "$vg" "$local_dir" "$fname" "${result_dir}/${idx}" &
        pids+=($!)
        ((++idx))
    done

    for pid in "${pids[@]}"; do
        wait "$pid" 2>/dev/null || true
    done

    _collect_parallel_results "$result_dir"
}

run_parallel_restore() {
    local vg=$1
    shift
    local filepaths=("$@")
    local total=${#filepaths[@]}
    local result_dir idx=0
    local pids=()

    result_dir=$(mktemp -d "${SCRIPT_DIR}/.restore_parallel.XXXXXX")
    log "${GREEN}[${vg}] 并行恢复 ${total} 个文件，文件并行度: ${PARALLEL_JOBS}${NC}"

    for filepath in "${filepaths[@]}"; do
        local fname
        fname=$(basename "$filepath")
        _wait_for_job_slot "$PARALLEL_JOBS"
        _restore_one_file "$vg" "$filepath" "$fname" "${result_dir}/${idx}" &
        pids+=($!)
        ((++idx))
    done

    for pid in "${pids[@]}"; do
        wait "$pid" 2>/dev/null || true
    done

    _collect_parallel_results "$result_dir"
}

do_backup() {
    local vg=$1
    local local_dir=$2

    log "${GREEN}[BACKUP] 开始备份: $vg -> $local_dir${NC}"

    if [[ -d "$local_dir" ]]; then
        local file_count
        file_count=$(find "$local_dir" -mindepth 1 -maxdepth 1 ! -name '.*' | wc -l)
        if [[ "$file_count" -gt 0 ]]; then
            log "${RED}[ERROR] 本地目录非空，拒绝备份以防止数据覆盖: $local_dir${NC}"
            log "${RED}[ERROR] 请手动清空该目录或修改配置文件指定新的备份路径${NC}"
            return 1
        else
            log "${YELLOW}[INFO] 本地目录已存在但为空，复用该目录: $local_dir${NC}"
        fi
    else
        mkdir -p "$local_dir"
        if [[ $? -ne 0 ]]; then
            log "${RED}[ERROR] 无法创建本地目录: $local_dir${NC}"
            return 1
        fi
        log "${GREEN}[INFO] 已创建本地备份目录: $local_dir${NC}"
    fi

    local file_list
    file_list=$(get_file_list "$vg")
    if [[ -z "$file_list" ]]; then
        log "${YELLOW}[WARN] $vg 下没有需要备份的文件${NC}"
        return 0
    fi

    local files=($file_list)
    run_parallel_backup "$vg" "$local_dir" "${files[@]}"
    local success=$PARALLEL_SUCCESS fail=$PARALLEL_FAIL

    log "${GREEN}[BACKUP] 完成: $vg | 成功: $success, 失败: $fail${NC}"
    [[ "$fail" -eq 0 ]]
}

do_restore() {
    local vg=$1
    local local_dir=$2

    log "${GREEN}[RESTORE] 开始恢复: $local_dir -> $vg${NC}"

    if [[ ! -d "$local_dir" ]]; then
        log "${RED}[ERROR] 本地备份目录不存在: $local_dir${NC}"
        return 1
    fi

    local filepaths=()
    for filepath in "$local_dir"/*; do
        [[ ! -f "$filepath" ]] && continue
        local fname
        fname=$(basename "$filepath")
        [[ "$fname" =~ ^\. ]] && continue
        filepaths+=("$filepath")
    done

    if [[ ${#filepaths[@]} -eq 0 ]]; then
        log "${YELLOW}[WARN] 本地目录中没有可恢复的文件: $local_dir${NC}"
        return 0
    fi

    run_parallel_restore "$vg" "${filepaths[@]}"
    local success=$PARALLEL_SUCCESS fail=$PARALLEL_FAIL

    log "${GREEN}[RESTORE] 完成: $vg | 成功: $success, 失败: $fail${NC}"
    [[ "$fail" -eq 0 ]]
}

_vg_task() {
    local action=$1
    local vg=$2
    local local_dir=$3
    local result_file=$4
    local rc=0

    if [[ "$action" == "backup" ]]; then
        do_backup "$vg" "$local_dir" || rc=1
    else
        do_restore "$vg" "$local_dir" || rc=1
    fi

    if [[ "$rc" -eq 0 ]]; then
        echo "ok" > "$result_file"
    else
        echo "${action} 失败: ${vg}" > "$result_file"
    fi
}

run_parallel_all_vgs() {
    local action=$1
    local vgs=("${!VG_MAP[@]}")
    local total=${#vgs[@]}
    local result_dir idx=0
    local vg_ok=0 vg_fail=0
    local pids=()

    result_dir=$(mktemp -d "${SCRIPT_DIR}/.vg_parallel.XXXXXX")
    log "${GREEN}[INFO] 并行处理 ${total} 个 VG，VG 并行度: ${VG_PARALLEL_JOBS}，文件并行度: ${PARALLEL_JOBS}${NC}"
    log "${YELLOW}[INFO] 理论最大并发 dsscmd 数 ≈ VG_PARALLEL_JOBS × PARALLEL_JOBS = $((VG_PARALLEL_JOBS * PARALLEL_JOBS))${NC}"

    for vg in "${vgs[@]}"; do
        _wait_for_job_slot "$VG_PARALLEL_JOBS"
        _vg_task "$action" "$vg" "${VG_MAP[$vg]}" "${result_dir}/${idx}" &
        pids+=($!)
        ((++idx))
    done

    for pid in "${pids[@]}"; do
        wait "$pid" 2>/dev/null || true
    done

    _collect_parallel_results "$result_dir" "[VG] "
    vg_ok=$PARALLEL_SUCCESS
    vg_fail=$PARALLEL_FAIL

    log "${GREEN}[SUMMARY] 全部 VG ${action} 完成 | VG 成功: ${vg_ok}, VG 失败: ${vg_fail}${NC}"
    [[ "$vg_fail" -eq 0 ]]
}

# ======================== 主逻辑 ========================

usage() {
    echo "用法: $0 [-j N] [-J M] {backup|restore} [+vg_name]"
    echo "  backup   - 备份裸设备文件到本地"
    echo "  restore  - 恢复本地文件到裸设备"
    echo "  +vg_name - 可选，指定单个 VG（如 +vg1）；不指定则并行处理配置中所有 VG"
    echo "  -j N     - 单 VG 内文件并行度，默认 ${PARALLEL_JOBS}（环境变量 PARALLEL_JOBS）"
    echo "  -J M     - 多 VG 并行度，默认 ${VG_PARALLEL_JOBS}（环境变量 VG_PARALLEL_JOBS）"
    exit 1
}

parse_args() {
    ACTION=""
    TARGET_VG=""

    while [[ $# -gt 0 ]]; do
        case "$1" in
            -j|--jobs)
                [[ -n "${2:-}" ]] || usage
                PARALLEL_JOBS="$2"
                shift 2
                ;;
            -J|--vg-jobs)
                [[ -n "${2:-}" ]] || usage
                VG_PARALLEL_JOBS="$2"
                shift 2
                ;;
            backup|restore)
                ACTION="$1"
                shift
                ;;
            -h|--help)
                usage
                ;;
            *)
                TARGET_VG="$1"
                shift
                ;;
        esac
    done
}

main() {
    parse_args "$@"

    [[ -z "$ACTION" ]] && usage

    check_env
    load_config

    log "=========================================="
    log "操作类型: $ACTION | 目标VG: ${TARGET_VG:-ALL}"
    log "文件并行度: $PARALLEL_JOBS | VG并行度: $VG_PARALLEL_JOBS"
    log "=========================================="

    local overall_fail=0

    if [[ -n "$TARGET_VG" ]]; then
        if [[ -z "${VG_MAP[$TARGET_VG]}" ]]; then
            log "${RED}[ERROR] 未在配置文件中找到 $TARGET_VG 的映射${NC}"
            exit 1
        fi
        if [[ "$ACTION" == "backup" ]]; then
            do_backup "$TARGET_VG" "${VG_MAP[$TARGET_VG]}" || overall_fail=1
        else
            do_restore "$TARGET_VG" "${VG_MAP[$TARGET_VG]}" || overall_fail=1
        fi
    else
        run_parallel_all_vgs "$ACTION" || overall_fail=1
    fi

    rm -f "${LOG_FILE}.lock"

    if [[ "$overall_fail" -ne 0 ]]; then
        log "${RED}操作完成，存在失败项，详细日志: $LOG_FILE${NC}"
        exit 1
    fi

    log "操作完成，详细日志: $LOG_FILE"
}

main "$@"


