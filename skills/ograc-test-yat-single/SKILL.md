---
name: ograc-test-yat-single
description: 使用 run_weekly_yat_single.sh 执行 oGRAC 单节点 YAT 全量周测、重建已有归档的 Excel/Markdown 周报或统计 SCHD 用例数。适用于每组重装、可选首次编译、Bison 测试及基线/上次结果对比；不用于双节点部署或单独的数据库运维。
---

# oGRAC 单节点 YAT 测试

## 定位唯一脚本

使用仓库中的 [`run_weekly_yat_single.sh`](../../tools/ograc-yat-single/run_weekly_yat_single.sh)，工具说明见 [`README.md`](../../tools/ograc-yat-single/README.md)。不要在 skill 下复制另一份脚本。

单独把本 skill 复制到客户端 skills 目录后，相对工具路径可能不再存在。保留工具仓库，并将环境变量 `YAT_SINGLE_SCRIPT` 指向该脚本的绝对路径；也可指向用户已有的独立脚本文件。此变量只是定位约定，不是脚本参数。已设置时优先使用并核对文件；未设置时从 skill 的原仓库位置查找，找不到再向用户询问实际路径，不推测远端主机。

先用 `bash "$YAT_SINGLE_SCRIPT" --help` 核对当前脚本支持的参数；`-h`、`-help` 等价，帮助不要求 root 或 Python。若使用仓库相对路径，先将解析后的绝对路径赋给 `YAT_SINGLE_SCRIPT`。

## 按请求选择模式

| 请求 | 入口 | 环境与影响 |
|---|---|---|
| 跑全量、单节点周测 | `[归档名称] [选项]` | Linux、Bash 4+、Python 3.8+，root；会清理并重装数据库，修改用例目录权限和系统 Core 配置 |
| 重建或调整已有报告 | `--report-only DIR` | Bash、Python 3.8+；本次归档可读写、对照归档只读；不编译、安装或执行 YAT |
| 统计 SCHD | `--count-schedule FILE` | Bash、Python 3.8+；只读取指定文件，可重复传入选项 |

用户只要求分析、计数或重建报告时，不启动完整测试。完整测试前核对用户指定的测试机、编译/用例目录及重装范围；已有明确授权不重复询问。脚本默认路径不代表用户授权操作该机器。

## 完整测试

- 本工具用于用户专用、自动安装卸载的单节点测试环境。可用 `--password '<数据库密码>'` 指定密码；未传时，完整测试通过预检后、创建归档或执行安装前，会提示“请输入数据库安装密码（注意用例执行调用的默认密码）：”。交互输入每次运行只进行一次并在各组复用，输入不回显，脚本不主动将密码打印到日志；空密码或输入结束（EOF）即停止。报告、计数和帮助模式免输入。
- `--password` 或交互输入的密码仅用于前置 SQL 和 Bison 操作的登录，不会修改 `local_install.sh` 的安装密码或 YAT 默认配置，必须与两者一致；不要将此提示解释为设置新的安装密码。
- SQL 和 YAT 在 ograc 登录环境中执行并加载 `~/.bashrc`，`yat` 必须在该用户 PATH 中可用。编译、安装、日志和归档收集由 root 主脚本执行。安装脚本要求 `/bin/sh` 兼容 Bash。
- 固定运行内置 `SCHEDULE_LIST` 的 23 组，`--need_compile` 仅第一组重装前编译一次 debug，每组均重新安装。`--bison` 每组安装后设置并回读参数；不要编造 `--schedule`、`--no-report` 等选项。
- 普通前置 SQL 错误记警告并继续；编译、安装、Bison 或文件配置失败停止后续组。YAT 用例失败、超时或 Core 事件后继续下一组。安装失败最多追加 10 次重试，不在脚本外无限重试或另行清库。
- 完整测试会设置 `/home/core` 为 777 并修改系统 `core_pattern`。YAT 期间监测新增/变化的 Core，记录元数据并标红，不复制外部 Core 文件。

例：在已授权的专用测试机 root 环境执行，使用默认目录、ograc 用户和 1611 端口：

```bash
bash "$YAT_SINGLE_SCRIPT" --need_compile --bison \
  --password '<数据库密码>' --baseline /path/to/archive/full_20261121
```

默认编译目录为 `/data/ograc/oGRAC`，用例目录为 `/home/regress/gauss100-oltp-testcase/Zengine_SQL_Testcase`，安装目录为 `/home/ograc/install`。`--baseline` 指向保留 `run.json` 和原始结果的单次归档目录。

归档名称是单层目录名，不覆盖已有归档。省略时由脚本生成唯一名称；不要为重跑而删除旧基线。

## 重建和解释报告

```bash
bash "$YAT_SINGLE_SCRIPT" --report-only /path/to/archive/weekly_test
bash "$YAT_SINGLE_SCRIPT" --report-only /path/to/archive/weekly_test \
  --baseline /path/to/archive/base
bash "$YAT_SINGLE_SCRIPT" --count-schedule /path/to/testcases/schedule/a.schd
```

- `--report-only` 默认复用 `run.json.baseline`，含原先无基线；显式 `--baseline`/`--no-baseline` 只影响此次 Excel 基线，不改 `run.json` 或 Markdown 固定历史。“相比上次”独立选择本次开始前最近结束且清单一致的运行，允许失败；重建旧档不引入未来运行，不修改其他归档。
- Excel 四页分别为汇总、相比基线新增劣化、Core 记录、相比上次新增劣化。汇总按 SCHD 文件名排序，本周正确数、SCHD 静态总数分列；静态总数不是 YAT 实际完成数，不用于改写退出状态。
- 历史静态计数只取各归档已存计数或自身 SCHD 快照，缺失显示 `—`。只有当前报告归档缺计数时才允许用 `--test-dir` 补算，不把本周 SCHD 套给历史。
- 新增劣化按同 SCHD 和 `result` 相对路径匹配 `.diff`，与 `Testing Result` 的失败数来源不同。连接错误过滤只影响展示，不能据此调整正确数或断言由 Core 引起。
- Markdown 使用固定基线和连续历史，Bison 开/关共用。五项总量中的实际/正确/失败来自 YAT，阻塞仅计超时退出码 4 的静态数减完成数，不能把所有未运行组算成阻塞。
- ZIP 包含本次各组完整 `result` 树，不按后缀或连接错误过滤；外部 Core、安装日志、归档 JSON、旧 `preexisting_result` 不随报告打包。保留原始归档供排查。

完成后给出本次归档、Excel、Markdown、ZIP 的路径及执行状态。脚本退出码与每组 YAT 退出码分别解释；报告生成成功不等于测试全通过，缺数据不解释成零劣化。需要改变阈值时使用现有 `--thresholds`，字段和边界以帮助为准。
