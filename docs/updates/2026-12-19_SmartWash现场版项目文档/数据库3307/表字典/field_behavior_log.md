# 旧现场行为日志 · `field_behavior_log`

[返回数据库目录](../README.md) · [模块 7 导出、旧数据与预留功能](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

旧结构按现场对象和变化记录状态、证据及关联信息。

**主键**　`id`　　**字段**　19 个　　**索引**　6 个　　**12 月 18 日盘点**　23,674 行

## 在系统里的用途

**后端业务**　22 版主 Java 源码未找到直接表名读写。鉴权通过后的旧行为历史查询返回 410。当前现场记录主要查看文件日志。

**前端页面**　旧点位历史链接改到实时点位。实时值从现场诊断接口取得。

**核对要点**　12 月 18 日盘点时仍有历史行。表存在、历史行存在、当前代码仍写入是三个独立问题。该表与 MySQL 二进制日志、浏览器活动记录用途各异。

对应代码见 [SuperBehaviorLogQueryService](../../../../../src/main/java/com/company/project/presentation/web/SuperBehaviorLogQueryService.java)、[ForceDataQueries](../../../../../src/main/java/com/company/project/repository/cleaning/ForceDataQueries.java)。

后端分册见[拉力数据管理](../../后端22版/17_拉力数据管理.md)、[日志与现场诊断](../../后端22版/18_日志与现场诊断.md)。前端分册见[告警弹窗与事件历史](../../前端13版/14_告警弹窗与事件历史.md)、[实时点位与现场诊断](../../前端13版/18_实时点位与现场诊断.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 现场行为日志主键 |
| 2 | `system_id` | `BIGINT` | 否 | — | 业务所属系统，逻辑关联 site_system.id |
| 3 | `source_id` | `BIGINT` | 否 | — | 采集来源，逻辑关联 data_source.id |
| 4 | `object_type` | `VARCHAR(24)` | 否 | — | SYSTEM、POWER_DEVICE 或具体部件类型 |
| 5 | `object_id` | `BIGINT` | 否 | — | 按对象类型关联相应主键 |
| 6 | `object_name_snapshot` | `VARCHAR(150)` | 否 | — | 变化时对象名称 |
| 7 | `behavior_type` | `VARCHAR(32)` | 否 | — | 状态方向通信等固定变化类型 |
| 8 | `before_state` | `JSON` | 是 | `NULL` | 变化前业务状态，首次观察可空 |
| 9 | `after_state` | `JSON` | 否 | — | 变化后业务状态 |
| 10 | `raw_snapshot` | `JSON` | 否 | — | 有限原始证据及来源批次身份 |
| 11 | `converted_snapshot` | `JSON` | 否 | — | 对应换算结果和质量 |
| 12 | `occurred_at` | `DATETIME(3)` | 否 | — | 变化观察时间，UTC |
| 13 | `run_id` | `BIGINT` | 是 | `NULL` | 有证据时逻辑关联 run_record.id |
| 14 | `operation_id` | `BIGINT` | 是 | `NULL` | 有证据时逻辑关联 operation_record.id |
| 15 | `config_version_id` | `BIGINT` | 否 | — | 逻辑关联 system_config_version.id |
| 16 | `dedupe_key` | `VARCHAR(128)` | 否 | — | 补充字段为来源会话批次、对象和变化类型生成的稳定事件键 |
| 17 | `created_at` | `DATETIME(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 保存时间，UTC |
| 18 | `event_snapshot` | `JSON` | 是 | `NULL` | 行为和连接变化的标准事件快照 |
| 19 | `retention_class` | `VARCHAR(16)` | 否 | `'ORDINARY'` | ORDINARY 普通30天，EVIDENCE 必要连接与审计证据 |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 业务关联 | 按系统主键限定范围 |
| `source_id` | [data_source](data_source.md) · `id` | 业务关联 | 来源主键，与来源编码分开 |
| `object_id` | [site_system](site_system.md) · `id` | 按类型匹配 | 先核对 `object_type`，仅在类型对应时匹配 |
| `object_id` | [power_device](power_device.md) · `id` | 按类型匹配 | 先核对 `object_type`，仅在类型对应时匹配 |
| `object_id` | [device_component](device_component.md) · `id` | 按类型匹配 | 先核对 `object_type`，仅在类型对应时匹配 |
| `run_id` | [run_record](run_record.md) · `id` | 业务关联 | 按同一轮关联，另核对系统范围 |
| `operation_id` | [operation_record](operation_record.md) · `id` | 业务关联 | 按账号身份核对，页面通常显示名称 |
| `config_version_id` | [system_config_version](system_config_version.md) · `id` | 业务关联 | 配置记录主键，与业务版本序号不同 |

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_behavior_dedupe` | 唯一 | `source_id, dedupe_key` |
| `ix_behavior_object` | 普通 | `object_type, object_id, occurred_at, id` |
| `ix_behavior_operation` | 普通 | `operation_id` |
| `ix_behavior_run` | 普通 | `run_id, occurred_at, id` |
| `ix_behavior_time` | 普通 | `system_id, occurred_at, id` |

全备记录的 CHECK 约束名称有 `ck_behavior_object`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
