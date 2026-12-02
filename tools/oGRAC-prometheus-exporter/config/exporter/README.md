# Exporter 配置示例

- `multi-target.json`：一个 Exporter 进程监控多个数据库的总配置，在这里统一维护运行参数和每个目标的连接信息。
- `config.json`：所有目标共用的查询配置，包含默认的 21 条采集 SQL。

编辑 `multi-target.json` 中每个目标的 `jdbc_url`、`username`、`password` 和 `hostname`。示例地址 `<DB_IP_1>`、`<DB_IP_2>` 是占位地址，必须替换为数据库实际可达的地址；`YOUR_DB_USER` 和 `CHANGE_ME` 也必须替换。每个目标可以使用不同的地址和凭据。

`multi-target.json` 的 `query_config_file` 指向公共 `config.json`，相对路径以总配置所在目录为基准。修改查询时只需编辑公共文件；只有某个目标需要不同 SQL 时，才为该目标添加独立的 `config_file`。启动参数、Prometheus 抓取路径和配置检查方式见项目根目录的 `README.md`。

## 配置分工

- `multi-target.json`：唯一的运行参数入口，维护端口、三个运行参数和目标连接信息。
- `config.json`：只维护 `queries` 和可选的 SQL 默认执行超时 `timeout_seconds`，不包含连接信息和运行参数。
- `targets[].config_file`：只替换该目标的查询定义，运行参数仍统一使用入口值。

三个运行参数是 `collection_parallelism`（默认 4，范围 1～16）、`connect_timeout_seconds`（默认 5 秒，范围 1～30 秒）、`socket_timeout_seconds`（默认 15 秒，范围 1～120 秒）。仅接受整数，显式 null 和错误类型均拒绝。修改后重启 Exporter；SQL 和采集周期可热重载。

升级旧配置时，删除所有位置的 `collection_queue_capacity` 和 `refresh_wait_seconds`，它们分别固定为 128、10 秒，不再接受配置。将查询文件中的其余三个运行参数移到总配置顶层后删除旧项；新版本会报告错误位置，不会静默忽略。连接信息移到对应目标。单目标部署仍支持在一个入口文件中配置连接、运行参数和查询；首次自动生成的单目标模板保持可用。
