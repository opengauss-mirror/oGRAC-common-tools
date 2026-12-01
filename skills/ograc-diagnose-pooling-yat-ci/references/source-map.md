# 源码关联：CM 切换与实例状态

日志里出现消息类型、错误串、状态名时，先在本文件列出的位置定位「哪段代码会打出这行」，再回到日志判断
「当时是否真的走到这里」。源码是解释器，不是事实来源。

## 1. 切换流程（从命令到结果）

```text
cm_ctl switchover -a
  → ctl_switchover.cpp            收集各实例状态，逐个下发切换
  → cms_process_messages_ctl.cpp  服务端校验 localStatus，决定受理或拒绝
  → cm_agent / cma_datanode.cpp   上报 DN 状态；取不到新状态时按 Unknown 处理
  → 回到 cm_ctl 汇总；未全部切完则输出 not been switched completely
```

## 2. 常见位置

均相对 `$CM_REPO`：

| 文件 | 关注点 |
|---|---|
| `src/cm_ctl/ctl_switchover.cpp` | 切换命令的参数解析、逐实例结果、`imbalanceCount` 汇总 |
| `src/cm_server/cms_process_messages_ctl.cpp` | 服务端对切换请求的准入：实例状态、角色、是否允许 |
| `src/include/cm/cm_msg.h` | 消息类型与实例 HA 状态枚举 |
| `src/cm_common/cm_misc.cpp` | 状态码到可读字符串的映射 |
| `src/cm_agent/client_adpts/libpq/cma_datanode.cpp` | agent 获取 DN 状态失败时的默认值与上报 |

## 3. 已知状态码

`cm_msg.h` 中实例 HA 状态的常见取值：

| 值 | 名称 | 含义 |
|---|---|---|
| `0` | `INSTANCE_HA_STATE_UNKONWN` | 未知；agent 取不到新状态时的默认值 |
| `1` | `INSTANCE_HA_STATE_NORMAL` | 正常 |
| `3` | `INSTANCE_HA_STATE_STARTING` | 启动中 |

`cm_misc.cpp` 把它们映射成 `Unknown` / `Normal` / `Starting` 等字符串；日志里看到的可读状态可以反查回枚举。

## 4. 已知判读

- `cm_ctl switchover -a` 收到的是批量结果；`instances have not been switched completely`
  只说明「有实例没切完」，具体是哪个要看同段的逐实例输出。
- 服务端可能因某个 DN 的 `localStatus` 不是 `NORMAL` 而拒绝切换；此时 `cm_server` 日志与
  `cma_datanode` 的上报要成对看。
- agent 上报 `Unknown` 通常意味着「拿不到状态」，不等于「实例已停止」；要再用 DN 日志与进程状态确认。
- 切换失败后集群可能自愈；不要用「现在正常」反推「当时没失败」。

## 5. 搜索方法

在本地仓按**精确串**搜，再按消息类型搜：

```bash
rg -n --fixed-strings 'instances have not been switched completely' "$CM_REPO/src"
rg -n 'INSTANCE_HA_STATE_(UNKONWN|NORMAL|STARTING)' "$CM_REPO/src"
rg -n 'MSG_CM_CTL_.*SWITCH' "$CM_REPO/src"
```

DN / DMS / DSS 侧同理：在 `$OG_REPO/src`（或对应的 oGRAC 仓）里用日志中的精确错误串定位，
拿到 `文件:行号` 后只引用与当前结论相关的几行，不整段贴代码。

## 6. 结论写法

| 证据 | 写法 |
|---|---|
| 日志明确出现错误行 + 源码能解释触发条件 | `confirmed`：给出时间、节点、日志路径、源码位置 |
| 只有源码路径支持，日志没直说 | `likely`：写清推断链与验证方法（查哪个文件 / 哪条命令） |
| 日志与源码都对不上 | `unverified`：写明还缺哪份证据，不硬下结论 |
