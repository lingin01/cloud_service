# 设备操作与管理审计 · `operation_record`

[返回数据库目录](../README.md) · [模块 2 配置、参数与设备指令](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

每行跟踪一笔操作，记录发起者、目标、请求、状态变化和相关反馈。

**主键**　`id`　　**字段**　34 个　　**索引**　9 个　　**12 月 18 日盘点**　2,966 行

## 在系统里的用途

**后端业务**　设备指令、参数保存及部分管理变更复用操作记录。按原请求号核对状态，逐步保存应答和回读。

**前端页面**　首页应急操作、设置参数回执、采集设置中的通信维护状态。

**核对要点**　请求已受理、协议已应答、值已匹配和设备实际停稳属于不同事实。应按具体操作类型解释 status 与 execution_state。浏览器活动另写文件日志。

对应代码见 [CommandDataStore](../../../../../src/main/java/com/company/project/repository/cleaning/CommandDataStore.java#L35)、[CommunicationMaintenanceStore](../../../../../src/main/java/com/company/project/repository/cleaning/CommunicationMaintenanceStore.java#L33)、[ForceSettingsStore](../../../../../src/main/java/com/company/project/repository/cleaning/ForceSettingsStore.java#L46)。

后端分册见[设备指令与回执](../../后端22版/13_设备指令与回执.md)、[运行参数与设置](../../后端22版/14_运行参数与设置.md)。前端分册见[急停操作与指令回执](../../前端13版/08_急停操作与指令回执.md)、[运行参数与拉力设置](../../前端13版/13_运行参数与拉力设置.md)、[采集设置与点表发布](../../前端13版/16_采集设置与点表发布.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 操作主键 |
| 2 | `operation_code` | `VARCHAR(64)` | 否 | — | 操作唯一编号 |
| 3 | `system_id` | `BIGINT` | 是 | `NULL` | 业务所属系统，逻辑关联 site_system.id。平台用户维护可空 |
| 4 | `source_id` | `BIGINT` | 是 | `NULL` | 采集来源，逻辑关联 data_source.id。非现场操作可空 |
| 5 | `origin` | `VARCHAR(16)` | 否 | — | REMOTE 远程、SITE 现场、SCHEDULE 排程、ADMIN 平台管理 |
| 6 | `operation_type` | `VARCHAR(32)` | 否 | — | EMERGENCY_STOP、PARAMETER_WRITE、SITE_PARAMETER_CHANGED 或固定管理动作 |
| 7 | `operator_user_id` | `BIGINT` | 是 | `NULL` | 操作人，逻辑关联 user_account.id。现场未知为空 |
| 8 | `operator_name_snapshot` | `VARCHAR(100)` | 是 | `NULL` | 操作人名称快照 |
| 9 | `target_type` | `VARCHAR(24)` | 否 | — | 多态目标类型，如 SYSTEM、POWER_DEVICE、USER、ALARM_EVENT |
| 10 | `target_id` | `BIGINT` | 否 | — | 依 target_type 逻辑关联目标主键 |
| 11 | `request_id` | `VARCHAR(128)` | 是 | `NULL` | 客户端或管理动作的请求标识，便于幂等处理和查询原回执。现场自动识别的动作可以为空 |
| 12 | `request_hash` | `CHAR(64)` | 是 | `NULL` | 规范化请求 SHA-256摘要。不含密码明文或哈希 |
| 13 | `requested_value` | `JSON` | 是 | `NULL` | 请求参数及版本。敏感认证内容不保存 |
| 14 | `before_value` | `JSON` | 是 | `NULL` | 操作前状态或资料 |
| 15 | `after_value` | `JSON` | 是 | `NULL` | 实际确认的操作后状态或资料 |
| 16 | `requested_at` | `DATETIME(3)` | 否 | — | 请求或现场变化发现时间，UTC |
| 17 | `expires_at` | `DATETIME(3)` | 是 | `NULL` | 命令截止时间，UTC |
| 18 | `sent_at` | `DATETIME(3)` | 是 | `NULL` | 实际发送时间，UTC |
| 19 | `ack_at` | `DATETIME(3)` | 是 | `NULL` | 收到协议应答时间，UTC |
| 20 | `confirmed_at` | `DATETIME(3)` | 是 | `NULL` | 业务执行或资料提交确认时间，UTC |
| 21 | `status` | `VARCHAR(24)` | 否 | `'CREATED'` | 阶段为 CREATED 登记、QUEUED 排队、SENT 发出、ACKNOWLEDGED 应答、CONFIRMED 确认、FAILED 失败、UNCONFIRMED 未确认 |
| 22 | `execution_state` | `VARCHAR(24)` | 否 | `'UNCONFIRMED'` | 实际执行确认状态。NOT_APPLICABLE 不适用，UNCONFIRMED 未确认，CONFIRMED 已确认。协议应答不能证明机械停稳 |
| 23 | `result_code` | `VARCHAR(64)` | 是 | `NULL` | 阶段或结果原因码 |
| 24 | `result_message` | `VARCHAR(500)` | 是 | `NULL` | 人可读处理结果 |
| 25 | `confirmed_write_count` | `INT` | 否 | `'0'` | 已获协议应答的子写数，部分写入如实保留 |
| 26 | `confirmation_basis` | `VARCHAR(32)` | 是 | `NULL` | 本次确认采用的依据，如写后值匹配或命令编号匹配 |
| 27 | `ack_snapshot` | `JSON` | 是 | `NULL` | 各子写的协议应答证据 |
| 28 | `feedback_snapshot` | `JSON` | 是 | `NULL` | 现场读回或执行反馈、时间及确认依据 |
| 29 | `config_version_id` | `BIGINT` | 是 | `NULL` | 使用的映射版本，逻辑关联 system_config_version.id |
| 30 | `schedule_id` | `BIGINT` | 是 | `NULL` | 逻辑关联 schedule_plan.id |
| 31 | `schedule_version` | `BIGINT` | 是 | `NULL` | 排程版本快照 |
| 32 | `execution_key` | `VARCHAR(128)` | 是 | `NULL` | 排程触发身份，恢复重试沿用 |
| 33 | `pending_parameter_source` | `BIGINT` | 是 | 存储生成列 | 生成列。未终结的参数写入取来源 ID，其余为 NULL，配合唯一索引限制同源并发下发 |
| 34 | `updated_at` | `DATETIME(3)` | 否 | — | 操作阶段更新时间，UTC |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 业务关联 | 按系统主键限定范围 |
| `source_id` | [data_source](data_source.md) · `id` | 业务关联 | 来源主键，与来源编码分开 |
| `operator_user_id` | [user_account](user_account.md) · `id` | 业务关联 | 按账号身份核对，页面通常显示名称 |
| `target_id` | [site_system](site_system.md) · `id` | 按类型匹配 | 先核对 `target_type`，仅在类型对应时匹配 |
| `target_id` | [power_device](power_device.md) · `id` | 按类型匹配 | 先核对 `target_type`，仅在类型对应时匹配 |
| `target_id` | [user_account](user_account.md) · `id` | 按类型匹配 | 先核对 `target_type`，仅在类型对应时匹配 |
| `target_id` | [alarm_event](alarm_event.md) · `id` | 按类型匹配 | 先核对 `target_type`，仅在类型对应时匹配 |
| `config_version_id` | [system_config_version](system_config_version.md) · `id` | 业务关联 | 配置记录主键，与业务版本序号不同 |
| `schedule_id` | [schedule_plan](schedule_plan.md) · `id` | 业务关联 | 保留字段，存在排程证据时再核对 |

**从其他表查回本表**

- [field_behavior_log](field_behavior_log.md) 的 `operation_id` 对应本表 `id`（业务关联）。
- [system_parameter](system_parameter.md) 的 `last_operation_id` 对应本表 `id`（业务关联）。

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_operation_code` | 唯一 | `operation_code` |
| `uk_operation_execution` | 唯一 | `system_id, execution_key` |
| `uk_operation_parameter` | 唯一 | `pending_parameter_source` |
| `uk_operation_request` | 唯一 | `request_id` |
| `ix_operation_actor` | 普通 | `operator_user_id, requested_at, id` |
| `ix_operation_source` | 普通 | `source_id, status, expires_at, id` |
| `ix_operation_target` | 普通 | `target_type, target_id, requested_at, id` |
| `ix_operation_time` | 普通 | `system_id, requested_at, id` |

全备记录的 CHECK 约束名称有 `ck_operation_confirm`、`ck_operation_execution`、`ck_operation_origin`、`ck_operation_request`、`ck_operation_schedule`、`ck_operation_source`、`ck_operation_status`、`ck_operation_values`、`ck_operation_write`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
