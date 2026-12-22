# 数据库结构和迁移说明

本文配套前端 13 版、后端 22 版和 2026 年 12 月 19 日整理的 3307 资料。**不要把 `migrations/` 按文件名排序后批量执行。** 目录混合了旧结构、新结构、升级增量和依赖既有数据的变更。同日脚本还存在不同前提。本次只做静态比对，未连接数据库或执行 SQL。

## 按实际用途选择资料

| 用途 | 入口 | 使用边界 |
|---|---|---|
| 了解现场表、字段及索引 | [3307 表字典](../updates/2026-12-19_SmartWash现场版项目文档/数据库3307/README.md) | 现场盘点共 33 张表，含旧归档及现场追加的变更 |
| 评估独立空库 | [schema.sql](../../src/main/resources/schema.sql) | 文件声明面向独立空库的 MySQL 8.0.37 / 8.4。先在隔离环境核实版本和目标库。包含 32 个建表语句，以及列、约束、索引和触发器变更，不能叠加一遍历史增量 |
| 查旧库升级历史 | [旧七表基线](../../src/main/resources/db/legacy-compatible-base.sql)、[旧版增量起点](migrations/V20261026__upgrade_cleaning_v2.sql) | `src/main/resources/db/` 下为旧版基线、生成器输入和时间契约片段，不能收集后拼接为现场 22 版数据库 |
| 评估运行详情索引 | [可选索引说明](optional/README.md) | 现场已核实建过，先查已有索引，避免重复创建 |

## 空库还缺什么

[应用配置](../../src/main/resources/application.yml) 中 `spring.sql.init.mode` 为 `never`。启动应用不会自动完成这些步骤。空库脚本不附带真实账号、采集来源、系统及设备档案、业务数据或私有配置。具备启动所需的环境、权限与初始配置后，仍需独立验收相关功能。

| 现场存在的对象 | 与空库脚本的差异 |
|---|---|
| `sw_history_evidence_archive` | [旧历史证据归档](../updates/2026-12-19_SmartWash现场版项目文档/数据库3307/表字典/sw_history_evidence_archive.md) 未在空库脚本中创建。22 版主 Java 源码未见直接读写。无须为了凑齐表数导入现场归档 |
| `site_system.force_confirmation_password_hash` | 空库脚本缺少独立拉力确认字段。按实际缺项核对[字段增量](migrations/V20261127__force_confirmation_password.sql)及受控配置。[保存确认逻辑](../../src/main/java/com/company/project/security/ParameterPageAccess.java)在读取失败或未配置时返回 503。只加空列仍无法完成拉力确认。不得使用共享默认密码 |
| `ix_sample_run_quality` | 空库脚本未包含此可选索引。是否添加取决于查询计划及写入负载 |
| `rebuild_force_collection_days` | 空库脚本包含日期登记表，未创建该维护过程。涉及直接 SQL 隐藏或恢复轮次前，对照[可见性变更](migrations/V20261214__run_visibility.sql)及[可见日期维护](migrations/V20261214_02__visible_force_collection_days.sql)，不能以空库已建表推断维护过程可用 |

以上按文件和字段字典静态核对，不代表已在空库跑通安装或与现场逐项一致。

## 已有库先识别结构和历史版本

- 旧版 `cleaning_*`、`t_user` 与新版 `site_system`、`run_record` 对应不同结构。旧版增量不能直接套在 3307 的新版结构上。已有数据应先核对完整备份、恢复演练结果、时间口径及已完成迁移，逐项比较所需变更。
- [新表初始定义](migrations/V20261116__create_refactor_schema.sql)仅对应当时的独立新库。其后的[接入补充](migrations/V20261116_02__connect_runtime_schema.sql)依赖新表和迁移程序的字段存在性检查。SQL 注释提到的历史转换工具及私有运行环境不在这份资料中。
- [统计日登记](migrations/V20261118_03__daily_trend_rollup.sql)、[工时切换](migrations/V20261122_03__work_timing_settlement.sql)、[告警关联](migrations/V20261122__alarm_event_feed_and_run_code.sql)和[代表点迁移](migrations/V20261124__force_detail_v2_and_representatives.sql)含数据登记、写入或重算。应单独核实前置版本、停写条件、数据量和验收办法。日期过程会重建指定系统的登记数据，注意原脚本的事务和锁要求。

## 单独保管的项目

候选中保留 32 份迁移 SQL 和 1 份可选索引 SQL，均按原始内容复制。以下项目留在原维护环境。**旧库升级若跨过这些版本，应先取回对应历史资料并判断适用性，不能直接跳过缺失版本继续执行。**

| 未随包提供 | 对升级的影响 |
|---|---|
| `V20261029__runtime_beijing_time.sql` | 对旧运行表批量平移时间，要求原列确实采用 UTC。缺少时间契约和旧数据核验时，重复或错误平移会改变实际时间 |
| `V20261113__parameter_access_and_soft_delete.sql` | 含旧设置页默认口令摘要及多张旧表的逻辑删除变更。旧库必须另行核对列、访问控制及凭据初始化，新表的独立拉力确认字段另按上表处理 |
| `V20261113__remove_unused_history_tables.sql` | 包含删除旧表和旧列的操作，要求已启用正式历史、无残留数据和额外外键。保留旧结构的环境需另查兼容性 |
| `optional/verify_history_detail.py` 及原始复验说明 | 依赖私有轮次键、备份指纹和本机工具。仅保留通用复核要点及索引定义 |
| 账号初始化、现场转储和一次性补齐资料 | 不随项目分发。已部署系统的账号、权限和历史数据由现场另行保管 |
