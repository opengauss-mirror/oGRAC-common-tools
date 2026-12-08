# Exporter 配置示例

- `multi-target.json`：一个 Exporter 进程的入口配置，在这里统一维护运行参数和每个目标的连接信息。
- `config.json`：所有目标共用的查询配置，包含 22 条采集 SQL，默认启用 21 条。

`targets` 中每个对象对应一个数据库。监控一个数据库时保留一个对象，监控多个数据库时按需添加对象，并为每个目标设置唯一的 `id`。

在 Exporter 源码目录中，编辑 `config/exporter/multi-target.json` 中每个目标的 `jdbc_url`、`username`、`password` 和 `hostname`。示例地址 `<DB_IP_1>`、`<DB_IP_2>` 是占位地址，必须替换为数据库实际可达的地址；`YOUR_DB_USER` 和 `CHANGE_ME` 也必须替换。每个目标可以使用不同的地址和凭据。

`multi-target.json` 的 `query_config_file` 指向公共 `config.json`，相对路径以总配置所在目录为基准。修改查询时只需编辑公共文件；只有某个目标需要不同 SQL 时，才为该目标添加独立的 `config_file`。启动参数、Prometheus 抓取路径和配置检查方式见 [项目 README](../../README.md)。

## 配置分工

- `multi-target.json`：唯一的运行参数入口，维护端口、三个运行参数和目标连接信息。
- `config.json`：维护 `queries` 和可选的 SQL 默认执行超时 `timeout_seconds`。
- `targets[].config_file`：只替换该目标的查询定义，运行参数仍统一使用入口值。

三个运行参数是 `collection_parallelism`（默认 4，范围 1～16）、`connect_timeout_seconds`（默认 5 秒，范围 1～30 秒）、`socket_timeout_seconds`（默认 15 秒，范围 1～120 秒）。参数须为上述范围内的 JSON 整数。修改配置后重启 Exporter。

`interval` 须为 1～86400 的 JSON 整数，单位为秒；省略时，每次采集完成后等待 60 秒再次采集。
