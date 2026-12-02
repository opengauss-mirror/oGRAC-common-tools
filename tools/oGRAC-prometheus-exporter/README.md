# oGRAC Prometheus Exporter

`oGRAC-prometheus-exporter` 是一个面向 oGRAC 数据库的 Prometheus exporter。它通过 JDBC 连接 oGRAC 集群，按配置执行 SQL 查询，并通过 HTTP 接口暴露 Prometheus 可采集的数值型指标。

内置查询配置提供 22 条采集 SQL，默认启用 21 条，覆盖会话、内存、检查点、用户、系统状态、数据/日志文件、表统计、等待事件、latch、buffer pool、DRC/DSS 和慢 SQL 等指标。新增指标通常只需要修改查询配置，不需要改 Java 代码。

主机看板位于`config/grafana/node.json`。从仓库根目录执行构建前，先进入工具目录：

```bash
cd tools/oGRAC-prometheus-exporter
```

## 构建

项目默认使用官方 JDBC `8.0.0-RC1`。

连接层不再为每条 SQL 向 `DriverManager` 注册新驱动，而是直接使用配置的驱动实例。同一目标的探活与查询共享连接失败退避：失败后依次等待 5、10、20、40、60 秒，之后上限为 60 秒；成功后重置，其他目标和已有正常连接不受影响。退避只限制重连，不修改 SQL 采集间隔，实际重试还要等待下一次调度。

此修复需要更换 JAR 并重启 Exporter 才生效；配置热重载不能替换已加载的驱动类。不会自动释放旧进程已经泄漏的描述符。

需要 JDK 8 及以上、Maven 3.6 及以上：

默认使用官方 JDBC 依赖 `org.opengauss:opengauss-jdbc:8.0.0-RC1`。

```bash
mvn clean package
```

构建会先运行单元测试，然后在 `target/` 生成两个 jar：

- `ograc-prometheus-exporter-1.0.0.jar`：普通 jar；
- `ograc-prometheus-exporter-1.0.0-jar-with-dependencies.jar`：包含依赖，可直接运行。

跳过测试可以用 `mvn -DskipTests package`。

## 运行

单目标配置：

```bash
java -Dogracexporter.config=/path/to/config.json \
  -jar target/ograc-prometheus-exporter-1.0.0-jar-with-dependencies.jar
```

不指定 `ogracexporter.config` 时读取当前目录的 `config.json`；文件不存在时会询问是否用内置模板生成。

默认监听 `9853`。单目标模式提供以下接口：

| 路径 | 说明 |
| --- | --- |
| `/metrics` | 返回最近一次采集到的指标 |
| `/metrics_now` | 距上次成功采集超过 5 秒时重新采集，然后返回指标 |
| `/` | 等价于 `/metrics`，兼容旧抓取配置 |

多目标模式的接口是 `/metrics/<id>` 和 `/metrics_now/<id>`，见下节。

启动前可以先做静态配置检查，不启动 HTTP，也不会连接数据库：

```bash
java -Dogracexporter.config=/path/to/config.json \
  -jar target/ograc-prometheus-exporter-1.0.0-jar-with-dependencies.jar --check-config
```

检查内容包括目标定义、`jdbc_url` 是否以 `jdbc:` 开头、`driver_class` 是否可加载、`username`/`password` 是否存在，以及查询定义能否解析。成功时输出 `Configuration is valid: targets=... queries=... port=...` 并返回 0；失败返回 1。它不验证 SQL 是否能在目标数据库执行，也不校验账号密码是否正确，这些仍需查看运行中的 `ograc_db_up`、`ograc_query_success{query="..."}`。

## 一个 Exporter 进程监控多个目标

仓库的 `config/exporter/` 目录提供了一套可直接复制修改的配置：

- `multi-target.json`：总配置，统一维护运行参数和各数据库的连接信息；
- `config.json`：所有目标共用的查询定义，包含默认的 21 条采集 SQL。

添加数据库时只需在总配置中增加一个目标，不必复制 SQL。更短的说明见 `config/exporter/README.md`。

Linux 上可以这样复制、编辑并检查配置：

```bash
mkdir -p /opt/ograc-exporter
cp -a tools/oGRAC-prometheus-exporter/config/exporter/. /opt/ograc-exporter/
vi /opt/ograc-exporter/multi-target.json
java -Dogracexporter.config=/opt/ograc-exporter/multi-target.json \
  -jar /path/to/ograc-prometheus-exporter-1.0.0-jar-with-dependencies.jar --check-config
java -Dogracexporter.config=/opt/ograc-exporter/multi-target.json \
  -jar /path/to/ograc-prometheus-exporter-1.0.0-jar-with-dependencies.jar
```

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

目标 `id` 只能包含字母、数字、下划线和连字符，且必须唯一；ID 转成环境变量前缀后也不能重复（例如 `a-b` 和 `a_b` 都会变成 `A_B`）。`driver_class` 可按目标单独指定，默认是 `org.opengauss.Driver`。原有的 `targets[].config_file` 格式仍受支持；若同时指定目标级 `config_file`，它会覆盖总配置中的 `query_config_file`，适用于该目标需要独立 SQL 的情况。

多目标模式下建议每个目标都填写 `hostname`：目标不会继承总配置的 `hostname`，缺省时会回退到本机主机名，多个目标的 `hostname` 标签可能相同。

多目标模式为每个目标使用独立的连接池、探活线程和指标注册表，SQL 采集共用有界线程池，避免不同数据库的同名指标相互覆盖。接口分别为 `/metrics/<id>` 和 `/metrics_now/<id>`，例如 `http://localhost:9853/metrics/cluster_a_db1`；`id` 不存在时返回 404。此模式不提供未指定目标的 `/metrics`、`/metrics_now` 聚合接口，访问这两个路径会返回 404。

多目标配置可以用目标专属环境变量覆盖数据库连接项。目标 ID 转成大写，并将 `-` 替换为 `_`：

| 环境变量 | 目标配置字段 |
| --- | --- |
| `OGRAC_TARGET_CLUSTER_A_DB1_JDBC_URL` | `jdbc_url` |
| `OGRAC_TARGET_CLUSTER_A_DB1_USER` | `username` |
| `OGRAC_TARGET_CLUSTER_A_DB1_PASSWORD` | `password` |
| `OGRAC_TARGET_CLUSTER_A_DB1_DRIVER_CLASS` | `driver_class` |
| `OGRAC_TARGET_CLUSTER_A_DB1_HOSTNAME` | `hostname` |

例如 `cluster_a_db1` 对应上表的 `CLUSTER_A_DB1`。多目标模式不会把单目标用的 `OGRAC_JDBC_URL`、`OGRAC_USER`、`OGRAC_PASSWORD`、`OGRAC_DRIVER_CLASS` 或 `OGRAC_HOSTNAME` 同时覆盖到所有目标；全局 `OGRAC_EXPORTER_PORT`（以及 `PORT`）仍可覆盖总配置的端口。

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
          exporter_target_id: "cluster_a_db2"
          instance: "cluster-a/db2"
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

这里保留 `job_name: "ograc"`，现有看板的实例变量和 `ograc-health.rules.yml` 中的默认 `job="ograc"` 选择器可以直接匹配；如果使用别的 `job_name`，需要同步调整看板变量和规则选择器。

## 运行中重载配置

Exporter 启动时读取管理令牌，重载接口只接受来自本机回环地址的 `POST`，并要求 Bearer 令牌。

Linux 上启动前设置令牌：

```bash
export OGRAC_EXPORTER_RELOAD_TOKEN="$(openssl rand -base64 32)"
java -Dogracexporter.config=/path/to/multi-target.json \
  -jar target/ograc-prometheus-exporter-1.0.0-jar-with-dependencies.jar
```

Windows PowerShell 可以这样启动：

```powershell
$env:OGRAC_EXPORTER_RELOAD_TOKEN = "change-me-to-a-long-random-string"
Start-Process -FilePath java `
  -ArgumentList "-Dogracexporter.config=C:\path\multi-target.json",
                "-jar", "C:\path\ograc-prometheus-exporter-1.0.0-jar-with-dependencies.jar" `
  -WorkingDirectory "C:\path" `
  -RedirectStandardOutput ".\exporter.out.log" `
  -RedirectStandardError ".\exporter.err.log" `
  -WindowStyle Hidden
```

保存配置后发送重载请求：

```bash
curl -fsS -X POST \
  -H "Authorization: Bearer $OGRAC_EXPORTER_RELOAD_TOKEN" \
  http://127.0.0.1:9853/-/reload
```

```powershell
$headers = @{ Authorization = "Bearer $env:OGRAC_EXPORTER_RELOAD_TOKEN" }
Invoke-RestMethod -Method Post -Uri "http://127.0.0.1:9853/-/reload" -Headers $headers
```

行为说明：

- 未设置 `OGRAC_EXPORTER_RELOAD_TOKEN` 时重载接口禁用，返回 503；非本机回环地址返回 403；令牌不正确返回 401。
- 配置会先重新读取并校验，失败时返回 400，并继续使用旧配置。
- 内容未变化的目标保留现有采集任务和指标；新增或修改的目标会重新初始化，删除的目标会停止。成功时返回 `Configuration reloaded: targets=... changed=...`。
- 修改查询、SQL 执行超时 `timeout_seconds`、`interval` 等可以通过重载生效；修改监听端口、三个运行参数或切换单/多目标模式需要重启。
- 令牌在启动时读取，修改环境变量后需要重启才生效。
- 如果 Prometheus 使用静态目标，增删目标后还需同步修改 Prometheus 配置并重载 Prometheus。

## 配置文件

默认读取当前目录下的 `config.json`。也可以通过 Java 系统属性指定配置文件路径：

```bash
java -Dogracexporter.config=/path/to/config.json \
  -jar target/ograc-prometheus-exporter-1.0.0-jar-with-dependencies.jar
```

顶层字段：

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `port` | integer | 否 | HTTP 监听端口，默认 `9853`；环境变量和系统属性优先级更高 |
| `driver_class` | string | 否 | JDBC 驱动类，默认 `org.opengauss.Driver` |
| `jdbc_url` | string | 单目标必填 | JDBC 连接串 |
| `username` | string | 单目标必填 | 数据库用户名 |
| `password` | string | 单目标必填 | 数据库口令；建议用 `OGRAC_PASSWORD` 覆盖 |
| `hostname` | string | 否 | 内置 `hostname` 标签值；缺省依次取 `instance`、本机主机名，并去掉域名后缀 |
| `timeout_seconds` | integer | 否 | 查询超时，默认 `5` 秒；`0` 禁用；单条查询可覆盖 |
| `queries` | array | 单目标必填 | 查询定义，见下文 |
| `targets` | array | 多目标必填 | 目标定义；出现该字段即按多目标模式启动 |
| `query_config_file` | string | 多目标可选 | 公共查询配置路径，相对于总配置文件所在目录；目标级 `config_file` 未提供时必填 |

单目标最小配置示例：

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

其中 host1、host2 分别为两节点集群的 IP，port 为数据库端口。仓库中的 `config/exporter/config.json` 仅包含查询定义；多目标连接信息填写在 `multi-target.json`。首次自动生成的单目标配置包含连接占位符，部署前请替换；不要把生产口令提交到仓库，敏感项优先用环境变量覆盖。

## 环境变量

单目标模式下，敏感配置可以通过环境变量覆盖（环境变量优先于配置文件）：

| 环境变量 | 说明 |
| --- | --- |
| `OGRAC_JDBC_URL` | 覆盖 `jdbc_url` |
| `OGRAC_USER` | 覆盖 `username` |
| `OGRAC_PASSWORD` | 覆盖 `password` |
| `OGRAC_HOSTNAME` | 覆盖内置 `hostname` 标签值 |
| `OGRAC_DRIVER_CLASS` | 覆盖 `driver_class` |
| `OGRAC_EXPORTER_PORT` | 覆盖 HTTP 监听端口，优先级最高 |
| `PORT` | 通用端口变量；优先级低于 `OGRAC_EXPORTER_PORT`，高于 `ogracexporter.port` 和配置文件 |
| `OGRAC_EXPORTER_RELOAD_TOKEN` | 热重载令牌；启动时读取，未设置则禁用重载 |

端口优先级从高到低：`OGRAC_EXPORTER_PORT` → `PORT` → Java 系统属性 `ogracexporter.port` → 配置文件 `port` → 默认 `9853`。

监听端口必须为 1～65535 的整数。配置文件中的 `port` 仅接受 JSON 整数，不接受字符串、小数或 `null`；环境变量和 Java 系统属性使用十进制整数字符串。按上述优先级选中的端口值无效时，启动和 `--check-config` 均报错，不再回退到较低优先级或默认端口。低优先级的配置值被覆盖时不参与端口校验。

多目标模式使用 `OGRAC_TARGET_<ID>_...` 形式的目标级变量，不使用上面单目标的 `OGRAC_JDBC_URL` 等变量；具体见“一个 Exporter 进程监控多个目标”。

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
| `sql` | string | 是 | 要执行的 SQL；可用 `; `（分号加空格）分隔多条语句，前面的语句先按查询执行，最后一条用于采集 |
| `name` | string | 否 | 采集器名称，用于 `ograc_query_*` 的 `query` 标签；缺省时用 `prefix` 或 `query_<序号>`，重复名称追加 `#2` 等序号 |
| `interval` | integer | 否 | 采集间隔，单位秒；不填时启动后只采集一次 |
| `timeout_seconds` | integer | 否 | SQL 超时，单位秒；覆盖顶层同名设置，`0` 禁用 |
| `prefix` | string | 否 | 指标名前缀；不填时指标名只使用结果列名 |
| `enabled` | boolean | 否 | 是否启用该采集器，默认启用 |
| `multi_row` | boolean | 否 | 是否使用第一列的值作为指标名的一部分（行名），并处理所有行 |
| `labels` | object | 否 | 采集器静态 Prometheus 标签；值支持 `@hostname` 占位符 |
| `include_builtin_labels` | boolean | 否 | 是否包含内置 `hostname` 标签，默认包含 |
| `include_hostname` | boolean | 否 | 是否在指标名前加 `hostname__` 前缀（兼容旧配置），默认不加 |
| `label_columns` | array | 否 | 作为 Prometheus 标签的结果列；别名 `label_names` |
| `value_columns` | array | 否 | 作为指标值导出的结果列；别名 `numeric_columns` |

结果列的处理规则：

- 指标名形如 `[hostname__]prefix__[行名__]列名`，只把数值型结果写入指标值；列名和行名中的非法字符会被去除。
- 设置 `value_columns` 时，列出的列作为指标值，其余结果列作为标签；存在标签列时处理所有行，否则默认只处理第一行（可用 `multi_row` 处理所有行）。此时 `label_columns` 被忽略。
- 只设置 `label_columns` 时，列出的列作为标签，其余数值列作为指标值，所有行都会处理。
- 两者都不设置时，数值列作为指标值；默认只处理第一行，设置 `multi_row` 后处理所有行，并用第一列的值作为行名。
- `include_hostname` 只影响指标名，不影响标签；`include_builtin_labels` 只影响内置 `hostname` 标签。

### 采集超时

顶层 `timeout_seconds` 不填时默认 5 秒。单条查询不填则继承顶层值；可为耗时较长的查询单独调大，或设为 `0` 禁用。修改后重启 Exporter，或在启用热重载时调用 `/-/reload`（端口和单/多目标模式除外）。

对 `jdbc:oGRAC:` 驱动，Exporter 从 JDBC 连接就绪后开始计时，到期关闭该任务的专用连接，标记本轮失败并在下轮重连。不保证数据库立即停止服务端 SQL。其他 JDBC 驱动使用 `Statement.setQueryTimeout`，按语句生效，依赖驱动实现。这个选项不设置 JDBC 建连超时，也不是 Prometheus 的 `scrape_timeout`。数据库探活在连接就绪后仍使用独立的 5 秒期限。

多目标模式下，查询超时在公共查询配置（`query_config_file`）或目标级 `config_file` 的顶层设置，总配置里的 `timeout_seconds` 不参与。

## 默认指标

内置查询配置默认采集以下 21 组指标（`prefix` 或查询名）：

- 会话与系统：`SESSION_ACTIVE_STATUS`、`SESSION_GLOBAL_STATUS`、`USERS`、`HIT_RATIO_STATS`、`MEMORY_USAGE_STATS`、`CKPT_STATUS`
- 文件与表：`CR_FILE_STATS`、`DATA_FILE_STATS`、`LOG_FILE_STATS`、`DB_TABLE_STATS`
- 等待与闩锁：`SYS_EVENTS`、`LATCH_STATS`、`WAIT_STATS`
- 缓冲与 DRC：`BUFFER_POOL_STATS`、`BUFFER_PAGE_STATS`、`DRC_INFO_STATS`、`DRC_RES_RATIO`、`DRC_BUF_SUMMARY`、`DRC_LOCAL_LOCK_INFO`

DRC 缓冲页默认使用 `DRC_BUF_SUMMARY`：每 300 秒聚合一次 `DV_DRC_BUF_INFO`，单次超时 15 秒，只导出页面总数、最长队列、平均队列和排队页面数。空视图返回四个零值；采集失败仍由 `ograc_query_success` 区分。聚合仍需遍历视图，不保证数据库端执行廉价，部署前应实测耗时。

逐页明细 `DRC_BUF_INFO` 默认 `enabled: false`，对应明细面板默认无数据。不要为消除 No data 而直接开启百万页面的全量导出；排障明细应先设计数据库端过滤和行数上限，并处理历史页面标签清理。

已有部署需要同步更新实际使用的查询配置和看板 JSON。修改仓库模板不会自动修改运行中的配置；启用安全重载时调用 `POST /-/reload`，否则重启 Exporter。Prometheus 抓取地址和路径不变，不需要为本次调整重启 Prometheus。
- DSS 与慢 SQL：`DSS_TIME_STATS`、`SLOW_SQL`

指标名由 `prefix`、行名和结果列名拼成，例如 `SESSION_ACTIVE_STATUS__ACTIVE_COUNT`。

## Exporter 自监控

Counter 出现负数或非有限值时，只移除对应标签下的异常样本（包括上轮旧值），继续导出同一查询中的其他有效样本，并记录目标、查询、列名和值。本轮 `ograc_query_success` 为 0，最后成功时间保持不变；数据恢复正常后自动恢复。SQL 执行失败、超时等错误仍会清理该查询的全部业务指标。此处理不会把错误的数据库累计值还原成正确值。

`BUFFER_POOL_STATS` 使用 `NAME` 和数据库视图提供的 `ID` 区分缓冲池，避免同名缓冲池相互覆盖。配套看板按实例、主机和池名汇总页数，并用汇总后的脏页数/总页数计算比例。已有部署需要更新 JAR、实际使用的查询配置（新增 `ID` 标签和 SELECT 列）及看板；仅替换 JAR 无法修复旧查询缺少唯一标签的问题。自定义查询返回多行时，也必须使用能唯一标识每行的标签组合。

单目标 `/metrics`、多目标 `/metrics/<id>` 会自动暴露以下指标，无需新增 SQL 或修改现有看板配置：

| 指标 | 含义 |
| --- | --- |
| `ograc_db_up` | 独立 JDBC 连接执行 `SELECT 1 FROM SYS.SYS_DUMMY` 是否成功（1/0）；每次探活结束后间隔 15 秒再探测 |
| `ograc_query_success{query="..."}` | 最近一次采集是否成功（1/0）；成功返回零行也算成功 |
| `ograc_query_last_success_timestamp_seconds{query="..."}` | 最后一次成功采集的 Unix 时间戳（秒），从未成功时为 0，失败不覆盖 |
| `ograc_query_duration_seconds{query="..."}` | 最近一次已完成采集尝试的耗时（秒），含 JDBC 执行及结果处理 |

首次采集完成前，查询状态和耗时均为 0。`query` 标签取配置的 `name`，缺省时用 `prefix` 或 `query_<序号>`，重复名称追加 `#2` 等序号。Prometheus 自带的 `up` 仅表示是否抓到了 Exporter；即使数据库启动时不可达，Exporter 仍提供 `/metrics` 并在后台重试。

多目标模式下每个目标有独立的指标注册表，这些健康指标不带 `target` 标签，通过抓取路径（`/metrics/<id>`）和 Prometheus 的 `instance` 标签区分。数据库探活失败日志按目标限频（60 秒一次），避免连接故障时反复刷屏。

## Prometheus 配置示例

配置目录提供完整部署模板 `config/prometheus/prometheus.yml`，仅保留两个节点作为示例，包含全局周期、Prometheus 自监控、Pushgateway、node_exporter、单/多目标数据库抓取和健康告警规则。模板中的 IP、Prometheus 自监控端口（示例为 9090）和规则路径均需按实际部署修改；不使用的抓取目标应删除。

数据库抓取统一使用 `job_name: ograc`，与配套告警规则一致。多目标设置 `exporter_target_id`，其值必须与 Exporter JSON 的 `targets[].id` 完全一致；单目标不设置该标签，使用 `/metrics`。每个数据库实例应使用唯一的 `instance`。

模板的 Alertmanager 地址默认是空列表，不发送通知。如需邮件通知：

1. 部署独立的 Alertmanager，将 `config/alertmanager/alertmanager.yml` 作为其配置模板，填写发件 SMTP 地址、账号、密码或授权码，以及 `receivers[].email_configs[].to` 收件地址。示例使用 587 端口的 STARTTLS，其他方式以邮件服务商要求为准。限制实际凭据文件的访问权限，不要将真实凭据提交到仓库。
2. 将 Prometheus 配置中 `alerting.alertmanagers[].static_configs[].targets` 改为实际 Alertmanager 地址，例如 `["127.0.0.1:9093"]`。只有两者位于同一网络命名空间时才使用回环地址。
3. 部署健康规则到 `rule_files` 指定位置，运行 `promtool check config <Prometheus配置文件>` 和 `amtool check-config <Alertmanager配置文件>`，通过后让两个服务加载配置。
4. 在 Prometheus 的 `/alerts` 页面检查告警状态，在 Alertmanager 的 Web 页面（默认端口 9093）检查告警接收情况。邮件发送还要求 Alertmanager 能访问 SMTP 服务器。

以下是仅采集一个数据库实例的最小配置片段，不包含上述完整部署和邮件通知配置：

单目标示例：

```yaml
rule_files:
  - "/etc/prometheus/ograc-health.rules.yml"

scrape_configs:
  - job_name: "ograc"
    metrics_path: "/metrics"
    static_configs:
      - targets:
          - "127.0.0.1:9853"
```

`rule_files` 要加到实际运行的 Prometheus 配置的顶层，而不是本仓库里的示例文件。规则文件建议写绝对路径，避免依赖 Prometheus 进程的工作目录（容器部署时尤其容易找不到文件）。

### 采集健康看板和告警

1. 在 Grafana 导入或更新 `detail.json`，使用现有 Prometheus 数据源。该看板底部的「采集健康」与业务面板共用「实例」变量；实例列表来自 `up`，默认匹配 `ograc` 和 `ograc_exporter`。如果使用其他 `job_name`，同步调整实例变量和健康面板中的 `job` 选择器。
2. 在 Prometheus 服务器上部署 `ograc-health.rules.yml`，将它加入实际使用的 Prometheus 配置的顶层 `rule_files`。规则默认使用 `job="ograc"`；如果实际抓取任务名是 `ograc_exporter`，建议改成 `job=~"ograc|ograc_exporter"`，与看板保持一致。
3. 用 `promtool check config <Prometheus配置文件>` 校验后重载 Prometheus。可在 Prometheus 的 Alerts 页查看状态；发送通知还需要配置 Alertmanager 和接收渠道。

三条规则分别是：

- `OgracExporterUnreachable`：抓不到 Exporter（`up == 0`，持续 2 分钟）。
- `OgracDatabaseProbeFailed`：抓取正常但数据库探活失败（`ograc_db_up == 0` 且 `up == 1`，持续 2 分钟）。
- `OgracKeyQueryStale`：数据库探活正常但关键查询 `SESSION_GLOBAL_STATUS` 最近 180 秒无成功记录，再等待 1 分钟。

Grafana 10.x 的 Alerting 页面不会读取 Prometheus 的 `rule_files`（它只展示 Grafana 管理的规则，以及 Mimir/Loki 这类带 ruler 的数据源规则）；要看 Prometheus 规则状态，请使用 Prometheus 的 `/alerts` 页面，或在 Grafana Explore 中查询 `ALERTS{alertstate=~"firing|pending"}`。较新的 Grafana 可以在 Prometheus 数据源中开启 `Manage alerts via Alerting UI` 后以只读方式展示 Prometheus 规则。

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
*/1 * * * * /path/to/tools/oGRAC-prometheus-exporter/scripts/ograc_lun_disk_textfile.sh
```

脚本会在 `$NODE_EXPORTER_TEXTFILE_DIR/ograc_lun_disks.prom` 生成以下指标：

- `ograc_lun_disk_present{disk="...",path="..."}`：单个预期 LUN 是否存在，`1` 表示存在，`0` 表示缺失。
- `ograc_lun_disk_present_total`：当前存在的 LUN 数。
- `ograc_lun_disk_expected_total`：预期 LUN 数。
- `ograc_lun_disk_all_present`：全部预期 LUN 是否都存在，`1` 表示全部存在。

## Grafana 看板

看板文件位于 `config/grafana/`：

- `detail.json`：单实例明细看板，实例变量匹配 `ograc`、`ograc_*`。

这些看板内的数据源名写死为 `prometheus-ograc`，导入时不会弹出数据源选择；请先确保 Grafana 中存在同名的 Prometheus 数据源，或在导入后修改面板数据源。导入方式：Grafana 左侧 **Dashboards → New → Import**，上传 JSON 后导入。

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

混合列保留原 Gauge 作为兼容查询，同时为选中的 NAME 暴露独立的
`<原指标名>_counter_total` Counter；不要把两者相加。未选中的行不会生成 Counter。
`counter_rows` 的列名必须大写，且不能与 `counter_columns` 重复。
Counter 使用数据库绝对值，不在每次抓取时累加；数据库重启后允许归零，负值或非有限值会使本次 SQL 采集失败。

默认配置已将检查点、等待事件、Latch、等待统计、DSS 累计次数与耗时配置为 Counter，
并将全局统计、CR 统计中的累计行单独暴露为 Counter。内存、容量、当前会话、锁资源和慢 SQL 快照仍为 Gauge。
`detail.json` 已同步使用新名称，速率仍用 `rate(...[5m])`。
看板优先查询新 Counter；升级前的时间段没有新指标时回退到旧指标名，保留历史数据展示。
混合列仅在整个新查询无数据时回退，避免把未选为 Counter 的瞬时行混入速率图。
新旧指标各自计算速率，不跨名称拼接样本，切换边界可能短暂缺少速率点。
升级时需替换 jar、同步实际使用的查询配置并重启 Exporter，然后重新导入看板；
Prometheus 的抓取地址未变时不需要重启。仅更新旧配置不会给旧 jar 增加 Counter 支持。

## 排错

- **看板显示 No data**：先在 Prometheus/Grafana 中确认 `up` 的 `job` 标签和看板变量一致；多目标模式确认抓取路径是 `/metrics/<id>`。
- **`ograc_db_up`、`ograc_query_*` 没有数据**：确认运行的是包含自监控指标的 jar，并检查 `/metrics` 或 `/metrics/<id>` 是否返回这些指标。
- **重载返回 503 / 403 / 401**：503 表示启动时没有设置 `OGRAC_EXPORTER_RELOAD_TOKEN`；403 表示请求不是从本机回环地址发出；401 表示 Bearer 令牌不正确。
- **`--check-config` 通过但运行后采集失败**：静态检查不连接数据库；请检查数据库网络、账号权限和 SQL 本身，并查看 `ograc_query_success`、`ograc_db_up` 及 Exporter 日志。

### 采集线程池与刷新等待

所有数据库目标共用一个固定采集线程池，默认最多同时运行 4 个查询。每个查询完成后等待自己的 interval 再调度；同一查询排队或执行时，定时调度和 HTTP 刷新复用该任务。队列满时定时调度稍后重试，HTTP 刷新返回已有缓存。健康探测保留独立线程与连接。

| 顶层配置 | 默认值 | 允许范围（整数） | 含义 |
|---|---|---|---|
| collection_parallelism | 4 | 1～16 | 全局同时执行的采集任务上限 |
| connect_timeout_seconds | 5 | 1～30 秒 | JDBC 建连超时 |
| socket_timeout_seconds | 15 | 1～120 秒 | 单次网络读取超时 |

以上三个选项统一配置在多目标入口 `multi-target.json` 顶层，所有目标共用，不在公共或独立查询文件中重复设置，也不放在 `targets[]` 中。未填写时使用默认值；显式 `null`、非整数、非正数和越界值均报错。启动、`--check-config` 和热重载读取配置时使用同一范围校验。修改运行参数后必须重启，热重载会明确拒绝。单目标模式仍在其唯一入口配置文件中设置这三个参数。

全局等待队列容量固定为 128，手动刷新等待固定为 10 秒，不再提供 `collection_queue_capacity`、`refresh_wait_seconds` 配置项。升级旧配置时，从所有配置位置删除这两项，即使旧值恰为 128、10 也应删除；保留时程序报错并提示固定值。将查询文件中的其余三个运行参数移至入口顶层。

这些范围用于限制误配置带来的资源占用，不是对任意目标数量和数据库负载的容量保证。默认值适用于常规部署，并发调高前应评估数据库连接配额和采集开销。官方 oGRAC 驱动的 loginTimeout 按 TCP 建连毫秒设置，其他驱动使用 connectTimeout；驱动是否执行这些属性取决于实现。

/metrics 直接返回缓存。/metrics_now 对距上次成功不超过 5 秒的查询复用缓存，对其他查询提交刷新，只等待当前目标，并且整个请求最多等待 10 秒（固定）。达到等待上限后返回当前缓存，后台任务继续执行。因此 5 秒是数据新鲜度门槛，10 秒是 HTTP 刷新的总等待预算。SQL 的 timeout_seconds 默认也是 5 秒，它限制连接就绪后的查询执行，与前两个值分别生效；设为 0 仅关闭 SQL 期限，网络读取超时仍生效。

执行中的查询独占连接，完成后归还各目标的空闲连接池；池的保留容量由程序按入口全局并发上限确定，无需在查询文件设置同名参数。异常连接丢弃。带前置 SQL 的查询完成后关闭连接，防止会话设置影响其他查询。目标移除或配置重载时注销旧任务并关闭旧连接池。

SQL 结果先暂存，完整读取且未超时后再更新缓存。SQL/IO 失败保留上次成功数据，同时更新查询健康状态；非法 Counter 样本仍单独剔除，其余合法样本继续更新。告警和看板应结合 ograc_query_success 和最后成功时间判断数据是否有效。

### 数据库实例与系统面板联动

数据库看板 detail.json 单独接入，本提交不提供该文件；下述联动依赖带有 host_id 过滤条件的新版看板。

数据库看板 detail.json 中的 CPU、内存和网络面板，通过隐藏变量 host_id 跟随实例选择。Prometheus 的数据库抓取目标和对应 node_exporter 目标必须配置相同的 host_id，例如数据库 instance=ograc_a 和主机 instance=node_a 都设置 host_id=host_a。对应示例见 prometheus.yml。

host_id 表示数据库实际运行的主机，与 exporter 进程所在主机无关；同一主机上的多个数据库可以共用 host_id。系统面板仅查询 job=node_exporter 的指标，原有 instance 名称不必修改。隐藏变量从所选数据库的 up 指标读取 host_id，然后过滤主机指标。

部署时先在实际使用的 Prometheus 配置中补齐两类目标的 host_id 并重新加载，等新标签被抓取后，再导入更新后的 detail.json。仅替换仓库模板不会改变已运行的 Prometheus 或 Grafana。未配置映射的实例会显示系统指标无数据；新增标签前的历史数据也没有 host_id，可切换到最近时段验证。

### 配置目录

所有配置模板仅在 config/ 下维护：exporter/ 保存连接与查询配置，prometheus/ 保存抓取与告警规则，alertmanager/ 保存通知配置，grafana/ 保存独立接入的看板。将 config/exporter/ 下的文件复制到实际运行目录，修改地址和凭据后，通过 -Dogracexporter.config 指定总配置；query_config_file 按总配置所在目录解析。构建时 Maven 将 config/ 自动打入 JAR，供首次启动生成默认模板，无需在 src/main/resources/ 保留副本。默认未指定配置时仍读取当前工作目录 config.json，兼容已有部署。修改包外配置无需重新打包。
