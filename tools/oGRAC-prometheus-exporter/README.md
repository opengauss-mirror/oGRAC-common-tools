# oGRAC Prometheus Exporter

`oGRAC-prometheus-exporter` 是一个面向 oGRAC 数据库的 Prometheus exporter。它通过 JDBC 连接 oGRAC 集群，按配置执行 SQL 查询，并通过 HTTP 接口暴露 Prometheus 可采集的数值型指标。

所有 Exporter JSON 配置文件（入口、公共查询及目标独立查询配置）统一使用 UTF-8，兼容文件开头的 UTF-8 BOM，建议保存为无 BOM 的 UTF-8。非法 UTF-8 字节会使配置加载或 `--check-config` 失败，错误信息包含编码原因及文件路径；不支持自动转换 GB18030、UTF-16 等其他编码。该规则同样适用于启动和配置重载。

内置查询配置提供 22 条采集 SQL，默认启用 21 条，覆盖会话、内存、检查点、用户、系统状态、数据/日志文件、表统计、等待事件、latch、buffer pool、DRC/DSS 和慢 SQL 等指标。新增指标通常只需要修改查询配置，不需要改 Java 代码。

## 构建

需要 Git、JDK 8+、Maven 3.6+。克隆仓库并进入工具目录：

```bash
git clone https://gitcode.com/opengauss/oGRAC-common-tools.git
cd oGRAC-common-tools/tools/oGRAC-prometheus-exporter
```

默认 JDBC 依赖为 `org.opengauss:opengauss-jdbc:8.0.0-RC1`。先通过以下任一方式获取驱动：

- 从 [B009 官方测试包目录](https://download-opengauss.osinfra.cn/archive_test/8.0.0-RC1/openGauss8.0.0-RC1.B009/) 按操作系统和架构选择 JDBC 压缩包，解压取得 `opengauss-jdbc-8.0.0-RC1.jar`。
- 从 [openGauss-connector-jdbc 仓库](https://gitcode.com/opengauss/openGauss-connector-jdbc) 获取 8.0.0-RC1 源码，在驱动源码根目录执行 `bash build.sh`，产物位于 `output/`。

在 Exporter 源码目录执行以下命令，将 `-Dfile` 替换为实际 JAR 路径，安装驱动并构建 Exporter：

```bash
mvn install:install-file \
  -Dfile=/absolute/path/to/opengauss-jdbc-8.0.0-RC1.jar \
  -DgroupId=org.opengauss -DartifactId=opengauss-jdbc \
  -Dversion=8.0.0-RC1 -Dpackaging=jar -DgeneratePom=true
mvn clean package
```

构建先运行单元测试，再生成包含 JDBC 驱动的 `target/ograc-prometheus-exporter-1.0.0-jar-with-dependencies.jar`。默认驱动类为 `org.opengauss.Driver`。

下文命令均在 Exporter 源码目录执行。

## 运行与目标配置

统一使用 `config/exporter/multi-target.json` 配置数据库连接。`targets` 中每个对象对应一个数据库目标：监控一个数据库时保留一个对象，监控多个数据库时按需添加对象；每个对象使用唯一的 `id`。

仓库的 `config/exporter/` 目录提供连接与查询配置：

- `multi-target.json`：总配置，统一维护运行参数和各数据库的连接信息；
- `config.json`：所有目标共用的查询定义，包含 22 条采集 SQL，默认启用 21 条。

各目标共用 `config.json` 中的查询。配置分工见 [配置目录 README](config/exporter/README.md)。

在 Exporter 目录中编辑、检查并启动：

```bash
vi config/exporter/multi-target.json
java -Dogracexporter.config=config/exporter/multi-target.json \
  -jar target/ograc-prometheus-exporter-1.0.0-jar-with-dependencies.jar --check-config
nohup java -Dogracexporter.config=config/exporter/multi-target.json \
  -jar target/ograc-prometheus-exporter-1.0.0-jar-with-dependencies.jar \
  > exporter.log 2>&1 &
```

后台日志位于 Exporter 源码目录下的 `exporter.log`。运行账号须能读取连接与查询配置，并能写入日志。配置文件包含明文口令时，建议设置为 `600`；执行 `chmod 600 config/exporter/multi-target.json` 前，确认该文件的所有者为 Exporter 运行账号。

总配置中的 `query_config_file` 指向公共查询配置；路径相对于总配置文件所在目录：

```json
{
  "port": 9853,
  "query_config_file": "config.json",
  "targets": [
    {
      "id": "cluster_a_db1",
      "jdbc_url": "jdbc:oGRAC://<DB_IP_1>:20033",
      "username": "YOUR_DB_USER",
      "password": "CHANGE_ME",
      "hostname": "cluster-a-db1"
    },
    {
      "id": "cluster_b_db1",
      "jdbc_url": "jdbc:oGRAC://<DB_IP_2>:20033",
      "username": "YOUR_DB_USER",
      "password": "CHANGE_ME",
      "hostname": "cluster-b-db1"
    }
  ]
}
```

目标 `id` 只能包含字母、数字、下划线和连字符，且必须唯一；ID 转成大写并将 `-` 替换为 `_` 后也须唯一，例如 `a-b` 与 `a_b` 不能同时使用。`driver_class` 可按目标单独指定，默认是 `org.opengauss.Driver`。若指定目标级 `config_file`，它会覆盖总配置中的 `query_config_file`，适用于该目标需要独立 SQL 的情况。

建议为每个目标填写 `hostname`，默认值为 Exporter 所在主机名。

默认监听端口为 `9853`。指标接口如下：

| 路径 | 说明 |
| --- | --- |
| `/metrics/<id>` | 返回指定目标当前缓存的指标；未知 ID 返回 404 |
| `/metrics_now/<id>` | 刷新距上次成功超过 5 秒的查询，最多等待 10 秒后返回当前缓存 |

将 `<id>` 替换为 `targets[].id`，例如 `curl -fsS http://127.0.0.1:9853/metrics/cluster_a_db1`。启动后检查 `ograc_db_up`、`ograc_query_success` 和最后成功时间，确认数据库连接和查询采集状态。

Prometheus 在同一个抓取任务中为每个目标配置一条静态目标。`exporter_target_id` 用来选择 Exporter 路径，`instance` 是 Grafana 实例下拉框显示的名字：

```yaml
scrape_configs:
  - job_name: "ograc"
    static_configs:
      - targets: ["127.0.0.1:9853"]
        labels:
          exporter_target_id: "cluster_a_db1"
          instance: "cluster-a/db1"
      - targets: ["127.0.0.1:9853"]
        labels:
          exporter_target_id: "cluster_b_db1"
          instance: "cluster-b/db1"
    relabel_configs:
      - source_labels: [exporter_target_id]
        target_label: __metrics_path__
        replacement: /metrics/$1
      - action: labeldrop
        regex: exporter_target_id
```

使用 `job_name: "ograc"`，与看板的实例变量匹配；使用其他名称时，同步调整看板变量。

## 修改配置

修改配置后，停止原进程，再按“运行与目标配置”中的命令启动 Exporter。增删目标或修改目标 ID、HTTP 端口时，同步修改 Prometheus 抓取配置并校验、重载 Prometheus。

## 停止进程

前台运行按 `Ctrl+C`。后台运行时，执行 `ps -eo pid,args` 核对 JAR 和配置路径，对确认的 PID 执行 `kill 实际PID`。执行后确认进程已退出。

## 配置文件

`multi-target.json` 入口顶层字段：

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `port` | integer | 否 | HTTP 监听端口，默认 `9853` |
| `targets` | array | 是 | 数据库目标列表，至少包含一个目标 |
| `query_config_file` | string | 条件必填 | 公共查询文件路径；目标未提供 `config_file` 时使用 |

三个运行参数见下文“运行参数”。`targets[]` 中每个目标的字段：

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `id` | string | 是 | 唯一目标标识，用于指标接口路径 |
| `jdbc_url` | string | 条件必填 | 数据库 JDBC 连接地址；未通过目标级环境变量提供时填写 |
| `username` | string | 条件必填 | 数据库账号；未通过目标级环境变量提供时填写，建议使用专用监控账号 |
| `password` | string | 条件必填 | 数据库口令；未通过目标级环境变量提供时填写 |
| `driver_class` | string | 否 | JDBC 驱动类，默认 `org.opengauss.Driver` |
| `hostname` | string | 否 | 主机标签，默认使用 Exporter 所在主机名 |
| `config_file` | string | 否 | 该目标的独立查询文件，覆盖公共查询文件路径 |

`query_config_file` 和 `config_file` 的相对路径以入口文件所在目录为基准。实际口令应妥善保存，禁止提交到仓库。

公共 `config.json` 或独立查询文件包含 `queries` 数组及可选的顶层 `timeout_seconds`。查询字段见下文“查询模型”。

## 环境变量

### 目标级连接变量（可选）

环境变量可覆盖 `multi-target.json` 中指定目标的连接配置。以 `id` 为 `cluster_a_db1` 的目标为例，保留其余连接信息，用环境变量提供数据库口令。

如果 Exporter 已运行，先按“停止进程”停止原进程。在 Exporter 源码目录的同一终端设置实际口令并启动：

```bash
export OGRAC_TARGET_CLUSTER_A_DB1_PASSWORD='替换为实际数据库口令'
nohup java -Dogracexporter.config=config/exporter/multi-target.json \
  -jar target/ograc-prometheus-exporter-1.0.0-jar-with-dependencies.jar \
  > exporter.log 2>&1 &
```

该变量优先于该目标的 JSON `password`，JSON 中可省略该字段。变量未设置或为空时，使用 JSON 中的值。修改环境变量后需重新启动 Exporter。

支持的变量如下。其他目标将变量名中的 `CLUSTER_A_DB1` 替换为对应目标 ID：字母转为大写，`-` 替换为 `_`。

| 环境变量（以 `cluster_a_db1` 为例） | 覆盖字段 |
| --- | --- |
| `OGRAC_TARGET_CLUSTER_A_DB1_JDBC_URL` | `jdbc_url` |
| `OGRAC_TARGET_CLUSTER_A_DB1_USER` | `username` |
| `OGRAC_TARGET_CLUSTER_A_DB1_PASSWORD` | `password` |
| `OGRAC_TARGET_CLUSTER_A_DB1_DRIVER_CLASS` | `driver_class` |
| `OGRAC_TARGET_CLUSTER_A_DB1_HOSTNAME` | `hostname` |

### 全局端口变量


| 环境变量 | 说明 |
| --- | --- |
| `OGRAC_EXPORTER_PORT` | 覆盖 HTTP 监听端口，优先级最高 |
| `PORT` | 优先级低于 `OGRAC_EXPORTER_PORT`，高于 Java 系统属性和配置文件 |

端口优先级：`OGRAC_EXPORTER_PORT` → `PORT` → `ogracexporter.port` → 入口 `port` → 默认 `9853`。端口须为 1～65535 的整数，配置文件使用 JSON 整数，环境变量和 Java 系统属性使用十进制整数字符串。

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
| `sql` | string | 是 | 要执行的 SQL；可用引号和注释之外的 `; `（分号加空格）分隔多条语句，前面的语句先按查询执行，最后一条用于采集 |
| `name` | string | 否 | 采集器名称，用于 `ograc_query_*` 的 `query` 标签；缺省时用 `prefix` 或 `query_<序号>`，重复名称追加 `#2` 等序号 |
| `interval` | integer | 否 | 采集间隔，默认 60 秒；仅接受 1～86400 秒的整数；表示本次采集完成后到下次自动采集的等待时间 |
| `timeout_seconds` | integer | 否 | SQL 超时，单位秒；覆盖顶层同名设置，`0` 禁用 |
| `prefix` | string | 否 | 指标名前缀；不填时指标名只使用结果列名 |
| `enabled` | boolean | 否 | 是否启用该采集器，默认启用 |
| `multi_row` | boolean | 否 | 是否处理所有结果行，默认 `false`；使用 SQL 标签列时自动处理所有行，无 SQL 行标签且启用时，第一列用于生成指标行名 |
| `labels` | object | 否 | 采集器静态 Prometheus 标签；值支持 `@hostname` 占位符 |
| `include_builtin_labels` | boolean | 否 | 是否包含内置 `hostname` 标签，默认包含 |
| `include_hostname` | boolean | 否 | 是否在指标名前加 `hostname__` 前缀，默认不加 |
| `label_columns` | array | 否 | 作为 Prometheus 标签的结果列；别名 `label_names` |
| `value_columns` | array | 否 | 作为指标值导出的结果列；别名 `numeric_columns` |

结果列的处理规则：

- 指标名形如 `[hostname__]prefix__[行名__]列名`，只把数值型结果写入指标值；列名和行名中的非法字符会被去除。不同结果列或原始行名清洗后重名会报错，不会静默覆盖或混用指标类型；应修改 SQL 别名、行名或查询前缀。
- SQL 标签值沿用去除首尾空白、换行转空格的规则；同轮清洗后标签组合重复或旧式 `multi_row` 行名重复时，查询失败并清除该查询业务指标，避免后行覆盖前行。需要求和等合并语义时，请在 SQL 中显式聚合。
- 每轮校验结果列名称、别名、类型和顺序；结构变化时重新解析指标与标签映射，无法满足原配置时标记失败。整列 Counter 的原指标名已带 `_total` 时沿用客户端规范化结果，不再重复追加该后缀。
- 设置 `value_columns` 时，列出的列作为指标值，其余结果列作为标签；存在标签列时处理所有行，否则默认只处理第一行（可用 `multi_row` 处理所有行）。此时 `label_columns` 被忽略。
- 只设置 `label_columns` 时，列出的列作为标签，其余数值列作为指标值，所有行都会处理。
- 两者都不设置时，数值列作为指标值；默认只处理第一行，设置 `multi_row` 后处理所有行，并用第一列的值作为行名。
- `include_hostname` 只影响指标名，不影响标签；`include_builtin_labels` 只影响内置 `hostname` 标签。

### 查询结果规模

对按行标签导出的普通 Gauge 查询，每行标签组合唯一时，单次业务时间序列数约为“返回行数 × 数值列数量”。会话 ID、SQL ID 等取值多且持续变化的标签会不断产生新时间序列，增加 Prometheus 的内存、存储和查询开销，并可能拖慢抓取。

明细查询建议先以 100 行试采集，通过过滤、排序和 `LIMIT` 设置采集范围，再结合数值列数量、标签变化、抓取耗时和数据库负载调整。汇总查询使用状态、类型等取值数量少的字段进行 `GROUP BY`；`LIMIT` 仅限制单次行数，仍需控制标签变化。

### 采集超时

顶层 `timeout_seconds` 不填时默认 5 秒。单条查询不填则继承顶层值；可为耗时较长的查询单独调大，或设为 `0` 禁用。修改后重启 Exporter。

对 `jdbc:oGRAC:` 驱动，Exporter 从 JDBC 连接就绪后开始计时，到期关闭该任务的专用连接，标记本轮失败并在下轮重连。不保证数据库立即停止服务端 SQL。其他 JDBC 驱动使用 `Statement.setQueryTimeout`，按语句生效，依赖驱动实现。这个选项不设置 JDBC 建连超时，也不是 Prometheus 的 `scrape_timeout`。数据库探活在连接就绪后仍使用独立的 5 秒期限。

查询超时在公共查询文件或目标独立查询文件的顶层设置，单条查询可覆盖。

## 默认指标

内置查询配置默认采集以下 21 组指标（`prefix` 或查询名）：

- 会话与系统：`SESSION_ACTIVE_STATUS`、`SESSION_GLOBAL_STATUS`、`USERS`、`HIT_RATIO_STATS`、`MEMORY_USAGE_STATS`、`CKPT_STATUS`
- 文件与表：`CR_FILE_STATS`、`DATA_FILE_STATS`、`LOG_FILE_STATS`、`DB_TABLE_STATS`
- 等待与闩锁：`SYS_EVENTS`、`LATCH_STATS`、`WAIT_STATS`
- 缓冲与 DRC：`BUFFER_POOL_STATS`、`BUFFER_PAGE_STATS`、`DRC_INFO_STATS`、`DRC_RES_RATIO`、`DRC_BUF_SUMMARY`、`DRC_LOCAL_LOCK_INFO`

DRC 缓冲页默认使用 `DRC_BUF_SUMMARY`：每 300 秒聚合一次 `DV_DRC_BUF_INFO`，单次超时 15 秒，只导出页面总数、最长队列、平均队列和排队页面数。空视图返回四个零值；采集失败仍由 `ograc_query_success` 区分。聚合仍需遍历视图，不保证数据库端执行廉价，部署前应实测耗时。

逐页明细 `DRC_BUF_INFO` 默认关闭；启用前设置 SQL 过滤条件和行数上限。

- DSS 与慢 SQL：`DSS_TIME_STATS`、`SLOW_SQL`

指标名由 `prefix`、行名和结果列名拼成，例如 `SESSION_ACTIVE_STATUS__ACTIVE_COUNT`。

## Exporter 自监控

查询执行、超时、结果读取失败或指标名冲突时，清除该查询的业务指标，保留健康指标；后续采集成功后恢复导出。个别值无法解析，或 Counter 值为负数、非有限值时，仅移除对应样本，其余合法样本正常导出。

上述异常均使 `ograc_query_success=0`，最后成功时间保持不变。停止导出样本不影响 Prometheus 已存储的历史数据。SQL NULL 和空字符串仍按原约定转换为 0。

`BUFFER_POOL_STATS` 使用 `NAME` 和 `ID` 区分缓冲池。自定义多行查询须使用能唯一标识各行的标签组合。

`/metrics/<id>` 自动暴露以下健康指标：

| 指标 | 含义 |
| --- | --- |
| `ograc_db_up` | 独立 JDBC 连接执行 `SELECT 1 FROM SYS.SYS_DUMMY` 是否成功（1/0）；每次探活结束后间隔 15 秒再探测 |
| `ograc_query_success{query="..."}` | 最近一次采集是否成功（1/0）；成功返回零行也算成功 |
| `ograc_query_last_success_timestamp_seconds{query="..."}` | 最后一次成功采集的 Unix 时间戳（秒），从未成功时为 0，失败不覆盖 |
| `ograc_query_duration_seconds{query="..."}` | 最近一次已完成采集尝试的耗时（秒），含 JDBC 执行及结果处理 |

首次采集完成前，查询状态和耗时均为 0。`query` 标签取配置的 `name`，缺省时用 `prefix` 或 `query_<序号>`，重复名称追加 `#2` 等序号。Prometheus 自带的 `up` 仅表示是否抓到了 Exporter；即使数据库启动时不可达，Exporter 仍提供 `/metrics/<id>` 并在后台重试。

各目标的健康指标通过抓取路径和 Prometheus 的 `instance` 标签区分。

## Prometheus 配置示例

使用 `config/prometheus/prometheus.yml` 中的 `global` 和 `scrape_configs` 配置抓取任务，替换示例地址和端口，保留已部署组件的任务。

数据库抓取使用 `job_name: ograc`，每个目标配置唯一的 `instance`。按“运行与目标配置”中的示例，为每个数据库目标设置 `exporter_target_id`，通过 relabel 生成 `/metrics/<id>` 抓取路径。

修改实际使用的 Prometheus 配置后，执行 `promtool check config <配置文件>` 校验，再重载 Prometheus。在 `/targets` 页面检查抓取状态，并通过 `ograc_query_success` 和最后成功时间判断采集状态。

## LUN 路径存在性采集（可选）

`scripts/ograc_lun_disk_textfile.sh` 检查指定 LUN 路径是否存在，生成 `.prom` 文件供 node_exporter 的 textfile collector 读取。

需要该项采集时，为 node_exporter 添加 `--collector.textfile.directory=/var/lib/node_exporter/textfile_collector` 启动参数。脚本与 node_exporter 使用同一账号，该账号须能执行脚本、检查 LUN 路径，并在指标目录中创建和替换文件。

使用 node_exporter 的运行账号执行 `crontab -e`，添加以下配置，将脚本路径和 LUN 路径替换为实际值。指标目录须与 node_exporter 的 `--collector.textfile.directory` 一致。

```cron
NODE_EXPORTER_TEXTFILE_DIR=/var/lib/node_exporter/textfile_collector
OGRAC_LUN_DISKS=/dev/mapper/mpatha,/dev/mapper/mpathb,/dev/mapper/mpathc,/dev/mapper/mpathd
* * * * * /absolute/path/to/ograc_lun_disk_textfile.sh
```

任务每分钟执行一次。检查指标目录中 `ograc_lun_disks.prom` 的修改时间是否持续更新。

生成的指标包括：

- `ograc_lun_disk_present{disk="...",path="..."}`：单个预期 LUN 是否存在，`1` 表示存在，`0` 表示缺失。
- `ograc_lun_disk_present_total`：当前存在的 LUN 数。
- `ograc_lun_disk_expected_total`：预期 LUN 数。
- `ograc_lun_disk_all_present`：全部预期 LUN 是否都存在，`1` 表示全部存在。

当前 `node.json` 和 `detail.json` 未包含 LUN 路径存在性面板。完成采集配置后，可在 Prometheus 查询上述指标。如需在 Grafana 展示，需自行新增面板，选择 Prometheus 数据源，并按实际抓取标签 `instance` 或 `host_id` 过滤主机；使用 `ograc_lun_disk_present` 展示各路径状态，或使用 `ograc_lun_disk_all_present` 展示汇总状态。

## Grafana 看板

看板文件位于 `config/grafana/`：

- `detail.json`：单实例明细看板，实例变量匹配 `ograc`、`ograc_exporter`。

看板使用名为 `prometheus-ograc` 的 Prometheus 数据源。导入方式：Grafana 左侧 **Dashboards → New → Import**，上传 JSON 后导入。

## SQL 指标类型

未指定类型的数值列继续作为 Gauge。数据库累计次数、累计耗时可在查询中配置：

```json
"value_columns": ["TOTAL_WAITS", "TIME_WAITED"],
"counter_columns": ["TOTAL_WAITS", "TIME_WAITED"]
```

整列 Counter 的名称追加 `_total`，例如 `SYS_EVENTS__TOTAL_WAITS_total`。
对于同一数值列混合累计值和瞬时值的查询，按 SQL 的 `NAME` 标签精确选择：

```json
"label_columns": ["NAME"],
"value_columns": ["VALUE"],
"counter_rows": {"VALUE": ["commits", "rollbacks"]}
```

混合列同时导出原 Gauge 和选中 NAME 对应的
`<原指标名>_counter_total` Counter；不要把两者相加。未选中的行不会生成 Counter。
`counter_rows` 的列名必须大写，且不能与 `counter_columns` 指向同一结果列。数值列和 Counter 配置可引用原列名或 SQL 别名；是否对应同一数值列在采集时根据结果列信息校验，名称匹配多个结果列时报错，`--check-config` 不连接数据库验证该对应关系。
Counter 导出数据库累计值，数据库重启后允许归零。出现负值或非有限值时，移除异常样本，其余合法样本继续导出，本轮 `ograc_query_success=0`。

默认配置已将检查点的累计次数与耗时、等待事件的累计次数与耗时、Latch 的累计事件次数、等待统计的累计次数与耗时配置为 Counter，
并将全局统计、CR 统计中的累计行单独暴露为 Counter。内存、容量、当前会话、锁资源和慢 SQL 快照仍为 Gauge。
速率使用 `rate(...[5m])`。
DSS_TIME_STATS 为读清增量，按 Gauge 导出；配套看板直接展示增量，不使用 rate()。

BUFFER_PAGE_STATS 按 TYPE 求和；DRC_LOCAL_LOCK_INFO 按类型、状态、模式汇总 COUNT，状态和模式作为标签。

检查点 WAIT_COUNT 为全局累计值，看板按 TYPE 去重；Latch 睡眠次数命名为 SLEEPS；WAIT_STATS.TIME 按累计耗时导出。

## 排错

- **看板显示 No data**：先在 Prometheus/Grafana 中确认 `up` 的 `job` 标签和看板变量一致；确认抓取路径是 `/metrics/<id>`。
- **`ograc_db_up`、`ograc_query_*` 没有数据**：确认运行的是包含自监控指标的 jar，并检查 `/metrics/<id>` 是否返回这些指标。
- **`--check-config` 通过但运行后采集失败**：静态检查不连接数据库；请检查数据库网络、账号权限和 SQL 本身，并查看 `ograc_query_success`、`ograc_db_up` 及 Exporter 日志。

### 运行参数

| 顶层配置 | 默认值 | 允许范围（整数） | 含义 |
| --- | --- | --- | --- |
| collection_parallelism | 4 | 1～16 | 所有目标共用的采集并发上限 |
| connect_timeout_seconds | 5 | 1～30 秒 | JDBC 建连超时 |
| socket_timeout_seconds | 15 | 1～120 秒 | 网络读取超时 |

以上参数在 `multi-target.json` 顶层设置，所有目标共用。省略时使用默认值，修改后重启 Exporter。

`/metrics/<id>` 返回缓存；`/metrics_now/<id>` 刷新距上次成功超过 5 秒的查询，最多等待 10 秒后返回缓存。查询状态见 `ograc_query_success` 和最后成功时间。

### 数据库实例与主机面板联动

`config/grafana/detail.json` 的 CPU、内存和网络面板通过 `host_id` 关联数据库实例与主机。Prometheus 数据库目标和对应 node_exporter 目标配置相同的 `host_id`；不同主机使用不同值，同一主机上的多个数据库可共用。

修改 Prometheus 配置后校验并重载，使用最近 5 分钟的数据验证。

### 配置目录

配置模板位于 `config/`：`exporter/` 保存连接与查询配置，`prometheus/` 保存抓取配置，`grafana/` 保存看板。在源码目录中修改地址和凭据，通过 `-Dogracexporter.config=config/exporter/multi-target.json` 指定入口。查询文件路径相对于入口文件所在目录解析。
