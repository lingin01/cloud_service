# 兼容告警定义 · `alarm_definition`

[返回数据库目录](../README.md) · [模块 4 告警定义与事件](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

一行表示指定系统内的一条告警定义，包含触发、解除和处置信息。

**主键**　`id`　　**字段**　20 个　　**索引**　3 个　　**12 月 18 日盘点**　0 行

## 在系统里的用途

**后端业务**　旧定义仍有兼容读路径。现场版本化规则还经系统配置版本管理。

**前端页面**　告警规则独立页面在 13 版重定向。不能据表中定义条数推算当前界面或现场生效规则数量。

**核对要点**　触发条件、解除条件和指导资料都可能随版本变更。查过去某次故障时优先看当时的事件快照。

对应代码见 [AlarmRuleStore](../../../../../src/main/java/com/company/project/repository/cleaning/AlarmRuleStore.java#L343)、[EventDataStore](../../../../../src/main/java/com/company/project/repository/cleaning/EventDataStore.java#L110)。

后端分册见[告警规则与事件](../../后端22版/15_告警规则与事件.md)。前端分册见[告警弹窗与事件历史](../../前端13版/14_告警弹窗与事件历史.md)、[处理设置与告警规则](../../前端13版/17_处理设置与告警规则.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 告警定义主键 |
| 2 | `system_id` | `BIGINT` | 否 | — | 所属系统，外键关联 site_system.id |
| 3 | `rule_code` | `VARCHAR(64)` | 否 | — | 系统内唯一规则编码，稳定不复用 |
| 4 | `source_id` | `BIGINT` | 是 | `NULL` | 来源约束，逻辑关联 data_source.id。系统通用规则可空 |
| 5 | `source_key` | `VARCHAR(100)` | 否 | — | 规则读取的逻辑键，例如故障码字段。与数据源主键分开 |
| 6 | `fault_code` | `VARCHAR(64)` | 是 | `NULL` | 匹配故障码，支持数字字符串或文本码 |
| 7 | `object_type` | `VARCHAR(24)` | 否 | — | 规则对象为系统、动力设备或具体部件类型 |
| 8 | `title` | `VARCHAR(200)` | 否 | — | 告警标题 |
| 9 | `severity` | `VARCHAR(16)` | 否 | — | NOTICE 提示、SERIOUS 严重 |
| 10 | `trigger_condition` | `JSON` | 否 | — | 固定规则类型及结构化触发条件 |
| 11 | `clear_condition` | `JSON` | 否 | — | 明确的解除条件，缺测不表示解除 |
| 12 | `impact_scope` | `VARCHAR(16)` | 否 | — | 影响范围为 SENSOR 传感器、DEVICE 设备、SYSTEM 系统 |
| 13 | `guidance_steps` | `JSON` | 否 | — | 有序解决步骤数组，前端不写死 |
| 14 | `contact_name` | `VARCHAR(100)` | 是 | `NULL` | 联系人 |
| 15 | `contact_phone` | `VARCHAR(64)` | 是 | `NULL` | 联系电话及分机，字符串保存 |
| 16 | `contact_note` | `VARCHAR(500)` | 是 | `NULL` | 联系方式说明 |
| 17 | `enabled` | `TINYINT` | 否 | `'0'` | 规则是否启用，映射验证后启用 |
| 18 | `version` | `BIGINT` | 否 | `'1'` | 定义版本，修改时递增 |
| 19 | `updated_by` | `BIGINT` | 否 | — | 维护用户，逻辑关联 user_account.id |
| 20 | `updated_at` | `DATETIME(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 维护时间，UTC |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 数据库外键 | 按系统主键限定范围 |
| `source_id` | [data_source](data_source.md) · `id` | 业务关联 | 来源主键，与来源编码分开 |
| `updated_by` | [user_account](user_account.md) · `id` | 业务关联 | 按账号身份核对，页面通常显示名称 |

**从其他表查回本表**

- [alarm_event](alarm_event.md) 的 `rule_id` 对应本表 `id`（业务关联）。

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_alarm_rule` | 唯一 | `system_id, rule_code` |
| `ix_alarm_rule_match` | 普通 | `system_id, enabled, source_id, fault_code` |

全备记录的 CHECK 约束名称有 `ck_alarmdef_impact`、`ck_alarmdef_json`、`ck_alarmdef_object`、`ck_alarmdef_severity`、`ck_alarmdef_values`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
