---
name: ograc-run-ogbackup
description: 用 ogbackup 对 oGRAC 做在线全量/增量/加密备份，以及离线恢复（原地恢复 --in-place 或恢复到 --target-dir），含备份链选择（--backup-id / --target-time）、--dry-run 预检、状态标记与失败重做。当用户提到 ogbackup、在线备份、离线恢复、offline-restore、增量备份、累积增量、备份加密、password-file、恢复演练、备份集 tag、恢复失败标记、OG-00657/OG-00658 等任务时使用。不覆盖 dsscmd cp 冷备（见 ograc-restore-cold-backup）。
license: MulanPSL-2.0
metadata:
  version: "1.0"
  author: muyulinzhong
  repository: https://gitcode.com/opengauss/oGRAC-common-tools
---

# oGRAC 在线备份与离线恢复（ogbackup）

## 何时使用

- 数据库运行中做全量、差异增量、累积增量或加密备份。
- 数据库停止后，把备份链恢复回原路径（原地恢复），或恢复到一个新的本地目录（目标目录恢复）。
- 恢复前用 `--dry-run` 校验备份链，或按 tag / 时间点选择恢复链末端。
- 排查 `ogbackup` 报错、恢复中断后的标记文件、加密密码不合规等问题。

停机后用 `dsscmd cp` 整盘拷贝的冷备不走本 skill，改用 `ograc-restore-cold-backup`。

## 不可违反的约束

1. **原地恢复不可逆**：`--in-place --force` 会覆盖最终控制文件记录的数据文件、控制文件、联机日志和归档日志。执行前必须向用户确认备份链、恢复目标和归档路径，并先跑一次 `--dry-run`。
2. **只动本实例**：进程检查、停库、清理目录只针对当前操作系统用户和当前 `OGDB_HOME`/`OGDB_DATA`；禁止宽泛 `pkill`/`killall`。
3. **口令不上命令行**：加密密码只通过权限 `0600` 的密码文件传递（`--password-file`），不在回复、日志或命令行里出现明文。
4. **不绕过保护**：不手工删除 `.ogbackup_offline_restore_*` 标记文件；不把正在使用的数据库目录当作 `--target-dir`。
5. **恢复只到文件阶段**：离线恢复不做日志应用、不执行 `RECOVER DATABASE`/`RESETLOGS`，也不启动数据库。之后的启动和验证按维护流程另行执行，不擅自代劳。

## 环境参数

| 变量 | 必填 | 说明 |
|---|---|---|
| `OGDB_HOME` | 是 | 安装目录。`ogbackup` 固定调用 `$OGDB_HOME/bin/ogsql`，不从 `PATH` 查找 |
| `OGDB_DATA` | 是 | 数据目录。在线备份通过 `ogsql / AS SYSDBA` 本地登录依赖它；原地恢复从 `$OGDB_DATA/cfg/ogracd.ini` 读归档配置 |
| `DSS_HOME` | DSS 原地恢复必填 | 工具调用 `$DSS_HOME/bin/dsscmd getstatus` 确认维护模式 |
| `BACKUP_ROOT` | 否 | 备份父目录的上级，示例中用 `/backup/ograc` 代替 |
| `PWD_FILE` | 加密时必填 | 权限 `0600` 的密码文件路径 |

## 工作流程

```text
进度:
- [ ] 1. 确认操作类型：在线备份 / 原地恢复 / 目标目录恢复
- [ ] 2. 跑 scripts/preflight.sh，FAIL 项全部解决
- [ ] 3. 在线备份：执行备份，并核对 SYS_BACKUP_SETS
- [ ] 4. 离线恢复：先 --dry-run，确认 selected backup chain
- [ ] 5. 向用户确认后执行实际恢复
- [ ] 6. 检查标记文件，交给维护流程启动并验证数据库
```

### 1. 预检

```bash
SKILL=<本 skill 目录>
# 在线备份
bash "$SKILL/scripts/preflight.sh" backup --target-dir=/backup/ograc/full_20260901 [--password-file="$PWD_FILE"]
# 原地恢复（STORAGE=local 或 dss）
STORAGE=local bash "$SKILL/scripts/preflight.sh" restore --backup-dir=/backup/ograc/full_20260901/oGRAC --in-place
# 目标目录恢复
bash "$SKILL/scripts/preflight.sh" restore --backup-dir=/backup/ograc/full_20260901/oGRAC --target-dir=/restore/ograc
```

脚本只读不写，按 `PASS`/`WARN`/`FAIL` 输出，有 `FAIL` 时退出码为 1。检查项与 `ogbackup` 源码中的判定一一对应，详见 [`references/troubleshooting.md`](references/troubleshooting.md)。

### 2. 在线备份

`--target-dir` 必须**已存在、为空**，长度不超过 120 个字符。工具在其下创建 `oGRAC` 子目录写入 `backupset` 与分片，所以后续恢复用的是 `<target-dir>/oGRAC`。

```bash
# 全量（级别 0），并行度 1–16，不指定默认 4；--compress=lz4 可选，不指定不压缩
ogbackup --backup --target-dir=/backup/ograc/full_20260901 --parallel=4 --compress=lz4
# 差异增量
ogbackup --backup --target-dir=/backup/ograc/inc_20260902 --incremental
# 累积增量
ogbackup --backup --target-dir=/backup/ograc/cum_20260903 --incremental --cumulative
# 加密
ogbackup --backup --target-dir=/backup/ograc/full_encrypt --password-file="$PWD_FILE"
```

要点：

- 同一个全量基线上不能在差异增量和累积增量之间切换，换类型需要先做一次新的全量。
- 在线备份只认 `--password-file`；只给 `--password` 时会被忽略，备份**不加密**。两者同时给会报错。
- 加密密码规则：长度 8–64（否则 `OG-00658`）；大写、小写、数字、特殊字符四类至少三类（否则 `OG-00657`）；不能含 `;` 或非 ASCII 字符（`OG-00658`）。
- 备份过程中 `ogsql` 输出 `tcp connection is closed, reason: 32` 且数据库仍在线时，工具会清空 `--target-dir` 后重试一次，其他错误不重试。
- 增量备份集按**绝对路径**记录依赖的全量和中间备份集。备份目录不要移动或改名；拷到其他介质时整条链一起拷，恢复前放回原路径。

备份后核对结果，不只看 `ogbackup` 的返回：

```sql
SELECT TAG, INCREMENTAL_LEVEL, BASE_TAG, DIR, COMPLETION_TIME FROM SYS.SYS_BACKUP_SETS ORDER BY COMPLETION_TIME;
```

> 部分版本在加密密码不合规时，`ogbackup` 仍可能返回成功（`ogsql` 从 stdin 读语句时不回传 SQL 执行结果）。加密备份后务必确认上表出现了新的 `TAG`，且 `oGRAC` 目录下有 `backupset`。

### 3. 离线恢复：选链与预检

`--backup-dir` 是恢复链**末端**备份集所在目录，即某次备份的 `<target-dir>/oGRAC`，必须是本地文件系统路径（不能以 `+` 开头）。

选择链尾：

- 默认：完成时间最新的备份集。
- `--backup-id=<tag>`：tag 来自 `SYS_BACKUP_SETS.TAG`，默认格式为 `<备份开始时间>_<SCN>`；`--dry-run` 输出的 `selected backup chain` 中每行的 `id` 也是 tag。
- `--target-time=<微秒>`：选完成时间不晚于该值的最新备份集。起点 2000-01-01 00:00:00，按数据库主机本地时区计算：`(Unix 秒 - 946684800 + 时区偏移秒) × 1000000`。例如东八区 2026-12-01 00:00:00 为 `849398400000000`。
- `--backup-id` 与 `--target-time` 不能同时用。

```bash
# 时间点换算（东八区示例，偏移 28800 秒）
echo $(( ($(date -d '2026-12-01 00:00:00 +0800' +%s) - 946684800 + 28800) * 1000000 ))
```

预检（不写目标文件、不写状态标记；压缩或加密分片会解码到 `/tmp` 校验，`/tmp` 可用空间需大于单个分片加 64MB）：

```bash
ogbackup --offline-restore --backup-dir=/backup/ograc/cum_20260903/oGRAC --in-place --force --dry-run
ogbackup --offline-restore --backup-dir=/backup/ograc/cum_20260903/oGRAC --target-dir=/restore/ograc --dry-run
```

预检失败时先按输出修复备份文件或环境，不要直接跑实际恢复。

### 4. 离线恢复：执行

**原地恢复**（必须带 `--force`，不能同时给 `--target-dir`）：

前置条件（原地 `--dry-run` 也会做同样的进程检查）：

- 当前用户没有运行中的 `ogracd`、`cms_server`，以及命令行包含 server 的 `cms` 进程。
- 本地存储：当前用户没有 `dssserver`。DSS 存储：当前用户恰好一个 `dssserver`，以维护模式启动（`dssserver -D $DSS_HOME -M &`），`dsscmd getstatus` 输出包含 `DSS_MAINTAIN is TRUE`。
- 备份链含归档日志时，从 `ogracd.ini` 的 `ARCHIVE_DEST_1`/`ARCHIVE_FORMAT` 定位归档目录；`ARCHIVE_DEST_1` 为空时用 `$OGDB_DATA/archive_log`，目录需已存在且可读写。

```bash
ogbackup --offline-restore --backup-dir=/backup/ograc/cum_20260903/oGRAC --in-place --force
ogbackup --offline-restore --backup-dir=/backup/ograc/full_encrypt/oGRAC --in-place --force --password-file="$PWD_FILE"
```

**目标目录恢复**（`--target-dir` 必须是绝对路径；DSS 备份只支持原地恢复）：

```bash
ogbackup --offline-restore --backup-dir=/backup/ograc/cum_20260903/oGRAC --target-dir=/restore/ograc
```

- 目录不存在时自动创建；已存在且为空时不需要 `--force`；非空时需要 `--force`（`--dry-run` 也一样）。
- 目录里有 `cfg/ogracd.ini`、`cfg/ogsql.ini`、`data`、`dbs`、`redo`、`ctrl` 或 `database.ctrl` 时视为现有数据库目录，**加 `--force` 也拒绝**。
- 恢复布局：数据文件 `data/`，联机日志 `redo/`，归档 `arch/`，控制文件 `data/ctrl1..3`，控制文件中的路径改写到目标目录。
- 不做进程检查，自己确认目标目录没有被任何实例使用。

离线恢复的 `--parallel` 只允许 `1`。恢复加密备份集时不再校验密码复杂度，只需与备份时相同；密码文件仍要满足 `0600` 等文件条件。

### 5. 标记文件与失败重做

标记目录：原地恢复为 `--backup-dir`，目标目录恢复为 `--target-dir`。

| 标记 | 含义 | 处理 |
|---|---|---|
| `.ogbackup_offline_restore_in_progress` | 恢复进行中或进程被中断 | 不要启动数据库，查明原因后重做 |
| `.ogbackup_offline_restore_failed` | 写入阶段失败，目标文件可能不一致 | 不要启动数据库，查明原因后重做 |
| `.ogbackup_offline_restore_file_phase_complete` | 文件阶段完成 | 交给维护流程启动并验证 |

- 这些标记只有 `ogbackup` 检查，`ogracd` 启动时不读，**不会**阻止误启动，需要人为把关。
- 存在 `in_progress`/`failed` 时，不带 `--force` 的实际恢复直接报错（`--dry-run` 不检查标记）。
- 原地恢复重做：同一命令保留 `--force`，从头执行，不续传。
- 目标目录恢复重做：上次已生成 `data`、`redo` 等子目录时，目录会被判为现有数据库目录，加 `--force` 也拒绝。清空该目录或换一个新的空目录。

## 输出要求

向用户汇报时给出：

1. 操作类型与完整命令（密码文件只写路径）。
2. 预检结果（`preflight.sh` 的 FAIL/WARN 摘要，`--dry-run` 的 `selected backup chain`）。
3. 实际执行结果与标记文件状态。
4. 后续需要人工完成的步骤（启动、`OPEN` 状态检查、业务数据校验）。

常见报错与对应源码判定见 [`references/troubleshooting.md`](references/troubleshooting.md)。
