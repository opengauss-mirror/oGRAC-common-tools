---
name: ograc-build-single-node
description: 从 oGRAC 源码仓编译单节点并跑 og_regress smoke 做构建与功能验证：环境预检、子模块与 Bison 准备、local_install.sh prepare/compile 或 make_ograc_pkg_test 一体化构建、回归工具生成、smoke 执行、结果判读与失败清理重跑。用于验证代码改动、排查编译/回归失败、重建单节点开发验证环境；用户提到单节点编译、本地构建验证、smoke、og_regress 回归时使用。
metadata:
  version: "1.0"
---

# oGRAC 单节点源码编译与 smoke 验证

## 何时使用本 skill

- 用户要求从 oGRAC 源码仓编译单节点，验证当前代码能否构建。
- 改完代码后，需要快速确认基础 SQL 功能没有回归（`og_regress` smoke）。
- 首次拉起单节点开发验证环境，或 `prepare`/`compile` 脚本失败需要排查。
- smoke 失败后需要判读 diff、清理残留并重跑。
- 关键词：单节点编译、`local_install.sh`、`make_ograc_pkg_test`、`og_regress`、smoke、构建验证。

## 与其他 skill 的边界

- 两节点集群、DSS/UB 参数、二进制刷新：用 `ograc-deploy-two-node`。
- 单节点 YAT 全量周测：用 `ograc-test-yat-single`。
- 本 skill 只覆盖「源码 → 单节点编译 → smoke 回归」闭环，不涉及生产部署和多写集群。

## 不可违反的约束

1. **只在隔离的开发机或容器中执行**。`run_ograc_test.sh` 会修改系统配置（见「已知副作用」），不要在生产库或多人共用的数据库机器上直接跑。
2. 只操作自己的源码树、构建产物、`ogracdba` 用户与相关进程；不碰同机其他用户或其他实例。
3. **禁止对整个仓库执行 `chmod -R 777 .`**。仓库含构建产物和第三方源码，数万文件递归改权会超时；只放开 `output`、`pkg/test/og_regress` 与 `CI` 脚本。
4. 口令只通过环境变量或交互输入传递，不写入文件、日志、命令历史，也不在回复中回显。
5. 执行 `clean`、`rm -rf`、`kill -9` 等破坏性操作前，先确认目标属于本实例，并向用户确认。
6. 不使用宽泛的 `pkill`/`killall`；先用 `pgrep -af`/`ps -eo pid,args` 定位 PID。
7. 不内置主机、IP、路径、账号；全部由使用者提供，或使用下文的占位符。

## 环境要求

| 项 | 要求 |
|---|---|
| 操作系统 | openEuler 20.03 / 22.03 / 24.03（其他发行版需自行补齐依赖） |
| 用户 | `root`（脚本要建用户、装包、`su` 切换） |
| 内存 | ≥ 16 GB |
| 磁盘 | 源码与安装目录位于 `/home/` 下，可用空间 ≥ 50 GB（README 要求安装目录至少 20580 MB） |
| locale | 英文，如 `LANG=en_US.UTF-8`；中文 locale 可能影响数据库启动 |
| 系统依赖 | `wget git python3 python3-devel iputils iproute unixODBC-devel unixODBC lz4 lz4-devel patch xz flex unzip numactl-devel` |
| Bison | ≥ 3.6.4（SQL/PL 文法使用 `parse.error custom` 与 LAC） |
| SELinux / 防火墙 | 关闭；仅限可信内网或本地环境 |

## 环境参数

| 变量 | 必填 | 默认 | 说明 |
|---|---|---|---|
| `SRC` | 是 | — | oGRAC 源码目录，建议 `/home/<user>/oGRAC`，目录名必须是 `oGRAC` |
| `BUILD_MODE` | 否 | `release` | `release` 或 `debug` |
| `INSTALL_USER` | 否 | `ogracdba` | smoke 脚本固定使用的部署用户（uid 5000）；已存在时先确认归本实例使用 |
| `DATA_ROOT` | 否 | `/home/regress/ograc_data` | 回归数据目录，运行前必须为空 |
| `CODE_PATH` | 否 | `/home/regress/ogracKernel` | smoke 脚本期望的代码路径；源码不在此处时脚本会尝试建软链 |

`CI/build/script/run_ograc_test.sh` 内部把代码路径固定为 `/home/regress/ogracKernel`、用户固定为 `ogracdba`，并对源码父目录做 `chown`。源码目录名保持 `oGRAC`，否则脚本推断出的软链目标会不正确。

## 脚本

| 脚本 | 用途 | 破坏性 |
|---|---|---|
| `scripts/preflight.sh` | 只读预检：root、OS、locale、内存/磁盘、依赖与 Bison、SELinux/防火墙、子模块、数据目录、残留进程 | 否 |
| `scripts/build.sh [pkg-test\|release\|debug]` | 执行 prepare + 编译，默认 `pkg-test`（含 `og_regress`） | `debug` 会改 `Makefile.sh` |
| `scripts/run_smoke.sh` | 放开回归权限、执行 28 个 smoke 用例、判定结果 | 是（见「已知副作用」） |
| `scripts/cleanup.sh --yes` | 停止本实例进程、清理数据、卸载单节点 | 是 |

所有脚本通过环境变量接收 `SRC`、`DATA_ROOT`、`INSTALL_USER` 等参数，不内置主机与口令。在 skill 目录下执行，例如 `SRC=/home/<user>/oGRAC bash scripts/preflight.sh`。

## 标准流程

### 第 0 步：预检（只读）

```bash
SRC=/home/<user>/oGRAC bash scripts/preflight.sh
```

脚本只读，逐项输出 `[OK]`/`[WARN]`/`[FAIL]`，退出码为 FAIL 数；有 `[FAIL]` 时先解决再继续。需要安装系统依赖或关闭 SELinux/防火墙时，属于系统级改动，**先向用户说明并确认**再执行。

### 第 1 步：获取源码与子模块

```bash
cd /home/<user>
git clone https://gitcode.com/opengauss/oGRAC.git
cd oGRAC
git submodule update --init --depth 1 open_source
```

- 构建依赖（googletest/protobuf/lz4/openssl/pcre 等）来自 `open_source` 子模块，缺失会编译失败。
- **只初始化 `open_source`**。不要执行不带路径的 `git submodule update --init`：`DSS` 是 gitlink 但 `.gitmodules` 中没有条目，会因 `No url found for submodule path 'DSS'` 中断。
- 单节点构建默认 `DSSENABLED=FALSE`，不依赖 `DSS` 目录内容；只有双节点构建才需要 DSS。

### 第 2 步：prepare

```bash
cd /home/<user>/oGRAC/build
sh local_install.sh prepare
```

`scripts/build.sh` 已包含 prepare，可直接跳到第 3 步。手工执行时注意：

- `prepare` 会安装/校验系统依赖与 Bison；失败会终止，不打印环境准备成功。
- 仅 Bison 缺失或版本过低时，在仓库根目录执行 `bash build/prepare_bison.sh`。
- 无法访问下载站时，可指定已下载的官方源码包（脚本仍校验固定 SHA-256）：

```bash
BISON_SOURCE_ARCHIVE=/path/to/bison-3.6.4.tar.xz bash build/prepare_bison.sh
```

- 默认安装到 `/usr/local`，需要写权限；可用 `BISON_INSTALL_PREFIX` 改目录，再在 CMake 配置时传 `-DBISON_EXECUTABLE=<目录>/bin/bison`。
- 若已有 CMake 缓存仍指向旧版本，显式更新 `BISON_EXECUTABLE` 后重跑。

### 第 3 步：编译

推荐用脚本（prepare + 编译 + 产物检查，一次到位，日志写入 `output/logs`）：

```bash
SRC=/home/<user>/oGRAC bash scripts/build.sh pkg-test
```

只编译主程序/安装包（不产出 `og_regress`）用 `build.sh release`；需要调试符号用 `build.sh debug`，脚本会自动把 `USE_PROTECT_VM` 改为 `OFF`。等价手工命令为 `sh local_install.sh compile -b release|debug`，一体化入口为 `sh Makefile.sh make_ograc_pkg_test`。

`local_install.sh compile` **不生成** `og_regress`。需要跑回归时，在 `build` 目录补编：

```bash
source ./common.sh
strip -N main "${OGRACDB_OUTPUT}/lib/libogserver.a"
cd pkg/test/og_regress
make -sj 8
cd "${CODE_HOME_PATH}"
```

编译完成后确认 `output/bin` 下有 `ogracd`、`cms`、`ogsql`，以及 `og_regress` 回归工具已生成。

### 第 4 步：放开回归权限并执行 smoke

```bash
SRC=/home/<user>/oGRAC bash scripts/run_smoke.sh
```

脚本会放开 `output`/`pkg/test/og_regress` 权限、把 `CI` 下脚本加可执行、以 `OGSQL_SSL_QUIET=TRUE` 执行 smoke，并校验 `regress_output/test_result.txt`；输出存到 `/tmp/ograc-smoke-*.log`。

- `smoke` 对应 `pkg/test/og_regress/og_schedule_smoke`，共 28 个用例，覆盖数据类型、DDL/DML、查询、索引、约束、视图、序列、PL/SQL、JSON、事务等，分钟级完成。
- 脚本自动完成 **安装 → 回归用例 → 卸载清理**；正常结束后环境已还原，**不要**再手工执行 `local_install.sh install`。
- 无 TTY（CI、脚本、SSH 非交互）时设置 `OGSQL_SSL_QUIET=TRUE`，否则 `ogsql` 的 SSL 证书确认会等待输入而挂起。
- 脚本带 `set -x`，日志较长；建议用 `tee` 留存证据。

### 第 5 步：判读结果

| 路径 | 说明 |
|---|---|
| `regress_output/test_result.txt` | 最终结果；`Test Result: Success` 为全部通过 |
| `pkg/test/og_regress/results/og_schedule_smoke.log` | 每个用例的 OK/FAILED 明细 |
| `pkg/test/og_regress/results/**/*.diff` | 失败用例的 actual/expected diff |
| `/home/regress/og_regress/logs/regress_log` | 安装、卸载与回归的完整日志 |

- 先看 diff：若改动是预期的 SQL 行为或报错文案变化，需要同步更新 `expected`；否则判断是构建问题还是用例问题。
- 安装/卸载阶段失败优先看完整日志，常见原因是残留数据、权限、locale。
- 向用户汇报时给出：commit、构建模式、`Test Result`、失败用例数、日志与 diff 路径。

### 第 6 步：失败后清理（重跑前必做）

smoke 存在失败用例时会以非 0 退出且**不执行收尾清理**，`cms`/`ogracd` 进程与测试数据会残留，直接重装会失败。执行：

```bash
SRC=/home/<user>/oGRAC bash scripts/cleanup.sh --yes
```

脚本只停止 `INSTALL_USER`（默认 `ogracdba`）名下的进程，清理 `DATA_ROOT`、`$INSTALL_USER/og_regress` 与 `.bashrc` 中的回归变量，并执行 `local_install.sh clean`。需要手工处理时按下面顺序：

```bash
# 1. 确认并停止本实例残留进程（按用户过滤）
pgrep -u ogracdba -a 'ogracd|cms' || true
kill -9 $(pgrep -u ogracdba -x ogracd) $(pgrep -u ogracdba -x cms) 2>/dev/null || true

# 2. 清理回归数据（DATA_ROOT 必须为空）
rm -rf /home/regress/og_regress
rm -rf /home/regress/ograc_data/*

# 3. 恢复 install.py 属主（回归流程曾 chown 给 ogracdba）
chown root:root pkg/install/install.py

# 4. 清理回归写入的环境变量
sed -i '/OGDB/d; /og_regress/d; /ograc_data/d' /home/ogracdba/.bashrc

# 5. 卸载单机实例
sh build/local_install.sh clean -u ogracdba
```

- 重装报 `/home/ogracdba/logs: Permission denied`：先 `chown -R ogracdba:ogracdba /home/ogracdba/logs` 再重试。
- 报 `Database has been installed already`：检查并清理 `ogracdba` 的 `.bashrc` 与残留目录。
- 回归流程会把代码目录属主改为 `ogracdba`；之后以 root 操作前确认权限符合预期。

## 已知副作用（执行前告知用户）

`CI/build/script/run_ograc_test.sh` 会做以下系统级改动：

- 代码不在 `/home/regress/ogracKernel` 时创建软链，并假定源码目录名为 `oGRAC`。
- 创建或复用 `ogracdba`（uid 5000），并对代码父目录执行 `chown -R`。
- 覆盖 `/etc/maven/settings.xml`，向 `/root/.bashrc` 追加内容。
- 写入 `core_pattern` 与 `/proc/sys/fs/suid_dumpable`。
- 执行 `mount -o remount,size=10240M /dev/shm`。

因此只在隔离开发机或容器中使用；多人共用机器须先确认上述改动可接受。

## 常见故障速查

| 现象 | 处理 |
|---|---|
| `No url found for submodule path 'DSS'` | 只执行 `git submodule update --init --depth 1 open_source`；单节点不需要 DSS |
| `bison` 版本不足或 prepare 中断 | 按第 2 步安装 3.6.4，或使用 `BISON_SOURCE_ARCHIVE` 离线安装；清 CMake 缓存后重跑 |
| 找不到 `og_regress` | `local_install.sh compile` 不产出回归工具；按第 3 步补编或改用 `make_ograc_pkg_test` |
| 安装报 `File exists` | `DATA_ROOT` 必须为空，不要预建 `data/`、`gcc_home/` 等子目录 |
| `chmod -R 777 .` 长时间无响应 | 不要整仓改权；只放开 `output`、`pkg/test/og_regress`、`CI` 脚本 |
| smoke 首次运行挂起 | 无 TTY 下 `ogsql` 等待 SSL 确认；设置 `OGSQL_SSL_QUIET=TRUE` |
| `Test Result: ERROR` 但没有用例明细 | 看 `/home/regress/og_regress/logs/regress_log`，多为安装/卸载阶段失败 |
| 重跑报 `Database has been installed already` | 按第 6 步清理 `.bashrc` 与残留目录后重试 |
| 重装报 logs `Permission denied` | `chown -R ogracdba:ogracdba /home/ogracdba/logs` |
| 数据库启动异常 | 确认英文 locale（`LANG=en_US.UTF-8`），并检查残留进程与数据 |

## 验证清单

- [ ] `scripts/preflight.sh` 无 FAIL
- [ ] `git submodule status open_source` 有输出
- [ ] `local_install.sh prepare` 打印环境准备成功
- [ ] `output/bin` 下 `ogracd`、`cms`、`ogsql` 存在，`og_regress` 已生成
- [ ] `regress_output/test_result.txt` 为 `Test Result: Success`
- [ ] `og_schedule_smoke.log` 中 28 个用例全部 OK
- [ ] 结束后无本实例残留 `ogracd`/`cms` 进程
- [ ] 记录 commit、构建模式、结果与日志路径

## 参考

- oGRAC 源码仓（单节点编译部署、单元测试、测试后清理）：<https://gitcode.com/opengauss/oGRAC>
- 官方单节点安装指南：<https://docs.opengauss.org/zh/docs/latest/ograc/installation_guide/single_node_guide/local_installation_on_a_single_node.html>
- 回归用例说明：源码仓内 `pkg/test/og_regress/README.md`
- 两节点部署：`ograc-deploy-two-node` skill
- 单节点 YAT 周测：`ograc-test-yat-single` skill
