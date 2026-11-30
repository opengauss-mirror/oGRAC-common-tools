---
name: ograc-publish-jenkins-job
description: 使用者给一份 bash 脚本，就在 Jenkins 的指定视图下创建一条 freestyle 作业：定好执行节点、作业名与构建参数，脚本原样进 `<command>`（与线上 oGRAC_install_master 同构）；update 可只加参数不动脚本。用于「创建流水线」「把脚本挂到 Jenkins 上」「建到 PERSONAL 视图」「给已有作业加参数」等场景。
metadata:
  version: "2.0"
---

# 把脚本挂成 Jenkins 作业

**职责边界**：本 skill 只做「在 Jenkins 上创建 / 更新作业」。它不安装任何东西、不连业务节点、
不执行脚本、也不触发构建——建好之后由使用者在视图里点构建，或由 Jenkins 侧的定时器自动执行。

## 环境参数

只认这三个环境变量，无默认值，不落盘：

| 变量 | 说明 |
|---|---|
| `JENKINS_URL` | Jenkins 地址，如 `https://<jenkins-host>` |
| `JENKINS_USER` | 账号；建议个人账号或 API token |
| `JENKINS_PASSWORD` | 口令或 token；只在当前 shell 使用 |

```bash
export JENKINS_URL='https://<jenkins-host>'
export JENKINS_USER='<user>'
export JENKINS_PASSWORD="$(< "$JENKINS_TOKEN_FILE")"   # 口令文件权限 600，由使用者提供
```

## 四要素：每次创建都要跟使用者确认

| 要素 | 参数 | 怎么定 |
|---|---|---|
| **视图** | `--view`（必填） | 先 `views` 列出来，让使用者选；本环境常用 `PERSONAL` |
| **执行节点** | `--agent`（必填） | 先 `nodes` 看标签与在线状态；标签决定作业落在哪台代理机 |
| **作业名** | `--name`（必填） | 让使用者起名；建好后改名要重建 |
| **参数** | `--param` / `--secret` | 可给默认值也可不给；建完后还能用 `update` 再加 |

四项都来自使用者，CLI 不替他决定。视图错→挂到看不见的地方；节点错→一直排队；参数错→跑起来缺输入。

## 创建三步

下文 `SKILL` 表示本 skill 目录：

```bash
SKILL=<本 skill 目录>
```

### 第 1 步：摸清视图与节点

```bash
python3 "$SKILL/scripts/publish_job.py" views
python3 "$SKILL/scripts/publish_job.py" nodes
```

`views` 输出里挑视图，`nodes` 输出里挑在线代理机的标签（`OFFLINE` 的标签会让作业排队）。

### 第 2 步：预览要提交的 XML

```bash
python3 "$SKILL/scripts/publish_job.py" create \
  --script-file ./collect.sh --name node_inspect \
  --view PERSONAL --agent '<agent-label>' \
  --param PKG_URL --param LOG_LEVEL=info --dry-run
```

同时把 `--script-file` 里的脚本给使用者过目——它会原样写进 `<command>`。

### 第 3 步：创建

```bash
python3 "$SKILL/scripts/publish_job.py" create \
  --script-file ./collect.sh --name node_inspect \
  --view PERSONAL --agent '<agent-label>' \
  --param PKG_URL --param LOG_LEVEL=info
```

```text
已创建作业 'node_inspect'（freestyle）-> <jenkins>/job/node_inspect/
  视图  : PERSONAL
  节点  : <agent-label>
  参数  : PKG_URL(文本，默认 ''), LOG_LEVEL(文本，默认 'info')
  策略  : 串行
  已挂到视图 'PERSONAL' 下
```

创建**不会**触发构建。做完这一步，作业就在视图里了；之后的使用不需要本 skill。

## 只加参数，不改脚本

参数是 Jenkins 级的：声明后由 Jenkins 注入为环境变量，脚本里写不写 `$PKG_URL` 都行，
**不需要改脚本**。所以给已有作业加参数是一条命令：

```bash
python3 "$SKILL/scripts/publish_job.py" update \
  --name node_inspect --agent '<agent-label>' --view PERSONAL \
  --param PKG_URL --param LOG_LEVEL=debug
```

`update` 是整体替换，但没显式给出的部分沿用作业当前值：

| 不提供的部分 | 结果 |
|---|---|
| `--script-file` | 沿用作业里现有的脚本（从 `config.xml` 取回，不重新内嵌） |
| 没提到的 `--param` | 保留原有参数；同名覆盖，新名字追加 |
| `--cron` / `--keep-builds` / `--archive` / `--quiet-period` | 沿用现有设置 |
| `--concurrent` / `--disabled` | 沿用现有开关 |
| `--description` / `--workspace` | 沿用现有值 |

要删参数用 `--drop-param NAME`；只有换脚本才需要 `--script-file`。

## 参数怎么写

| 写法 | 结果 |
|---|---|
| `--param PKG_URL` | 文本框，默认值为空（构建时填） |
| `--param MODE=fast` | 文本框，默认 `fast` |
| `--secret TOKEN` | 口令框，无默认值，构建日志由 `EnvInjectPasswordWrapper` 掩码 |

参数名会变成环境变量名，脚本里按同名读取即可。`--param-description NAME=TEXT` 可给说明。

## Jenkins 级配置（都可省略）

| 配置 | 参数 | 默认 |
|---|---|---|
| 保留构建 | `--keep-builds N` / `--days-to-keep N` | 不限制 |
| 静默期 | `--quiet-period SEC` | 不设 |
| 并发 | `--concurrent` / `--no-concurrent` | 串行 |
| 定时触发 | `--cron 'H 3 * * *'` | 无 |
| 产物归档 | `--archive '**/*.log'` | 不归档 |
| 创建后禁用 | `--disabled` | 启用 |

创建与更新成功后会打印「视图 / 节点 / 参数 / 策略」，并回读 `config.xml` 校验关键字段是否落盘。

## 建不出来的常见原因

| 现象 | 处置 |
|---|---|
| `创建流水线需要指定视图` | 漏了 `--view`；先 `views` |
| `视图 'xxx' 不存在` | CLI 会列出可用视图，确认大小写 |
| `[WARN] 标签 'xxx' 没有代理机匹配` | 作业能建但会一直排队；`nodes` 换标签 |
| `作业 'xxx' 已存在` | `create` 不覆盖；改用 `update` 或换名 |
| `HTTP 500` | XML 非法；先 `--dry-run` 看生成的 XML |
| `HTTP 403 No valid crumb` | 手写 curl 时 crumb 与 cookie 必须同一会话；用本脚本不会遇到 |

核对配置：`get-config --job <name> --out check.xml`，看 `<assignedNode>`、`<parameterDefinitions>`、
`<command>` 是否符合预期。口令参数没有 `defaultValue`。

## 示例载荷

`assets/collect_node_info.sh.tmpl`：只读巡检脚本（`lscpu`、`df -h`、`lsblk`/`fdisk -l`、网卡、
`lsscsi -is`），68 行、无参数、无破坏性操作，可直接拿来验证「脚本进 → 作业出」：

```bash
python3 "$SKILL/scripts/publish_job.py" create \
  --script-file "$SKILL/assets/collect_node_info.sh.tmpl" \
  --name node_inspect --view PERSONAL --agent '<agent-label>'
```

## 相关文件

- `scripts/publish_job.py`：上述命令的实现，只依赖 Python 标准库。
- `assets/collect_node_info.sh.tmpl`：只读巡检脚本样例。
