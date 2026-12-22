# 清洗系统档案 · `site_system`

[返回数据库目录](../README.md) · [模块 1 账号、系统与设备档案](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

一行定义一个清洗系统，保存公开编号、稳定运行键和系统级配置状态。

**主键**　`id`　　**字段**　19 个　　**索引**　4 个　　**12 月 18 日盘点**　1 行

## 在系统里的用途

**后端业务**　系统拓扑按来源定位系统，档案更新触发运行登记刷新。趋势修订、告警序号与工时切换边界也保存在本表。

**前端页面**　登录资料中的系统范围、首页系统名称、历史及数据管理的系统选择。

**核对要点**　system_code 可调整，runtime_key 用于运行身份，id 用于数据库关联。历史核对不能仅靠名称或当前编号。archive_snapshot 只覆盖部分档案属性。

对应代码见 [SchemaJdbc](../../../../../src/main/java/com/company/project/repository/cleaning/SchemaJdbc.java#L55)、[SystemArchiveRepository](../../../../../src/main/java/com/company/project/repository/device/SystemArchiveRepository.java#L33)、[ManagementArchiveStore](../../../../../src/main/java/com/company/project/repository/cleaning/ManagementArchiveStore.java#L51)。

后端分册见[设备档案与采集配置](../../后端22版/05_设备档案与采集配置.md)、[首页与实时推送](../../后端22版/16_首页与实时推送.md)。前端分册见[账号登录与路由权限](../../前端13版/05_账号登录与路由权限.md)、[首页实时数据与罐体展示](../../前端13版/06_首页实时数据与罐体展示.md)、[实时点位与现场诊断](../../前端13版/18_实时点位与现场诊断.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 系统稳定主键 |
| 2 | `system_code` | `VARCHAR(64)` | 否 | — | 系统展示编号，全局唯一且可修改 |
| 3 | `system_name` | `VARCHAR(100)` | 否 | — | 系统名称 |
| 4 | `ordinary_log_enabled` | `TINYINT` | 否 | `'0'` | 普通现场日志开关 |
| 5 | `tank_name` | `VARCHAR(100)` | 是 | `NULL` | 所属储罐名称，首期作为档案属性 |
| 6 | `enabled` | `TINYINT` | 否 | `'0'` | 启用采集与处理为0否、1是，发布配置后启用 |
| 7 | `created_at` | `DATETIME(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 创建时间，UTC |
| 8 | `updated_at` | `DATETIME(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 档案修改时间，UTC |
| 9 | `deleted` | `TINYINT` | 否 | `'0'` | 逻辑删除标志。0 为未删除，1 为已删除 |
| 10 | `runtime_key` | `VARCHAR(64)` | 是 | `NULL` | 不可编辑的运行身份。迁移保留旧 system_id |
| 11 | `archive_snapshot` | `JSON` | 是 | `NULL` | 储罐与清洁环等尚未独立建模的档案属性 |
| 12 | `parameter_password_hash` | `VARCHAR(255)` | 是 | `NULL` | 参数页现有二次验证密码哈希，不向普通接口返回 |
| 13 | `trend_backfill_verified_at` | `DATETIME(3)` | 是 | `NULL` | 首次公开趋势数据补齐通过核验的 UTC 时刻 |
| 14 | `trend_history_revision` | `BIGINT UNSIGNED` | 否 | `'0'` | 历史核对的修订序号，供并发读取和变更校验 |
| 15 | `trend_history_importing` | `TINYINT` | 否 | `'0'` | 旧历史导入标记，用于标识导入流程是否已经开启 |
| 16 | `alarm_change_sequence` | `BIGINT` | 否 | `'0'` | 本系统已提交的告警变更游标，与事件开启、结束序号配合 |
| 17 | `work_timing_cutover_ms` | `BIGINT` | 否 | `'0'` | 启用新工时口径的时刻，Unix 纪元毫秒 |
| 18 | `legacy_work_baseline_ms` | `BIGINT` | 否 | `'0'` | 切换时已计入的旧工时基线，单位为毫秒时长 |
| 19 | `force_confirmation_password_hash` | `VARCHAR(255)` | 是 | `NULL` | 拉力保存确认凭据的哈希，仅用于核验，不作为页面返回值 |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

**从其他表查回本表**

- [alarm_definition](alarm_definition.md) 的 `system_id` 对应本表 `id`（数据库外键）。
- [alarm_event](alarm_event.md) 的 `system_id` 对应本表 `id`（业务关联）。
- [alarm_event](alarm_event.md) 的 `object_id` 对应本表 `id`（按类型匹配），先核对 `object_type`，仅在类型对应时匹配。
- [component_sample](component_sample.md) 的 `system_id` 对应本表 `id`（业务关联）。
- [data_source](data_source.md) 的 `system_id` 对应本表 `id`（数据库外键）。
- [device_force_total](device_force_total.md) 的 `system_id` 对应本表 `id`（业务关联）。
- [export_task](export_task.md) 的 `system_id` 对应本表 `id`（业务关联）。
- [field_behavior_log](field_behavior_log.md) 的 `system_id` 对应本表 `id`（业务关联）。
- [field_behavior_log](field_behavior_log.md) 的 `object_id` 对应本表 `id`（按类型匹配），先核对 `object_type`，仅在类型对应时匹配。
- [force_collection_day](force_collection_day.md) 的 `system_id` 对应本表 `id`（业务关联）。
- [operation_record](operation_record.md) 的 `system_id` 对应本表 `id`（业务关联）。
- [operation_record](operation_record.md) 的 `target_id` 对应本表 `id`（按类型匹配），先核对 `target_type`，仅在类型对应时匹配。
- [period_height_summary](period_height_summary.md) 的 `system_id` 对应本表 `id`（业务关联）。
- [period_height_summary](period_height_summary.md) 的 `scope_id` 对应本表 `id`（按类型匹配），先核对 `scope`，仅在类型对应时匹配。
- [period_run_summary](period_run_summary.md) 的 `system_id` 对应本表 `id`（业务关联）。
- [power_device](power_device.md) 的 `system_id` 对应本表 `id`（数据库外键）。
- [run_height_summary](run_height_summary.md) 的 `system_id` 对应本表 `id`（业务关联）。
- [run_height_summary](run_height_summary.md) 的 `scope_id` 对应本表 `id`（按类型匹配），先核对 `scope`，仅在类型对应时匹配。
- [run_metric_summary](run_metric_summary.md) 的 `scope_id` 对应本表 `id`（按类型匹配），先核对 `scope`，仅在类型对应时匹配。
- [run_number_reservation](run_number_reservation.md) 的 `system_id` 对应本表 `id`（业务关联）。
- [run_record](run_record.md) 的 `system_id` 对应本表 `id`（业务关联）。
- [schedule_plan](schedule_plan.md) 的 `system_id` 对应本表 `id`（数据库外键）。
- [sw_history_evidence_archive](sw_history_evidence_archive.md) 的 `system_id` 对应本表 `id`（业务关联）。
- [system_config_version](system_config_version.md) 的 `system_id` 对应本表 `id`（数据库外键）。
- [system_last_state](system_last_state.md) 的 `system_id` 对应本表 `id`（数据库外键）。
- [system_parameter](system_parameter.md) 的 `system_id` 对应本表 `id`（数据库外键）。
- [system_work_cursor](system_work_cursor.md) 的 `system_id` 对应本表 `id`（业务关联）。
- [system_work_day](system_work_day.md) 的 `system_id` 对应本表 `id`（业务关联）。
- [system_work_interval](system_work_interval.md) 的 `system_id` 对应本表 `id`（业务关联）。
- [system_work_period](system_work_period.md) 的 `system_id` 对应本表 `id`（业务关联）。
- [system_work_settlement](system_work_settlement.md) 的 `system_id` 对应本表 `id`（业务关联）。
- [system_work_total](system_work_total.md) 的 `system_id` 对应本表 `id`（业务关联）。

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_site_runtime` | 唯一 | `runtime_key` |
| `uk_system_code` | 唯一 | `system_code` |
| `ix_system_list` | 普通 | `deleted, enabled, id` |

全备记录的 CHECK 约束名称有 `ck_ordinary_log_enabled`、`ck_system_flags`、`ck_trend_history_importing`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
