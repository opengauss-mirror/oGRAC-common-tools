# BenchmarkSQL 的 oGRAC 适配补丁

提供 [BenchmarkSQL 上游源码](https://github.com/petergeoghegan/benchmarksql) 的 oGRAC 适配差异，运行源码和第三方 jar 不随本目录分发。

## 来源与许可

- 上游基线：`petergeoghegan/benchmarksql` 的 `3c907f4a71c93bdc229f15d45e7459f4c4ef6793`，`build.xml` 生成 `BenchmarkSQL-5.0.jar`。补丁只针对这个源码基线。
- 补丁遵循上游 [GNU GPLv2](https://www.gnu.org/licenses/old-licenses/gpl-2.0.html)，保留上游版权声明。

补丁提供 `nodeId` / `nodeCnt` 多客户端仓库分配、oGRAC 分区表和分区索引，以及数据装载和压测入口适配。修改文件清单见应用补丁后的 `OGRAC-CHANGES.md`。

## 获取源码并应用

需要 Git、curl、unzip、JDK 8 或以上版本、Ant。以下命令在 Linux 上执行，示例工作目录为 `/home`。

```bash
cd /home
git clone https://gitcode.com/opengauss/oGRAC-common-tools.git
curl -fL https://codeload.github.com/petergeoghegan/benchmarksql/zip/3c907f4a71c93bdc229f15d45e7459f4c4ef6793 -o benchmarksql-upstream.zip
unzip benchmarksql-upstream.zip
test ! -e benchmarksql_ograc
mv benchmarksql-3c907f4a71c93bdc229f15d45e7459f4c4ef6793 benchmarksql_ograc
cd benchmarksql_ograc
git apply --check /home/oGRAC-common-tools/tools/benchmarksql-ograc/benchmarksql-ograc.patch
git apply /home/oGRAC-common-tools/tools/benchmarksql-ograc/benchmarksql-ograc.patch
```

`git apply --check` 无输出且返回 0 后再应用，已应用补丁的目录不要重复执行。补丁只修改工作目录文件，不连接数据库。

## 编译与使用

1. 将 [log4j 1.2.17](https://archive.apache.org/dist/logging/log4j/1.2.17/) 的 jar 放入 `lib/`。另行准备与 oGRAC 版本匹配的 JDBC 驱动（以 `8.0.0-RC1` 为例）：从 [官方测试包目录](https://download-opengauss.osinfra.cn/archive_test/8.0.0-RC1/) 按操作系统和架构选择 JDBC 包并解压，或从 [openGauss-connector-jdbc 仓库](https://gitcode.com/opengauss/openGauss-connector-jdbc) 获取对应版本源码，执行 `bash build.sh`，产物位于 `output/`。将 `opengauss-jdbc-8.0.0-RC1.jar` 放入 `lib/postgres/`，移除上游自带的旧 PostgreSQL JDBC 驱动。
2. 在源码根目录执行 `ant`，生成 `dist/BenchmarkSQL-5.0.jar`。
3. 编辑 `run/ograc_run.og` 的连接地址、端口、用户及密码，将配置文件权限设为 `600`。`db=postgres` 保持不变，将 `driver` 改为 `org.opengauss.Driver`。
4. 在 `run/` 目录执行装载和测试命令：

   ```bash
   sh runDatabaseBuild.sh ograc_run.og
   sh runBenchmark.sh ograc_run.og
   ```

装载会在目标用户下创建表、导入数据并建索引，请使用专用测试用户。多客户端压测时配置不同的 `nodeId`（从 0 开始），`nodeCnt` 为客户端总数，`warehouses` 必须能被 `nodeCnt` 整除。

脚本使用 `/usr/bin/java`，`runBenchmark.sh` 默认绑核范围为 `numactl -C 160-239,240-319`；请按实际 JDK 路径和 CPU 布局调整。此版本依赖旧版 log4j，仅用于隔离测试环境。
