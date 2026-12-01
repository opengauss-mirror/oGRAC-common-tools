---
name: ograc-diagnose-pooling-yat-ci
description: 按日期、运行目录或用例名诊断 openGauss 资源池化 CI（YAT 自动化流水线）失败：定位失败用例与断言，串起 YAT、CM、DN、DMS/DSS、系统日志与 core 的时间线，回到源码核对报错出处，产出带证据链的根因报告；中低问题可直接给出结论。用于「流水线挂了」「CI / 回归失败」「某个用例失败」「查某天 YAT 结果」「切换或拉起失败」等场景。
metadata:
  version: "1.0"
---

# 资源池化 CI 诊断分析

**职责边界**：本 skill 只做**只读诊断**——找失败用例、取证、对源码、下结论、给下一步。它不改代码、
不重启或停止集群、不删日志与 core、不替使用者重跑流水线。连接方式与口令由所在环境的节点清单 /
跳板工具提供（例如 `connect-og-nodes`），本 skill 只出现节点别名与环境变量，不记录地址、账号或口令。

## 环境参数

全部由使用者提供，无默认值、不落盘；缺哪项先问，不要猜：

| 变量 | 说明 |
|---|---|
| `YAT_HOST` | YAT 自动化 / 结果所在节点（节点别名） |
| `YAT_ROOT` | YAT 运行根目录，其下按 `YYYY-MM-DD_HH_MM_SS` 分目录 |
| `DB_NODES` | 数据库节点别名，按主、备顺序空格分隔；主备以 `cm_ctl query -Cv` 为准 |
| `DB_USER` | 数据库 OS 用户（`su - "$DB_USER" -c ...`） |
| `ENVFILE` | 数据库环境变量文件，`source` 后可用 `cm_ctl` / `gsql` |
| `LOG_ROOT` | 归档日志根目录，其下按 `YYYY-MM-DD_HH_MM` 分目录 |
| `CORE_DIR` | core 文件目录 |
| `CM_REPO` | 本地 CM 源码仓（可选，做源码关联时用） |
| `OG_REPO` | 本地 openGauss-server 源码仓（可选） |
| `YAT_MIRROR` | 本地 YAT 用例镜像（可选） |
| `APP_BIN` | 与现场一致的数据库二进制目录（可选，取 core 栈时用） |

`DB_NODES` 与 `cm_ctl query -Cv` 对不上时以数据库当前拓扑为准，不要按节点名猜主备。

## 输入与定位规则

使用者通常给三者之一：日期、运行目录、用例名。

| 输入 | 做法 |
|---|---|
| 日期 `2026-07-23` | 在 `$YAT_ROOT` 下找当天 `YYYY-MM-DD_*` 目录，按 mtime 取最新；只有最新目录缺目标用例、或证据指向别处时才看更早的 |
| 运行目录 | 直接用，不再挑 |
| 用例名 | 先在该日各运行目录的 `result/` 里匹配，再回到用例源码 |

相对日期先换算成绝对日期（按当前时区）；报告里一律写绝对时间与绝对路径。

## 主流程

1. **定范围**：确定运行目录与失败窗口——用例开始 → 失败时间，前后各留 10 / 30 分钟。
2. **找失败**：在 YAT 结果目录找 `FAIL|FAILED|ERROR|AssertionError|NO_DIFF_FAILED|Traceback|Exception`，
   逐个列出失败用例。
3. **读断言**：每个失败用例取结果文件、suite / case 名、用例源码路径、开始 / 失败 / 清理时间、
   失败断言与期望 / 实际值、失败命令。
4. **串时间线**：把 YAT、CM、DN、DMS / DSS、系统日志的关键行按时间排成一条线。
5. **对源码**：拿日志里的错误串、消息类型、状态名去本地源码仓找出处，解释「什么条件会打出这行」。
6. **查 core 与系统**：窗口内是否新增 core、segfault、OOM、磁盘 / 网络错误。
7. **下结论**：区分「日志证实」与「源码推断」，给出最小验证动作。
8. **出报告**：按 `references/report-template.md` 的结构写。

## 取证命令

### YAT 节点

```bash
DAY=YYYY-MM-DD
find "$YAT_ROOT" -maxdepth 1 -type d -name "${DAY}_*" \
  -printf '%TY-%Tm-%Td %TH:%TM:%TS %p\n' | sort

RUN="$YAT_ROOT/YYYY-MM-DD_HH_MM_SS"
find "$RUN" -type f \( -path '*/result/*' -o -name 'root.log' -o -name 'yat.log' \
  -o -name 'error.log' -o -name 'yat.redo' \) -printf '%p\n' | sort
grep -RInE 'FAIL|FAILED|ERROR|AssertionError|NO_DIFF_FAILED|Traceback|Exception' "$RUN" 2>/dev/null
find "$RUN" -name yat.redo -type f -size +0 -print -exec sed -n '1,120p' {} \;
```

结果文件映射到用例源码：

```bash
CASE=<case>
find "$YAT_ROOT/auto_frame/testcase" -type f \( -name "*${CASE}*.py" -o -name "*${CASE}*" \)
```

本地镜像有同一用例时，优先读镜像并给本地行号；镜像与线上不一致时以线上为准并说明差异。

### 数据库节点

对 `DB_NODES` 里的每个别名执行：

```bash
DAY=YYYY-MM-DD
find "$LOG_ROOT" -maxdepth 1 -type d -name "${DAY}_*" \
  -printf '%TY-%Tm-%Td %TH:%TM:%TS %p\n' | sort
```

选与失败窗口重叠的归档，重点看：

- `log/<db-user>/cm/cm_server`、`cm_ctl`、`cm_agent`
- `log/<db-user>/pg_log/dn_*`（主备各自的 DN 目录）
- `dms`、`dss`、`gs_profile`、`gs_cgroup` 等目录（存在才看）

定向 grep，先窄后宽（`LOG_DIR` 取选中的归档批次下对应目录）：

```bash
LOG_DIR="$LOG_ROOT/YYYY-MM-DD_HH_MM/log/<db-user>"
grep -RInE 'FATAL|PANIC|ERROR|WARNING|segmentation|signal|core|No free proc|cm_agent|switchover|failover|reform|SS reform|DMS|DSS|timeout|Unknown|Starting|Normal|heartbeat|disconnect|shutdown|promote|demote|catchup|build|repair' \
  "$LOG_DIR" 2>/dev/null
```

集群仍在线时，可查当前状态作**辅助**证据：

```bash
su - "$DB_USER" -c "source \"$ENVFILE\"; cm_ctl query -Cv"
```

当前状态不能替代失败时刻的归档日志；报告里要写清「这是当前状态」。

### core 与系统

```bash
DAY=YYYY-MM-DD
NEXT=$(date -d "$DAY +1 day" +%F)
find "$CORE_DIR" -maxdepth 1 -type f -newermt "$DAY 00:00:00" \
  ! -newermt "$NEXT 00:00:00" -printf '%TY-%Tm-%Td %TH:%TM:%TS %s %u %p\n' | sort

journalctl --since '<YYYY-MM-DD HH:MM:SS>' --until '<YYYY-MM-DD HH:MM:SS>' -k --no-pager
journalctl --since '<YYYY-MM-DD HH:MM:SS>' --until '<YYYY-MM-DD HH:MM:SS>' --no-pager
dmesg -T | grep -Ei 'segfault|oom|killed process|io error|nvme|scsi|blocked|hung|network|link is down'
grep -RInE 'segfault|oom|killed process|I/O error|blocked for more than|hung task|link is down|reset|denied|core dumped' \
  /var/log/messages* 2>/dev/null
```

只对相关 core 取栈（`CORE_FILE` 取窗口内的 core 路径，二进制必须与现场一致）：

```bash
gdb -batch -ex 'set pagination off' -ex 'bt' -ex 'info threads' "$APP_BIN/gaussdb" "$CORE_FILE"
```

## 判读要点

- **时间是主轴**：所有证据按时间排；跨节点先确认时钟一致，再下「先后」结论。
- **日志优先于源码**：源码只解释「这行怎么打出来的」，不能证明「当时确实发生了」。
- **区分 confirmed / likely**：日志直接支持的写 `confirmed`；只有源码路径支持的写 `likely`，并给出验证方法。
- **先看直接失败点**：用例断言失败的直接原因通常在它前 10 分钟的 DN / CM 日志里，不要一上来翻几小时前。
- **CM 切换类失败**：`cm_ctl switchover -a`、`instances have not been switched completely`、
  `INSTANCE_HA_STATE_*` 的常见条件与源码位置见 `references/source-map.md`。
- **core 是强证据**：有 core 必须给栈；没有 core 也要写「查过哪些节点、哪些目录、时间窗内没有」。
- **多运行目录**：同一用例在多个日目录重复失败时，优先比较两次的首个错误行，而不是对比整份日志。

## 安全与红线

- 默认只读：不 `rm` / `mv` / 压缩 / 覆盖日志与 core，不重启、停止、拉起集群，不重跑流水线；
  使用者明确要求才做，且先说明影响面。
- 不在命令输出、报告或新文件里回显口令；连接凭据只由节点清单 / 跳板工具持有。
- 大日志只取时间窗与关键字，不整目录 dump；报告给路径与行号，不贴无关大段。
- 多节点并行取证时，节点、目录、时间窗三者在报告里写全，避免「某台机器」这种无法复核的表述。

## 相关文件

- `references/log-catalog.md`：YAT / CM / DN / 系统日志的目录结构、文件名与取数顺序。
- `references/source-map.md`：CM 切换相关源码位置与状态码含义。
- `references/report-template.md`：根因报告模板。
