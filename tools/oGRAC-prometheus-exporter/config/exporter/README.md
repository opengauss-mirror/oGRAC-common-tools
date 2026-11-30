# Exporter 配置示例

- `multi-target.json`：一个 Exporter 进程监控多个数据库的总配置，在这里维护每个目标的连接信息。
- `config.json`：所有目标共用的查询配置，包含默认的 21 条采集 SQL。

编辑 `multi-target.json` 中每个目标的 `jdbc_url`、`username`、`password` 和 `hostname`。示例地址 `<DB_IP_1>`、`<DB_IP_2>` 是占位地址，必须替换为数据库实际可达的地址；`YOUR_DB_USER` 和 `CHANGE_ME` 也必须替换。每个目标可以使用不同的地址和凭据。

`multi-target.json` 的 `query_config_file` 指向公共 `config.json`，相对路径以总配置所在目录为基准。修改查询时只需编辑公共文件；只有某个目标需要不同 SQL 时，才为该目标添加独立的 `config_file`。启动参数、Prometheus 抓取路径和配置检查方式见项目根目录的 `README.md`。
