# SmartWash 后端 22 版

[项目导航](项目导航.md) · [全项目业务流程与接口对照](docs/updates/2026-12-19_SmartWash现场版项目文档/README.md) · [后端业务文档](docs/updates/2026-12-19_SmartWash现场版项目文档/后端22版/README.md) · [数据库资料](docs/database/README.md)

本目录保留现场版 308 份 Java 主源码和 [Maven 依赖声明](pom.xml)。`RunCommitStore`、`JdbcRuntimeHistoryDao`、`RuntimeHistory`、`DurableHistoryInbox`、`PlcDataIngress`、`CleaningStatisticsServiceImpl` 均取现场实现。未引入后续开发的 `HistoryWriterGuard` 及其专用测试。

此前现场比对使用 180 份可编译测试源码。本包单独保管其中 23 份现场联调用例、辅助程序和直接依赖，保留 157 份测试源码及 6 个测试专用资源。

## 编译与测试

在项目根目录使用 JDK 21.0.4 和 Maven 3.9.16，目标 Java 17。首次构建需要可用的依赖源或已准备好的本地缓存。

```sh
mvn -B -ntp package
```

默认测试不启用现场采集和实时持久化。构建会生成 `target/iot-platform-1.0.0.jar`。测试使用合成配置、临时目录和 H2 等隔离资源。在禁止动态加载测试代理的环境中，可给 Maven 传入 `-DargLine=-javaagent:<byte-buddy-agent-1.14.13.jar的本机路径>`。这只影响测试进程。

| 测试范围 | 运行条件 |
|---|---|
| 通用回归 | 保持现场数据库地址和外部设备参数未设置。测试专用点表、配置和跨日样例位于 `src/test/resources/sw22-fixtures/` |
| 独立 MySQL | 仅在隔离测试环境中将 `METER_IT_MYSQLD` 设为本机 MySQL 8 的 mysqld 可执行文件路径。不要设置 `METER_IT_JDBC_URL` 或提供现有库凭据。测试会创建临时实例并验证数据目录。Windows 建议使用全英文临时路径 |
| 多人历史导出 | 设置 `SMARTWASH_LARGE_EXPORT_TEST=1` 可执行模拟 360 轮与 10 个账号的工作簿复用测试 |
| 现场联调 | 不随本包提供现场采集器、真实账号、设备控制配置或生产库清理入口。默认测试也不运行需特定环境的 `*IT` |

## 私有规则怎样处理

[下行速度规则](src/main/resources/history/run-down-speed.properties) 和 [等待时长规则](src/main/resources/history/run-wait-seconds.properties) 是程序加载的必需资源。通用包保留两个空规则文件。没有命中规则时，历史导出不会按旧轮次补入这两类缺失值，已有记录照常使用。测试目录的同名文件只包含虚构键，不会进入生产 JAR。

需要还原 22 版报表时，先复制一份干净的构建目录，在**不受版本控制的私有副本**中将已核验的原始规则替换到 `src/main/resources/history/`，再重新打包。逐项比对 `BOOT-INF/classes/` 的 1,053 个类、14 个资源和 `BOOT-INF/lib/` 的 65 个依赖。不要直接改待提交目录中已纳入版本管理的文件。

## 部署前要单独准备

运行环境的数据库连接、签名密钥、设备点位、运行参数、外置维护配置及特定跨日例外均由现场单独管理。`src/test/resources/` 下的夹具只用于测试。启动前需要核实数据库结构、授权和现场配置。本项目的编译结果不能直接替换生产服务。

## 已知测试问题

旧式分阶段提交在确认前退出后，重放相同会话与序号可能无法恢复待确认记录。独立 MySQL 测试中的 [sameCheckpointReplayMustRestorePendingRunAfterOwnerExit](src/test/java/com/company/project/service/cleaning/RuntimePlan08DatabaseTest.java) 可复现。交付核验时后端 785 项用例中 784 项通过，1 项失败。现场版的独立明细提交与重复交付用例已通过。
