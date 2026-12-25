# tools/

会话外直接运行的工具，每个工具一个子目录，含脚本与一份简短 README。

- [`benchmarksql-ograc/`](benchmarksql-ograc/README.md)：BenchmarkSQL 的 oGRAC 适配补丁、上游源码获取与应用说明；补丁独立采用 GPLv2。

- [`ograc-sim-single/`](ograc-sim-single/README.md)：单机 Docker + LUN 模拟的 oGRAC 双节点开发环境。
- [`ograc-yat-single/`](ograc-yat-single/README.md)：单节点 YAT 全量周测、报告重建与 SCHD 计数；对应 [`ograc-test-yat-single`](../skills/ograc-test-yat-single/SKILL.md)。

- [`oGRAC-prometheus-exporter/`](oGRAC-prometheus-exporter/README.md)：数据库 Prometheus 指标采集、Grafana 数据库与主机看板、LUN 监控和告警配置。

脚本规范见 [`../CONTRIBUTING.md`](../CONTRIBUTING.md) 第 3 节。
