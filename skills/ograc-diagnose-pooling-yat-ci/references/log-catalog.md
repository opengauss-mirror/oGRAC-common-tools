# YAT / openGauss 日志目录与取数顺序

本文件只描述**结构与取数方法**，不写死任何主机、账号或绝对路径；目录前缀来自 `SKILL.md` 的环境参数。

## 1. YAT 侧

### 1.1 运行根目录

```text
$YAT_ROOT/
├── auto_frame/
│   └── testcase/              # 用例源码
├── 2026-07-23_09_10_11/       # 一次运行 = 一个时间目录
├── 2026-07-23_13_40_02/
└── ...
```

- 目录名即开始时间（`YYYY-MM-DD_HH_MM_SS`），排序用 mtime 比字符串更稳。
- 一次失败可能对应多个运行目录；默认取最新，证据冲突时再扩大。

### 1.2 单次运行目录

| 路径 | 用途 |
|---|---|
| `result/` | 每个用例的结果文件（suite / case / 通过或失败 / 断言） |
| `root.log` | 运行器主日志，用例调度与总控信息 |
| `log/yat.log` | 用例执行日志，命令与输出 |
| `log/error.log` | 错误汇总，先看这里能快速定位 |
| `log/yat.redo` | 失败重跑记录；非空说明有重跑，注意区分首跑与重跑 |

取数顺序：`result/` 找失败用例 → `log/error.log` 看错误行 → `root.log` 对齐时间 → `yat.log` 看失败命令的完整输出 → `yat.redo` 判断是否重跑过。

### 1.3 用例源码

- 线上：`$YAT_ROOT/auto_frame/testcase/<suite>/<case>.py`
- 本地镜像（可选）：`$YAT_MIRROR/<suite>/<case>.py`

镜像只用于快速读代码、给行号；行为结论以线上文件为准，并在报告里注明用的是哪一份。

## 2. 数据库侧

### 2.1 归档日志树

```text
$LOG_ROOT/
└── 2026-07-23_10_00/                 # 归档批次，按时间分目录
    └── log/
        └── <db-user>/
            ├── cm/
            │   ├── cm_server/       # CM 服务端：仲裁、切换、实例状态
            │   ├── cm_ctl/          # cm_ctl 命令侧
            │   └── cm_agent/        # 节点代理：拉起、心跳、DN 状态上报
            ├── pg_log/
            │   ├── dn_<port>/       # 各 DN 的数据库日志
            │   └── ...
            ├── dms/                 # 共享内存/消息层（存在才看）
            ├── dss/                 # 共享存储层（存在才看）
            ├── gs_profile/          # 性能采样（存在才看）
            └── gs_cgroup/           # 资源管控（存在才看）
```

- 批次目录只到 `HH_MM`；选择与失败窗口**重叠**的批次，必要时前后各多取一个。
- 同一节点可能有多个 `dn_<port>`；端口从 `cm_ctl query -Cv` 的实例列表取，不按编号猜。

### 2.2 各组件看什么

| 组件 | 关键内容 | 典型关键字 |
|---|---|---|
| `cm_server` | 仲裁、实例状态、切换决策、reform | `switchover`、`failover`、`reform`、`INSTANCE_HA_STATE`、`vote`、`arbitrate` |
| `cm_ctl` | 命令是否被受理、返回码、目标实例 | `switchover`、`not been switched completely`、`imbalance` |
| `cm_agent` | 进程拉起、心跳、DN 状态上报 | `start`、`stop`、`heartbeat`、`disconnect`、`Unknown`、`Starting` |
| `pg_log/dn_*` | 数据库启动、恢复、崩溃、PANIC | `FATAL`、`PANIC`、`recovery`、`redo`、`segment`、`signal` |
| `dms` | 节点间页面/消息请求失败、超时 | `timeout`、`DMS`、`disconnect`、`retry` |
| `dss` | 共享存储读写、卷/会话异常 | `DSS`、`I/O`、`session`、`timeout` |
| `gs_profile` | 慢点、锁等待（辅助） | 慢 SQL、等待事件 |
| `gs_cgroup` | 资源组限流（辅助） | `cgroup`、`limit` |

### 2.3 取数顺序

1. `cm_agent`：失败时刻前后 10 分钟，确认进程是否被拉起 / 停止、状态是否 `Unknown`。
2. `cm_server` + `cm_ctl`：切换类失败看决策与受理结果。
3. `pg_log/dn_*`：崩溃、恢复、PANIC、信号。
4. `dms` / `dss`：跨节点或共享存储超时。
5. `gs_profile` / `gs_cgroup`：只在前四步无解释时补充，避免把性能问题误判成根因。

### 2.4 当前状态（仅辅助）

```bash
su - "$DB_USER" -c "source \"$ENVFILE\"; cm_ctl query -Cv"
```

记录：实例角色、`localStatus` / `clusterStatus`、端口、数据目录。**这是查询时刻的状态**，不能用来证明失败时刻的状态。

## 3. core 与系统

| 来源 | 位置 / 命令 | 说明 |
|---|---|---|
| core 文件 | `$CORE_DIR`，常见命名 `core-<进程名>-<pid>-<时间戳>` | 文件名里的时间戳可反解时间，先按 mtime 与文件名双重过滤 |
| 内核日志 | `journalctl -k` | OOM、hung task、块设备 / 网络错误 |
| 系统日志 | `journalctl`、`/var/log/messages*` | 服务重启、认证失败、磁盘与链路 |
| 进程栈 | `gdb -batch -ex bt ...` | 二进制必须是现场版本，否则栈不可信 |

core 过滤先看「时间窗内 + 进程名匹配」，再决定是否取栈；不要对全部 core 批量 gdb。

## 4. 常见坑

| 现象 | 处理 |
|---|---|
| 日志目录很多，挑错批次 | 先按 `HH_MM` 与失败窗口求交集，再按文件 mtime 复核 |
| 跨节点时间对不上 | 先比对各节点 `date` 与日志时间戳，确认是否有时区 / 时钟偏差 |
| 只看到重跑结果 | 查 `yat.redo`，首跑与重跑分开列，首跑通常更接近根因 |
| DN 日志目录对不上实例 | 用 `cm_ctl query -Cv` 的端口映射，不按 `dn_6001` 之类的编号猜 |
| 当前集群正常，就认为没故障 | 失败时刻可能已自愈；以归档日志与 core 为准 |
| 日志被轮转 / 截断 | 明确写出「缺少哪个时间段的哪个文件」，不要把缺失当成「没有错误」 |
