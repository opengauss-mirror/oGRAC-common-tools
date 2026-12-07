#!/usr/bin/env bash
# 用途：ogbackup 在线备份 / 离线恢复前的只读预检，检查项对应 ogbackup 源码中的参数与环境判定。
# 用法：
#   preflight.sh backup  --target-dir=<dir> [--password-file=<file>]
#   preflight.sh restore --backup-dir=<dir> (--in-place | --target-dir=<绝对路径>) [--password-file=<file>] [--force]
# 环境变量：
#   OGDB_HOME、OGDB_DATA  必需
#   STORAGE               原地恢复的存储类型，local（默认）或 dss
#   DSS_HOME              STORAGE=dss 时必需
# 副作用：无。只读取文件、目录与 /proc，不创建、不修改、不删除任何文件，不输出密码内容。
# 退出码：0 无 FAIL；1 存在 FAIL；2 参数错误。
set -euo pipefail

export LC_ALL=C

usage() { sed -n '3,5p' "$0" | sed 's/^# \{0,1\}//'; }

npass=0
nwarn=0
nfail=0
pass() { printf '  PASS %s\n' "$*"; npass=$((npass + 1)); }
warn() { printf '  WARN %s\n' "$*"; nwarn=$((nwarn + 1)); }
fail() { printf '  FAIL %s\n' "$*"; nfail=$((nfail + 1)); }

[ $# -ge 1 ] || { usage >&2; exit 2; }
mode=$1
shift
case "$mode" in
    backup|restore) ;;
    -h|--help) usage; exit 0 ;;
    *) echo "未知操作: $mode" >&2; usage >&2; exit 2 ;;
esac

target_dir=""
target_dir_set=0
backup_dir=""
password_file=""
in_place=0
force=0
while [ $# -gt 0 ]; do
    case "$1" in
        --target-dir=*) target_dir=${1#*=}; target_dir_set=1 ;;
        --target-dir) [ $# -ge 2 ] || { echo "$1 缺少取值" >&2; exit 2; }; target_dir=$2; target_dir_set=1; shift ;;
        --backup-dir=*) backup_dir=${1#*=} ;;
        --backup-dir) [ $# -ge 2 ] || { echo "$1 缺少取值" >&2; exit 2; }; backup_dir=$2; shift ;;
        --password-file=*) password_file=${1#*=} ;;
        --password-file) [ $# -ge 2 ] || { echo "$1 缺少取值" >&2; exit 2; }; password_file=$2; shift ;;
        --in-place) in_place=1 ;;
        --force) force=1 ;;
        -h|--help) usage; exit 0 ;;
        *) echo "未知参数: $1" >&2; usage >&2; exit 2 ;;
    esac
    shift
done

dir_is_empty() {
    [ -z "$(find "$1" -mindepth 1 -maxdepth 1 -print -quit 2>/dev/null)" ]
}

check_env() {
    printf '[环境]\n'
    if [ -n "${OGDB_HOME:-}" ] && [ -x "$OGDB_HOME/bin/ogsql" ]; then
        pass "OGDB_HOME=$OGDB_HOME，\$OGDB_HOME/bin/ogsql 可执行"
    elif [ "$mode" = backup ]; then
        fail "OGDB_HOME 未设置或 \$OGDB_HOME/bin/ogsql 不可执行；ogbackup 不从 PATH 查找 ogsql"
    else
        warn "OGDB_HOME 未设置或 \$OGDB_HOME/bin/ogsql 不可执行（离线恢复不调用 ogsql）"
    fi
    if [ -n "${OGDB_DATA:-}" ] && [ -d "$OGDB_DATA" ]; then
        pass "OGDB_DATA=$OGDB_DATA"
    elif [ "$mode" = backup ]; then
        fail "OGDB_DATA 未设置或目录不存在；ogsql / AS SYSDBA 本地登录依赖它"
    else
        warn "OGDB_DATA 未设置或目录不存在；原地恢复含归档日志时需要它定位 ogracd.ini"
    fi
    if command -v ogbackup >/dev/null 2>&1; then
        pass "ogbackup: $(command -v ogbackup)"
    elif [ -n "${OGDB_HOME:-}" ] && [ -x "$OGDB_HOME/bin/ogbackup" ]; then
        pass "ogbackup: $OGDB_HOME/bin/ogbackup（不在 PATH 中，执行时写全路径）"
    else
        warn "PATH 与 \$OGDB_HOME/bin 中都没有找到 ogbackup"
    fi
}

check_password_file() {
    local file=$1 check_rules=$2 size perm pw classes=0
    printf '[密码文件]\n'
    if [ -L "$file" ]; then
        fail "$file 是符号链接，ogbackup 拒绝（lstat + O_NOFOLLOW）"
        return
    fi
    if [ ! -f "$file" ]; then
        fail "$file 不存在或不是普通文件"
        return
    fi
    perm=$(stat -c '%a' "$file")
    if [ "$perm" = 600 ]; then
        pass "权限 0600"
    else
        fail "权限为 0$perm，必须恰好是 0600"
    fi
    size=$(stat -c '%s' "$file")
    if [ "$size" -ge 1 ] && [ "$size" -lt 512 ]; then
        pass "大小 $size 字节（要求 1–511）"
    else
        fail "大小 $size 字节，要求 1–511"
    fi
    if [ ! -r "$file" ]; then
        fail "当前用户不可读"
        return
    fi
    pw=$(cat -- "$file"; printf x)
    pw=${pw%x}
    while [ -n "$pw" ] && { [ "${pw: -1}" = $'\n' ] || [ "${pw: -1}" = $'\r' ]; }; do
        pw=${pw%?}
    done
    if [ -z "$pw" ]; then
        fail "去掉末尾换行后内容为空"
        return
    fi
    if [[ $pw == *$'\n'* || $pw == *$'\r'* ]]; then
        fail "密码中间含换行符"
    fi
    if [ "$check_rules" -eq 0 ]; then
        pw=""
        pass "离线恢复不校验密码复杂度，只需与备份时一致"
        return
    fi
    if [ "${#pw}" -ge 8 ] && [ "${#pw}" -le 64 ]; then
        pass "长度 ${#pw}（要求 8–64）"
    else
        fail "长度 ${#pw}，要求 8–64，否则 OG-00658"
    fi
    if [[ $pw == *';'* ]]; then
        fail "含 ';'，会报 OG-00658"
    fi
    local re_nonprint='[^ -~]' re_special='[^A-Za-z0-9]'
    if [[ $pw =~ $re_nonprint ]]; then
        fail "含非 ASCII 或控制字符，会报 OG-00658"
    fi
    [[ $pw =~ [A-Z] ]] && classes=$((classes + 1))
    [[ $pw =~ [a-z] ]] && classes=$((classes + 1))
    [[ $pw =~ [0-9] ]] && classes=$((classes + 1))
    [[ $pw =~ $re_special ]] && classes=$((classes + 1))
    pw=""
    if [ "$classes" -ge 3 ]; then
        pass "字符类型 $classes 类（要求至少 3 类）"
    else
        fail "字符类型只有 $classes 类，要求大写/小写/数字/特殊字符至少 3 类，否则 OG-00657"
    fi
}

own_pids() {
    local uid p
    uid=$(id -u)
    for p in /proc/[0-9]*; do
        [ "$(stat -c '%u' "$p" 2>/dev/null || true)" = "$uid" ] && printf '%s\n' "${p#/proc/}"
    done
    return 0
}

check_backup() {
    local pid comm db_running=0
    printf '[在线备份]\n'
    if [ "$target_dir_set" -eq 0 ] || [ -z "$target_dir" ]; then
        fail "缺少 --target-dir"
    else
        if [ "${#target_dir}" -le 120 ]; then
            pass "--target-dir 长度 ${#target_dir}（上限 120）"
        else
            fail "--target-dir 长度 ${#target_dir}，超过 120"
        fi
        if [ ! -d "$target_dir" ]; then
            fail "$target_dir 不存在，在线备份要求目录已存在"
        elif ! dir_is_empty "$target_dir"; then
            fail "$target_dir 非空，在线备份要求空目录"
        elif [ ! -w "$target_dir" ]; then
            fail "$target_dir 不可写"
        else
            pass "$target_dir 存在、为空且可写；备份集将位于 $target_dir/oGRAC"
        fi
    fi
    while IFS= read -r pid; do
        comm=$(cat "/proc/$pid/comm" 2>/dev/null || true)
        [ "$comm" = ogracd ] && db_running=1
    done < <(own_pids)
    if [ "$db_running" -eq 1 ]; then
        pass "当前用户有运行中的 ogracd"
    else
        warn "当前用户没有 ogracd 进程，在线备份要求数据库运行"
    fi
    if [ -n "$password_file" ]; then
        check_password_file "$password_file" 1
    else
        printf '[密码文件]\n'
        warn "未指定 --password-file，备份不加密（只给 --password 也不会加密）"
    fi
}

check_markers() {
    local dir=$1 name
    printf '[状态标记] 目录 %s\n' "$dir"
    [ -d "$dir" ] || { pass "目录尚不存在，无历史标记"; return; }
    for name in .ogbackup_offline_restore_failed .ogbackup_offline_restore_in_progress; do
        if [ -e "$dir/$name" ]; then
            if [ "$force" -eq 1 ]; then
                warn "存在 $name，带 --force 会从头重做；不要启动该数据库"
            else
                fail "存在 $name，不带 --force 的实际恢复会报错；查明原因后再决定是否重做"
            fi
        fi
    done
    if [ -e "$dir/.ogbackup_offline_restore_file_phase_complete" ]; then
        warn "存在 .ogbackup_offline_restore_file_phase_complete，此前已完成过一次文件阶段"
    fi
    return 0
}

check_inplace_processes() {
    local storage=${STORAGE:-local} pid comm cmdline blocked=0 dss=0 out
    printf '[进程] 当前用户 %s，STORAGE=%s\n' "$(id -un)" "$storage"
    while IFS= read -r pid; do
        comm=$(cat "/proc/$pid/comm" 2>/dev/null || true)
        cmdline=$(tr '\0' ' ' 2>/dev/null <"/proc/$pid/cmdline" || true)
        case "$comm" in
            dssserver) dss=$((dss + 1)) ;;
            ogracd|cms_server)
                fail "pid=$pid comm=$comm 仍在运行"; blocked=1 ;;
            cms)
                if [ -z "$cmdline" ] || [[ $cmdline == *"cms_server"* || $cmdline == *"cms server"* ]]; then
                    fail "pid=$pid comm=cms cmdline=${cmdline:-<unreadable>} 仍在运行"; blocked=1
                fi ;;
        esac
    done < <(own_pids)
    [ "$blocked" -eq 0 ] && pass "当前用户没有 ogracd / CMS server 进程"
    case "$storage" in
        local)
            if [ "$dss" -eq 0 ]; then pass "本地存储：没有 dssserver"; else fail "本地存储要求 0 个 dssserver，当前 $dss 个"; fi ;;
        dss)
            if [ "$dss" -eq 1 ]; then pass "DSS 存储：恰好 1 个 dssserver"; else fail "DSS 存储要求恰好 1 个 dssserver，当前 $dss 个"; fi
            if [ -z "${DSS_HOME:-}" ] || [ ! -x "$DSS_HOME/bin/dsscmd" ]; then
                fail "DSS_HOME 未设置或 \$DSS_HOME/bin/dsscmd 不可执行"
            elif out=$("$DSS_HOME/bin/dsscmd" getstatus 2>&1) && [[ $out == *"DSS_MAINTAIN is TRUE"* ]]; then
                pass "dsscmd getstatus 显示 DSS_MAINTAIN is TRUE"
            else
                fail "dsscmd getstatus 未显示 DSS_MAINTAIN is TRUE，需以 dssserver -D \$DSS_HOME -M 启动"
            fi ;;
        *) fail "STORAGE 只能是 local 或 dss，当前 $storage" ;;
    esac
}

check_archive_dest() {
    local ini dest=""
    printf '[归档]\n'
    if [ -z "${OGDB_DATA:-}" ]; then
        warn "OGDB_DATA 未设置；备份链含归档日志时原地恢复会失败"
        return
    fi
    ini=$OGDB_DATA/cfg/ogracd.ini
    if [ ! -r "$ini" ]; then
        warn "$ini 不可读；备份链含归档日志时原地恢复会失败"
        return
    fi
    dest=$(awk -F= 'toupper($1) ~ /^[[:space:]]*ARCHIVE_DEST_1[[:space:]]*$/ { sub(/^[^=]*=/, ""); gsub(/^[[:space:]]+|[[:space:]]+$/, ""); v = $0 } END { print v }' "$ini")
    dest=${dest#location=}
    if [ -n "$dest" ]; then
        pass "ARCHIVE_DEST_1=$dest"
    elif [ -d "$OGDB_DATA/archive_log" ] && [ -r "$OGDB_DATA/archive_log" ] && [ -w "$OGDB_DATA/archive_log" ] && [ -x "$OGDB_DATA/archive_log" ]; then
        pass "ARCHIVE_DEST_1 为空，使用 $OGDB_DATA/archive_log"
    else
        warn "ARCHIVE_DEST_1 为空且 $OGDB_DATA/archive_log 不存在或不可读写；备份链含归档日志时会失败"
    fi
}

check_restore_target() {
    local entry live=""
    printf '[目标目录]\n'
    if [ ! -e "$target_dir" ]; then
        pass "$target_dir 不存在，实际恢复时自动创建（--dry-run 不创建）"
        return
    fi
    if [ ! -d "$target_dir" ]; then
        fail "$target_dir 存在但不是目录"
        return
    fi
    for entry in cfg/ogracd.ini cfg/ogsql.ini data dbs redo ctrl database.ctrl; do
        [ -e "$target_dir/$entry" ] && live="$live $entry"
    done
    if [ -n "$live" ]; then
        fail "$target_dir 含有${live}，会被判为现有数据库目录，加 --force 也拒绝；改用新的空目录"
    elif dir_is_empty "$target_dir"; then
        pass "$target_dir 为空"
    elif [ "$force" -eq 1 ]; then
        warn "$target_dir 非空，已带 --force，将覆盖"
    else
        fail "$target_dir 非空，需 --force 确认覆盖（--dry-run 也需要）"
    fi
}

check_tmp_space() {
    local biggest avail_kb need_kb
    printf '[/tmp 空间]\n'
    biggest=$(find "$backup_dir" -maxdepth 1 -type f -printf '%s\n' 2>/dev/null | sort -n | tail -1)
    biggest=${biggest:-0}
    avail_kb=$(df -Pk /tmp | awk 'NR == 2 { print $4 }')
    need_kb=$(( biggest / 1024 + 64 * 1024 ))
    if [ "$avail_kb" -gt "$need_kb" ]; then
        pass "/tmp 可用 ${avail_kb}KB，大于最大分片加 64MB（${need_kb}KB）"
    else
        warn "/tmp 可用 ${avail_kb}KB，不足最大分片加 64MB（${need_kb}KB）；压缩或加密备份集解码会失败"
    fi
    printf '       只统计 --backup-dir 本身，依赖的全量/中间备份集请同样确认\n'
}

check_restore() {
    printf '[离线恢复]\n'
    if [ -z "$backup_dir" ]; then
        fail "缺少 --backup-dir"
        return
    fi
    if [ "${backup_dir:0:1}" = + ]; then
        fail "--backup-dir 不能是 DSS 路径：$backup_dir"
        return
    fi
    if [ ! -d "$backup_dir" ]; then
        fail "$backup_dir 不存在"
        return
    fi
    if [ -f "$backup_dir/backupset" ]; then
        pass "$backup_dir/backupset 存在"
    elif [ -f "$backup_dir/oGRAC/backupset" ]; then
        fail "$backup_dir 下没有 backupset，应改为 $backup_dir/oGRAC"
    else
        fail "$backup_dir 下没有 backupset，应指向在线备份 --target-dir 下的 oGRAC 子目录"
    fi
    local m
    for m in offline_restore.manifest manifest; do
        [ -e "$backup_dir/$m" ] && warn "存在 $backup_dir/$m，工具会优先按清单加载；在线备份不生成该文件"
    done

    if [ "$in_place" -eq 1 ] && [ "$target_dir_set" -eq 1 ]; then
        fail "--in-place 不能与 --target-dir 同时使用"
        return
    fi
    if [ "$in_place" -eq 0 ] && { [ "$target_dir_set" -eq 0 ] || [ -z "$target_dir" ]; }; then
        fail "需要 --in-place（配合 --force）或 --target-dir=<绝对路径>"
        return
    fi
    if [ "$in_place" -eq 1 ]; then
        if [ "$force" -eq 1 ]; then
            pass "--in-place 已带 --force"
        else
            warn "原地恢复必须带 --force（--dry-run 也一样），执行时记得加上"
        fi
        if [ -w "$backup_dir" ]; then
            pass "$backup_dir 可写（原地恢复的状态标记写在这里）"
        else
            fail "$backup_dir 不可写，原地恢复无法写状态标记"
        fi
        check_markers "$backup_dir"
        check_inplace_processes
        check_archive_dest
    elif [ "${target_dir:0:1}" != / ]; then
        fail "--target-dir 必须是绝对路径：$target_dir"
    elif [ "$target_dir" = / ] || [ "$target_dir" = /. ] || [ "$target_dir" = /.. ]; then
        fail "--target-dir=$target_dir 过于危险，ogbackup 拒绝"
    else
        check_restore_target
        check_markers "$target_dir"
    fi
    if [ -n "$password_file" ]; then
        check_password_file "$password_file" 0
    fi
    check_tmp_space
}

printf 'ogbackup 预检：%s\n' "$mode"
check_env
if [ "$mode" = backup ]; then
    check_backup
else
    check_restore
fi

printf '\n结果: %d PASS, %d WARN, %d FAIL\n' "$npass" "$nwarn" "$nfail"
[ "$nfail" -eq 0 ]
