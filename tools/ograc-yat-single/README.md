# oGRAC 单节点 YAT 周测

[`run_weekly_yat_single.sh`](run_weekly_yat_single.sh) 是独立 Bash 脚本，内嵌 Python 标准库报告工具，无需安装额外 Python 包。agent 入口见 [`ograc-test-yat-single`](../../skills/ograc-test-yat-single/SKILL.md)，两种入口使用同一份脚本。

## 三种模式

| 模式 | 权限与行为 |
|---|---|
| 完整测试 | 在专用 Linux 测试机以 root 启动；固定执行 23 组 SCHD，每组重装单节点数据库；SQL 和 YAT 在 ograc 登录环境运行 |
| `--report-only DIR` | 只重建已有归档的报告；无需 root、YAT 或数据库，本次归档须可读写，对照归档只读 |
| `--count-schedule FILE` | 只统计 SCHD，可重复指定；不连接数据库、不修改归档 |

运行需要 Bash 4+、Python 3.8+；完整测试还需要安装工具、`flock`、`su`，且 `yat` 在 ograc 的 PATH 中可用。`-h`、`-help`、`--help` 均可查看完整参数和默认路径，不要求 root 或 Python。

## 常用示例

以下命令从仓库根目录执行，路径按实际环境替换。完整测试会清理旧数据库、修改用例目录权限，并设置 `/home/core` 权限及系统 Core 输出路径；仅用于已授权重装的测试实例。

完整测试可用 `--password '<数据库密码>'` 指定密码；未传时，通过预检后、创建归档或执行安装前，提示“请输入数据库安装密码（注意用例执行调用的默认密码）：”。交互输入每次运行只进行一次，各组复用；输入不回显，脚本不主动将密码打印到日志。空密码或输入结束（EOF）会停止运行。`--password` 或交互输入的密码仅用于前置 SQL 和 Bison 操作的登录，不修改 `local_install.sh` 的安装密码或 YAT 默认配置，输入必须与两者一致。报告、计数和帮助模式均不要求输入密码。

```bash
bash tools/ograc-yat-single/run_weekly_yat_single.sh --help

# 完整测试：在 root 环境运行，使用默认目录、ograc 用户和 1611 端口。
bash tools/ograc-yat-single/run_weekly_yat_single.sh \
  --need_compile --bison --password '<数据库密码>' \
  --baseline /path/to/archive/full_20261121

# 以下两种模式不连接数据库。
bash tools/ograc-yat-single/run_weekly_yat_single.sh --report-only /path/to/archive/weekly_test
bash tools/ograc-yat-single/run_weekly_yat_single.sh --count-schedule /path/to/testcases/schedule/a.schd
```

默认编译目录为 `/data/ograc/oGRAC`，用例目录为 `/home/regress/gauss100-oltp-testcase/Zengine_SQL_Testcase`，安装目录为 `/home/ograc/install`；`--build-dir` 和 `--test-dir` 可分别调整编译目录和用例目录。省略归档名称时自动生成带日期的名称。`--baseline` 指向保留 `run.json` 和原始结果的单次归档目录。

`--need_compile` 只在第一组重装前编译一次 debug；`--bison` 在每组安装后启用并回读参数。普通前置 SQL 错误保留警告并继续；编译、安装、Bison 或文件配置失败停止后续组。YAT 失败、超时或 Core 事件保留记录后继续下一组。清单固定在 `SCHEDULE_LIST`，没有 `--schedule` 或 `--no-report` 参数。

## 报告与归档

- `weekly_report.xlsx` 包含汇总、相比基线新增劣化、Core 记录、相比上次新增劣化四页。汇总按 SCHD 文件名排序，本周正确数和 SCHD 静态总数分列；静态总数不替换 YAT 的完成数或退出状态。
- `weekly_digest.md` 保留固定基线和最近 5 次后续历史，分别显示相比上次、相比固定基线的劣化数，以及本周总数、实际、正确、失败、阻塞五项总量。
- `weekly_details.zip` 收录报告、白名单 TXT/CSV 及本次各组完整 `result` 树，包括隐藏文件和空目录；`result` 外的安装日志、归档 JSON、外部 Core 和旧 `preexisting_result` 不打包。原始文件仍保留在归档。

重建默认复用 `run.json.baseline`；`--baseline DIR` 或 `--no-baseline` 只改变本次 Excel 基线，不修改原运行记录或 Markdown 固定历史。Excel 的“上次”独立从当前归档父目录选择本次开始前最近结束、清单一致的运行，允许失败运行，排除未来记录。

各历史归档的静态总数只用自身已存计数或自身 SCHD 快照，缺失显示 `—`，不借用本周文件。仅当前报告归档缺计数时可用 `--test-dir` 补算。连接错误过滤只影响劣化明细展示，不改变原始 YAT 统计、文件或 ZIP。

脚本退出码、阈值 JSON 和其他示例以 `--help` 为准；重建成功不表示历史测试全部通过。
