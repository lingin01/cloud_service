# 告警事件与恢复 · `alarm_event`

[返回数据库目录](../README.md) · [模块 4 告警定义与事件](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

一行跟踪一次告警从发生到解除的事实，以及独立的人工处理信息。

**主键**　`id`　　**字段**　34 个　　**索引**　11 个　　**12 月 18 日盘点**　0 行

## 在系统里的用途

**后端业务**　运行判定产生或更新事件，记录触发、恢复、变更序号及轮次关系。查询时按权限生成页面响应。

**前端页面**　后端保留告警查询。前端 13 版的独立告警入口被重定向，通用弹窗未挂载。

**核对要点**　event_state 描述现场条件，handling_status 描述人工处理。跨多轮告警可保留关联键。普通编码器诊断或操作日志不必产生一行告警。

对应代码见 [EventDataStore](../../../../../src/main/java/com/company/project/repository/cleaning/EventDataStore.java#L26)、[AlarmPopupStore](../../../../../src/main/java/com/company/project/repository/cleaning/AlarmPopupStore.java#L32)、[AlarmRuleStore](../../../../../src/main/java/com/company/project/repository/cleaning/AlarmRuleStore.java#L240)。

后端分册见[告警规则与事件](../../后端22版/15_告警规则与事件.md)、[日志与现场诊断](../../后端22版/18_日志与现场诊断.md)。前端分册见[告警弹窗与事件历史](../../前端13版/14_告警弹窗与事件历史.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 告警事件主键 |
| 2 | `event_code` | `VARCHAR(64)` | 否 | — | 事件唯一编号 |
| 3 | `system_id` | `BIGINT` | 否 | — | 业务所属系统，逻辑关联 site_system.id |
| 4 | `source_id` | `BIGINT` | 否 | — | 采集来源，逻辑关联 data_source.id |
| 5 | `object_type` | `VARCHAR(24)` | 否 | — | SYSTEM、POWER_DEVICE 或具体部件类型 |
| 6 | `object_id` | `BIGINT` | 否 | — | 由 object_type 判定是系统、动力设备还是部件的主键 |
| 7 | `object_name_snapshot` | `VARCHAR(150)` | 否 | — | 发生时对象名称 |
| 8 | `rule_id` | `BIGINT` | 是 | `NULL` | 旧规则行 ID。版本化告警由 guidance_snapshot 保存触发时解释 |
| 9 | `rule_version` | `BIGINT` | 否 | — | 触发时定义版本，不关联当前版本值 |
| 10 | `fault_code` | `VARCHAR(64)` | 否 | — | 当时标准故障码。通信类也使用稳定代码 |
| 11 | `severity` | `VARCHAR(16)` | 否 | — | NOTICE 或 SERIOUS |
| 12 | `title` | `VARCHAR(200)` | 否 | — | 当时标题，普通响应需隐藏真实越界数值 |
| 13 | `occurred_at` | `DATETIME(3)` | 否 | — | 首次可信发生或观察时间，UTC |
| 14 | `ended_at` | `DATETIME(3)` | 是 | `NULL` | 现场明确解除时间，UTC |
| 15 | `time_basis` | `VARCHAR(24)` | 否 | — | 时间依据。SOURCE_TIME 取来源时间，ADAPTER_OBSERVED 取适配器观测时间 |
| 16 | `event_state` | `VARCHAR(16)` | 否 | `'ACTIVE'` | ACTIVE 持续中、ENDED 已解除 |
| 17 | `run_id_at_trigger` | `BIGINT` | 是 | `NULL` | 触发时运行 ID，逻辑关联 run_record.id。无运行可空 |
| 18 | `trigger_snapshot` | `JSON` | 否 | — | 规则触发条件、配置版本、来源批次和有限原始及工程证据 |
| 19 | `end_snapshot` | `JSON` | 是 | `NULL` | 明确解除的有限现场证据 |
| 20 | `guidance_snapshot` | `JSON` | 否 | — | 发生时处理步骤和联系方式快照 |
| 21 | `handling_status` | `VARCHAR(16)` | 否 | `'UNHANDLED'` | UNHANDLED 未处理、ACKNOWLEDGED 已确认、HANDLED 已处理 |
| 22 | `handled_by` | `BIGINT` | 是 | `NULL` | 处理人，逻辑关联 user_account.id |
| 23 | `handled_at` | `DATETIME(3)` | 是 | `NULL` | 人工处理时间，UTC |
| 24 | `handling_note` | `VARCHAR(1000)` | 是 | `NULL` | 人工处理说明 |
| 25 | `revision` | `BIGINT` | 否 | `'1'` | 机器事件变更版本，乐观并发控制 |
| 26 | `handling_revision` | `BIGINT` | 否 | `'0'` | 人工处理独立版本 |
| 27 | `active_marker` | `TINYINT` | 是 | 存储生成列 | 生成列。ACTIVE 取 1，其他状态取 NULL，配合唯一键避免重复活动事件 |
| 28 | `created_at` | `DATETIME(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 创建时间，UTC |
| 29 | `updated_at` | `DATETIME(3)` | 否 | — | 机器事实变化时间，普通连续采集不刷新 |
| 30 | `event_snapshot` | `JSON` | 是 | `NULL` | 事件完整业务快照，不向普通用户直接返回 |
| 31 | `linked_run_keys` | `JSON` | 是 | `NULL` | 持续告警涉及的运行稳定身份，不依赖旧关联表 |
| 32 | `run_code` | `VARCHAR(64)` | 是 | `NULL` | 首次触发告警时能确认的自动运行轮号，用于现场核对 |
| 33 | `opened_change_sequence` | `BIGINT` | 是 | `NULL` | 告警开启时已提交的变更序号。切换机制前的记录可为空 |
| 34 | `ended_change_sequence` | `BIGINT` | 是 | `NULL` | 告警结束时已提交的变更序号。未结束或早期结束记录可为空 |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 业务关联 | 按系统主键限定范围 |
| `source_id` | [data_source](data_source.md) · `id` | 业务关联 | 来源主键，与来源编码分开 |
| `object_id` | [site_system](site_system.md) · `id` | 按类型匹配 | 先核对 `object_type`，仅在类型对应时匹配 |
| `object_id` | [power_device](power_device.md) · `id` | 按类型匹配 | 先核对 `object_type`，仅在类型对应时匹配 |
| `object_id` | [device_component](device_component.md) · `id` | 按类型匹配 | 先核对 `object_type`，仅在类型对应时匹配 |
| `rule_id` | [alarm_definition](alarm_definition.md) · `id` | 业务关联 | 仅兼容旧定义，触发时解释见事件快照 |
| `run_id_at_trigger` | [run_record](run_record.md) · `id` | 业务关联 | 告警触发时可确定的轮次 |
| `handled_by` | [user_account](user_account.md) · `id` | 业务关联 | 按账号身份核对，页面通常显示名称 |
| `linked_run_keys` | [run_record](run_record.md) · `record_key` | 快照内业务键 | 持续事件可涉及多个运行键 |
| `system_id + run_code` | [run_record](run_record.md) · `system_id + run_code` | 业务核对 | 同系统下按业务轮号核对，兼顾历史改号 |

**从其他表查回本表**

- [operation_record](operation_record.md) 的 `target_id` 对应本表 `id`（按类型匹配），先核对 `target_type`，仅在类型对应时匹配。

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_alarm_active` | 唯一 | `source_id, object_type, object_id, rule_id, active_marker` |
| `uk_alarm_code` | 唯一 | `event_code` |
| `uk_alarm_end_sequence` | 唯一 | `system_id, ended_change_sequence` |
| `uk_alarm_open_sequence` | 唯一 | `system_id, opened_change_sequence` |
| `ix_alarm_handling` | 普通 | `system_id, handling_status, occurred_at, id` |
| `ix_alarm_object` | 普通 | `object_type, object_id, occurred_at, id` |
| `ix_alarm_open` | 普通 | `system_id, event_state, severity, occurred_at, id` |
| `ix_alarm_public_run` | 普通 | `system_id, run_code` |
| `ix_alarm_run` | 普通 | `run_id_at_trigger, occurred_at, id` |
| `ix_alarm_time` | 普通 | `system_id, occurred_at, id` |

全备记录的 CHECK 约束名称有 `ck_alarm_handling`、`ck_alarm_lifecycle`、`ck_alarm_object`、`ck_alarm_severity`、`ck_alarm_time_basis`、`ck_alarm_versions`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
