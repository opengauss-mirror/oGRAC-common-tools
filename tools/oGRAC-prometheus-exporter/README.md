# oGRAC Prometheus Exporter

`oGRAC-prometheus-exporter` 是一个面向 oGRAC 数据库的 Prometheus exporter。它通过 JDBC 连接 oGRAC 集群，按配置执行 SQL 查询，并通过 HTTP 接口暴露 Prometheus 可采集的数值型指标。

默认配置覆盖会话、内存、检查点、登录、系统状态、数据文件和数据库表统计等指标。新增指标时通常只需要修改 `config.json`，不需要改 Java 代码。

## 构建

默认使用官方 JDBC 依赖 `org.opengauss:opengauss-jdbc:8.0.0-RC1`，不需要先构建本地修复版驱动。

在当前工具目录执行：

```bash
mvn clean package
```

构建完成后，可执行 jar 位于 `target/` 目录，文件名包含 `jar-with-dependencies` 后缀。

## 运行

可以在 jar 同级目录放置 `config.json` 后启动：

```bash
java -jar target/ograc-prometheus-exporter-1.0.0-jar-with-dependencies.jar
```

如果当前目录没有 `config.json`，程序首次启动时会提示是否生成默认模板。

默认监听端口为 `9853`，提供以下接口：

- `/metrics`：返回最近一次采集到的指标。
- `/metrics_now`：先刷新配置中的查询，再返回指标。

## 配置文件

默认读取当前目录下的 `config.json`。也可以通过 Java 系统属性指定配置文件路径：

```bash
java -Dogracexporter.config=/path/to/config.json -jar target/ograc-prometheus-exporter-1.0.0-jar-with-dependencies.jar
```

最小配置示例：

```json
{
  "port": 9853,
  "driver_class": "org.opengauss.Driver",
  "jdbc_url": "jdbc:oGRAC://host1:port,host2:port",
  "username": "sys",
  "password": "change_me",
  "hostname": "ograc-primary",
  "queries": [
    {
      "name": "SESSION_ACTIVE_STATUS",
      "interval": 60,
      "enabled": true,
      "prefix": "SESSION_ACTIVE_STATUS",
      "sql": "select count(CASE WHEN STATUS = 'ACTIVE' THEN 1 END) as active_count, count(*) as sum_count from dv_sessions"
    }
  ]
}
```

其中host1、host2分别为两节点集群的ip，port为数据库端口。

## 环境变量

敏感配置可以通过环境变量覆盖：

| 环境变量 | 说明 |
| --- | --- |
| `OGRAC_JDBC_URL` | 覆盖 `jdbc_url` |
| `OGRAC_USER` | 覆盖 `username` |
| `OGRAC_PASSWORD` | 覆盖 `password` |
| `OGRAC_HOSTNAME` | 覆盖内置 `hostname` 标签值 |
| `OGRAC_DRIVER_CLASS` | 覆盖 `driver_class` |
| `OGRAC_EXPORTER_PORT` | 覆盖 HTTP 监听端口 |

Java 系统属性：

| 属性 | 说明 |
| --- | --- |
| `ogracexporter.config` | 配置文件路径 |
| `ogracexporter.port` | HTTP 监听端口 |
| `ogracexporter.verbose` | 设置为 `true` 时输出详细日志 |

## 查询模型

`queries` 数组中的每个元素定义一个 SQL 采集器。

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `sql` | string | 是 | 要执行的 SQL |
| `name` | string | 否 | 采集器名称 |
| `interval` | integer | 否 | 采集间隔，单位秒 |
| `timeout_seconds` | integer | 否 | SQL 超时，单位秒；覆盖顶层同名设置，`0` 禁用 |
| `prefix` | string | 否 | 指标名前缀 |
| `enabled` | boolean | 否 | 是否启用该采集器 |
| `multi_row` | boolean | 否 | 是否使用第一列的值参与生成指标名 |
| `labels` | object | 否 | 采集器静态 Prometheus 标签 |
| `include_builtin_labels` | boolean | 否 | 是否包含内置 `hostname` 标签，默认包含 |
| `label_columns` | array | 否 | 作为 Prometheus 标签的结果列 |
| `value_columns` | array | 否 | 作为指标值导出的结果列 |

只有数值型结果会被导出。当设置 `value_columns` 时，其他结果列会作为标签。当只设置 `label_columns` 时，标签列之外的数值列会作为指标值。

### 采集超时

顶层 `timeout_seconds` 不填时默认 5 秒。单条查询不填则继承顶层值；可为耗时较长的查询单独调大，或设为 `0` 禁用。修改实际运行的配置后重启 Exporter，`interval` 仍单独控制采集间隔。

对 `jdbc:oGRAC:` 驱动，Exporter 从 JDBC 连接就绪后开始计时，到期关闭该任务的专用连接，标记本轮失败并在下轮重连。不保证数据库立即停止服务端 SQL。其他 JDBC 驱动使用 `Statement.setQueryTimeout`，按语句生效，依赖驱动实现。这个选项不设置 JDBC 建连超时，也不是 Prometheus 的 `scrape_timeout`。数据库探活在连接就绪后仍使用独立的 5 秒期限。

## 默认指标

内置 `config.json` 默认采集以下指标组：

- `SESSION_ACTIVE_STATUS`
- `HIT_RATIO_STATS`
- `MEMORY_USAGE_STATS`
- `CKPT_STATUS`
- `USER_LOGINS`
- `SESSION_GLOBAL_STATUS`
- `CR_FILE_STATS`
- `DATA_FILE_STATS`
- `DB_TABLE_STATS`

## Exporter 自监控

`/metrics` 自动暴露以下指标，无需新增 SQL 或修改现有看板配置：

| 指标 | 含义 |
| --- | --- |
| `ograc_db_up` | 独立 JDBC 连接执行 `SELECT 1 FROM SYS.SYS_DUMMY` 是否成功（1/0），每次探活结束后间隔 15 秒再探测 |
| `ograc_query_success{query="..."}` | 最近一次采集是否成功（1/0）；成功返回零行也算成功 |
| `ograc_query_last_success_timestamp_seconds{query="..."}` | 最后一次成功采集的 Unix 时间戳（秒），从未成功时为 0，失败不覆盖 |
| `ograc_query_duration_seconds{query="..."}` | 最近一次已完成采集尝试的耗时（秒），含 JDBC 执行及结果处理 |

首次采集完成前，查询状态和耗时均为 0。`query` 标签取配置的 `name`，缺省时用 `prefix` 或配置中的序号；重复名称追加序号。Prometheus 自带的 `up` 仅表示是否抓到了 Exporter；即使数据库启动时不可达，Exporter 仍提供 `/metrics` 并在后台重试。

## Prometheus 配置示例

```yaml
rule_files:
  - "ograc-health.rules.yml"

scrape_configs:
  - job_name: "ograc"
    metrics_path: "/metrics"
    static_configs:
      - targets:
          - "127.0.0.1:9853"
```

### 采集健康看板和告警

1. 在 Grafana 导入或更新 `detail-everything.json`，使用现有 Prometheus 数据源。看板底部的「采集健康」与业务面板共用「实例」变量。实例列表来自 `up`，默认匹配 `ograc` 和 `ograc_exporter`；如果使用其他 `job_name`，同步调整实例变量和健康面板中的 `job` 选择器。
2. 在 Prometheus 服务器上部署 `ograc-health.rules.yml`，将它加入实际使用的 Prometheus 配置的顶层 `rule_files`。如果抓取任务名字不是 `ograc`，一起修改规则中的 `job` 选择器。
3. 用 `promtool check config <Prometheus配置文件>` 校验后重载 Prometheus。可在 Prometheus 的 Alerts 页查看状态；发送通知还需要配置 Alertmanager 和接收渠道。

规则分别告警：抓不到 Exporter、抓取正常但数据库探活失败，以及数据库探活正常但关键查询 `SESSION_GLOBAL_STATUS` 最近 180 秒无成功记录。第三条再等待 1 分钟，阈值按该查询的采集周期调整。

## LUN 磁盘存在性监控

LUN 磁阵磁盘是否存在属于主机操作系统层状态，不建议放在本 JDBC exporter 中采集。推荐通过 node_exporter 的 textfile collector 暴露指标，再由 dashboard 使用当前实例自动派生出的 node 实例读取。

在每个数据库节点启用 node_exporter textfile collector，例如：

```bash
node_exporter --collector.textfile.directory=/var/lib/node_exporter/textfile_collector
```

然后定时执行 `scripts/ograc_lun_disk_textfile.sh`。四个 LUN 可以配置为精确路径，也可以配置为 `/dev/disk/by-id` 下的通配模式：

```bash
export NODE_EXPORTER_TEXTFILE_DIR=/var/lib/node_exporter/textfile_collector
export OGRAC_LUN_DISKS="/dev/mapper/mpatha,/dev/mapper/mpathb,/dev/mapper/mpathc,/dev/mapper/mpathd"
*/1 * * * * /path/to/oGRAC-prometheus-exporter/scripts/ograc_lun_disk_textfile.sh
```

脚本会生成以下指标：

- `ograc_lun_disk_present{disk="...",path="..."}`：单个预期 LUN 是否存在，`1` 表示存在，`0` 表示缺失。
- `ograc_lun_disk_present_total`：当前存在的 LUN 数。
- `ograc_lun_disk_expected_total`：预期 LUN 数。
- `ograc_lun_disk_all_present`：全部预期 LUN 是否都存在，`1` 表示全部存在。

## Grafana 看板

示例看板位于 `src/main/resources/org/opengauss/ograc/exporter/`：

- `overview.json`
- `detail.json`
- `detail-twonode.json`
