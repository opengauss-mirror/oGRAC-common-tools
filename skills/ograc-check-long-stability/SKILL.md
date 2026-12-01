---
name: ograc-check-long-stability
description: 检查运行中的 oGRAC 长稳集群，监测 CMS DB/DSS 状态、文件系统与 DSS 容量，按需采集指定实例的内存、NUMA 和堆栈并备份异常日志。用于普通长稳巡检与异常留证，不负责压测或故障注入。
---

# 长稳监控与现场采集

## 执行边界

- 本 skill 不启动、停止、重装集群，不清理 PR，不发送邮件。告警写入本地 JSONL，外发通知由用户另行指定。
- 在数据库 OS 用户的登录环境运行，先确认 `cms stat -res`、`dsscmd lsvg -m G` 可用；不要自动切换 root。
- 所有实例路径、监控目录、节点 ID、PID 由用户提供。禁止用最早的 `ogracd` 或全局进程名代替实例选择。
- 输出可能含主机与业务信息，权限为私有；分享前脱敏。脚本和示例不保存真实地址、账号或密码。

## 运行

需要 Linux、Python 3.8+，以及数据库登录环境中的 CMS/DSS 工具。

```bash
SKILL='<skill-directory>'
python3 "$SKILL/scripts/monitor.py" \
  --nodes '<node-id-0>,<node-id-1>' \
  --fs '<filesystem-path>' --out '<new-private-output-directory>' \
  --count 1
```

先单次运行核对解析结果，再以相同参数去掉 `--count 1` 后后台运行，默认每 60 秒采样。每次启动使用新的输出目录，PID 由启动方记录；停止监控只对记录且核验过的监控 PID 发 TERM/INT，不操作数据库进程。

可选参数：

| 参数 | 用途 |
|---|---|
| `--interval SEC`、`--count N` | 采样间隔与次数，0 次数表示持续运行 |
| `--min-free-gb N`、`--dss-percent N` | 文件系统最低可用 GiB（默认 100）、DSS 使用率上限（默认 80） |
| `--timeout SEC` | 每个 CMS/DSS/堆栈命令超时，默认 20 秒 |
| `--log-dir PATH --backup-on-abnormal` | 首次资源异常时复制指定实例日志一次；不复制容量告警现场、不删除源文件 |
| `--pid PID --exe PATH` | 同时指定，验证进程属主及可执行文件后采集 `/proc` 内存与 NUMA 数据 |
| `--stack-every SEC` | 显式启用 gstack，需同时指定 PID/exe；默认禁用 |

gstack 会短暂附加进程，启用前说明影响，沿用用户已有授权。备份需要足够空间，采集有权限错误就记录，不自动提权。脚本遇到任何异常仍继续采样；有限次数结束时有异常返回 1，参数/运行错误返回 2。

## 结果与排查

`events.jsonl` 每条记录包含时间、问题列表、CMS/DSS 原始输出。`memory-*.json` 保存内存现场；`stack-*.log` 保存堆栈；`logs-*` 为显式启用的异常日志备份。

CMS 按节点 ID、资源名 db/dss、状态列检查，缺行也算异常。DSS 要求每个 VG 行末有带 `%` 的使用率；无法解析时报告 UNKNOWN，不能当健康。先用现场输出确认当前版本列格式，再调整解析；不要屏蔽未知格式。

采样和备份数据持续增长，应按用户要求设置运行时长与磁盘预算，停止后归档；脚本不自动删除证据。长稳异常只收集和分析，不顺手修复产品代码。
