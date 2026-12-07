# ogbackup 常见报错与排查

报错文本取自 oGRAC 源码 `pkg/src/utils/ogbackup/` 与 `pkg/src/kernel/backup/bak_storage_adapter.c`，输出前缀均为 `[ogbackup]`。不同版本的措辞可能略有差异，按关键字检索即可。

## 在线备份

| 报错关键字 | 原因 | 处理 |
|---|---|---|
| `The --target-dir parameter cannot be NULL!` | 未给 `--target-dir` | 指定已存在的空目录 |
| `The --target-dir parameter length is too long!` | 路径超过 120 个字符 | 换短路径 |
| `param datadir <dir> is not empty` | `--target-dir` 非空 | 换一个新的空目录，不要清空他人目录 |
| `The --parallel parameter value should be in [1, 16].` | 并行度越界 | 取 1–16，不指定默认 4 |
| `online backup encryption accepts --password-file only` | 同时给了 `--password` 和 `--password-file` | 只保留 `--password-file` |
| `--password-file must be a non-empty mode 0600 regular file smaller than 512 bytes` | 密码文件是符号链接、不是普通文件、权限不是 `0600`、为空或不小于 512 字节 | `chmod 600`，改成普通文件，控制大小 |
| `password file changed or became unsafe while opening` | 打开期间文件被替换或改权限 | 重新生成密码文件后再执行 |
| `password file is empty or invalid` | 去掉末尾所有 `\n`/`\r` 后为空 | 写入真实密码 |
| `OG-00657` | 密码字符类型不足三类 | 大写、小写、数字、特殊字符至少三类 |
| `OG-00658` | 长度不在 8–64，或含 `;`、非 ASCII 字符 | 调整密码 |
| `call ogbak_do_backup_ograc failed, clear targer dir and retry again!` | `ogsql` 连接被关闭（`reason: 32`）且库在线，工具自动重试一次 | 观察重试结果；再次失败查数据库日志 |
| `failed to execute shell command <errno>:...` | 子进程执行 `$OGDB_HOME/bin/ogsql` 失败，常见于 `OGDB_HOME` 未设置或指错 | 设置正确的 `OGDB_HOME`，确认 `$OGDB_HOME/bin/ogsql` 可执行 |

只给 `--password` 时**不报错**，但备份不加密；部分版本加密密码不合规时 `ogbackup` 仍打印成功。两种情况都要用 `SYS.SYS_BACKUP_SETS` 与 `oGRAC/backupset` 二次确认。

## 离线恢复：参数

| 报错关键字 | 原因 | 处理 |
|---|---|---|
| `use --offline-restore for file-level offline restore` | 没带 `--offline-restore` | 补上 |
| `The --backup-dir parameter cannot be NULL for offline restore!` | 未给 `--backup-dir` | 指向 `<备份 target-dir>/oGRAC` |
| `backup-dir <dir> does not exist` | 目录不存在 | 检查路径；增量链依赖的目录也要在原路径 |
| `offline restore backupset source must be a local filesystem directory` | `--backup-dir` 是 DSS 路径（以 `+` 开头）或非本地文件系统 | 先把备份集放到本地目录 |
| `--in-place restores paths from backup control metadata and cannot use --target-dir` | 原地恢复同时给了 `--target-dir` | 二选一 |
| `--in-place is destructive and requires explicit --force confirmation` | 原地恢复缺 `--force` | 确认后补 `--force` |
| `The --target-dir parameter cannot be NULL for offline restore!` | 既没有 `--in-place` 也没有 `--target-dir` | 选择 `--in-place --force` 或 `--target-dir=<绝对路径>`；较新版本报 `offline restore requires either --in-place --force or --target-dir=<absolute path>` |
| `--target-dir must be an absolute path for offline restore` | 目标目录是相对路径 | 改为绝对路径 |
| `offline restore execution is serial; --parallel ... must be 1` | 离线恢复给了 `--parallel` 非 1 | 去掉或改为 1 |
| `--backup-id and --target-time cannot be specified together` | 两种选链方式同时给 | 二选一 |
| `--password and --password-file cannot be specified together` | 两种密码方式同时给 | 只用 `--password-file` |

## 离线恢复：环境与目标

| 报错关键字 | 原因 | 处理 |
|---|---|---|
| `in-place restore blocked process: pid=... comm=...` | 当前用户仍有 `ogracd`、`cms_server` 或 `cms server` 进程 | 按维护流程停掉**本实例**的进程 |
| `in-place restore requires dssserver count=<n> for storage=<mode>; found <m>` | 本地存储下仍有 `dssserver`，或 DSS 存储下 `dssserver` 不是恰好一个 | 本地存储停掉 `dssserver`；DSS 存储只保留一个维护模式的 `dssserver` |
| `DSS in-place restore requires dsscmd getstatus to show an open server with DSS_MAINTAIN is TRUE` | `dssserver` 不是维护模式或 `DSS_HOME` 不对 | `dssserver -D $DSS_HOME -M &` 后再试 |
| `in-place archive target requires OGDB_DATA to locate ogracd.ini` | 链中有归档日志但未设置 `OGDB_DATA` | 设置 `OGDB_DATA` |
| `ARCHIVE_DEST_1 is empty and default archive directory is unavailable` | `ARCHIVE_DEST_1` 为空且 `$OGDB_DATA/archive_log` 不存在或不可读写 | 创建该目录或配置 `ARCHIVE_DEST_1` |
| `in-place fail-stop marker directory is unavailable or not writable` | 原地恢复要在 `--backup-dir` 写标记，但该目录不可写 | 给执行用户写权限 |
| `target-dir <dir> is too dangerous for offline restore` | 目标目录为 `/`、`.`、`..` 或空 | 换专用目录 |
| `offline restore refuses symlink path component` | 目标路径中有指向文件或悬空的符号链接 | 换成真实目录路径 |
| `target-dir <dir> looks like an existing database directory; offline restore refuses it even with --force` | 目录中存在 `cfg/ogracd.ini`、`cfg/ogsql.ini`、`data`、`dbs`、`redo`、`ctrl` 或 `database.ctrl` | 换一个新的空目录；上次失败留下的 `data`/`redo` 也会触发 |
| `target-dir <dir> is not empty; use --force to overwrite` | 目标目录非空 | 确认可覆盖后加 `--force` |
| `insufficient local target space` | 目标文件系统剩余空间不足 | 扩容或换目录 |

## 离线恢复：备份链

| 报错关键字 | 原因 | 处理 |
|---|---|---|
| `offline restore manifest not found in <dir>, and no readable real backupset catalog was found` | `--backup-dir` 下没有 `backupset`，常见于指到了父目录 | 改为 `<target-dir>/oGRAC` |
| `parse offline restore manifest failed` / `unknown offline manifest entry` | 目录里有手工放置的 `offline_restore.manifest` 或 `manifest`，工具优先按清单解析 | 在线备份不生成清单文件，移走同名文件 |
| `selected backup chain has no readable final control backup piece` | 链尾备份集缺控制文件分片 | 检查备份完整性，换一个完整的链尾 |
| `backup-id <tag> does not exist` | tag 不在可选范围内 | 从 `--dry-run` 输出或 `SYS_BACKUP_SETS.TAG` 取值 |
| `target-time must be an unsigned timestamp` | `--target-time` 不是非负整数 | 按 SKILL.md 中的公式换算成微秒 |

## 标记文件

| 报错关键字 | 原因 | 处理 |
|---|---|---|
| `target-dir <dir> contains .ogbackup_offline_restore_failed from a previous failed offline restore` | 上次实际恢复在写入阶段失败 | 查明失败原因；原地恢复带 `--force` 重做，目标目录恢复换空目录 |
| `target-dir <dir> contains .ogbackup_offline_restore_in_progress from an incomplete offline restore` | 上次恢复被中断 | 同上 |
| `--force restarts failed restore from scratch` | 带 `--force` 时的提示，不是错误 | 预期行为：从头重做，不续传 |
| `offline restore failed and writing failed marker also failed; target-dir is unsafe` | 恢复失败且无法写失败标记 | 视目标文件为不一致，人工处理后重做，**不要启动数据库** |

原地恢复的报错里写的 `target-dir` 实际是 `--backup-dir`：原地恢复未给 `--target-dir` 时，工具把标记目录设为 `--backup-dir`。

标记只由 `ogbackup` 检查，`ogracd` 启动时不读。看到 `in_progress` 或 `failed` 时由人把关，不要启动该数据库，也不要手工删除标记绕过检查。
