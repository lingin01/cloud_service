# 运行主记录 · `run_record`

[返回数据库目录](../README.md) · [模块 3 实时采集与运行归档](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

一行描述一次运行的身份、起止、状态、运动时间、配置与归档信息。

**主键**　`id`　　**字段**　44 个　　**索引**　10 个　　**12 月 18 日盘点**　220 行

## 在系统里的用途

**后端业务**　识别开轮时先有稳定业务键。上行归档可以形成可查主记录，后续整轮结算继续更新原轮并关联明细、汇总和工时。

**前端页面**　系统历史列表、单轮详情、动力趋势和多轮导出。

**核对要点**　列表条目的对外标识用于下一次详情查询，数据库 id 用于联表，run_code 便于人工查看。查询前核对日期、状态、结果、作废、逻辑删除和待确认标志。duration_ms 与 motion_ms 口径不同。

对应代码见 [RunDataStore](../../../../../src/main/java/com/company/project/repository/cleaning/RunDataStore.java#L20)、[RunCommitStore](../../../../../src/main/java/com/company/project/repository/cleaning/RunCommitStore.java#L45)、[JdbcRuntimeHistoryDao](../../../../../src/main/java/com/company/project/repository/cleaning/JdbcRuntimeHistoryDao.java#L136)。

后端分册见[自动运行与归轮选点](../../后端22版/07_自动运行与归轮选点.md)、[实时入库与故障恢复](../../后端22版/08_实时入库与故障恢复.md)、[历史列表与运行详情](../../后端22版/09_历史列表与运行详情.md)。前端分册见[系统历史列表与日期筛选](../../前端13版/09_系统历史列表与日期筛选.md)、[单轮详情与曲线切换](../../前端13版/10_单轮详情与曲线切换.md)、[导出任务与下载](../../前端13版/12_导出任务与下载.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 运行稳定主键 |
| 2 | `run_code` | `VARCHAR(64)` | 否 | — | 北京时间业务日期加系统日序号 |
| 3 | `run_date` | `DATE` | 否 | — | Asia/Shanghai 业务日 |
| 4 | `daily_run_seq` | `INT UNSIGNED` | 否 | — | 同系统同业务日起始编号 |
| 5 | `system_id` | `BIGINT` | 否 | — | 业务所属系统，逻辑关联 site_system.id |
| 6 | `source_id` | `BIGINT` | 否 | — | 主要来源，逻辑关联 data_source.id |
| 7 | `started_at` | `DATETIME(3)` | 否 | — | 已确认开始时刻，UTC |
| 8 | `ended_at` | `DATETIME(3)` | 是 | `NULL` | 已确认结束时刻，UTC。不能用失联时刻冒充 |
| 9 | `time_basis` | `VARCHAR(24)` | 否 | — | 时间依据。SOURCE_TIME 取来源时间，ADAPTER_OBSERVED 取适配器观测时间 |
| 10 | `observed_through` | `DATETIME(3)` | 否 | — | 已有效观察到的时间，UTC |
| 11 | `state` | `VARCHAR(16)` | 否 | — | 运行状态为 RUNNING 运行、PAUSED 暂停、ENDED 结束、INTERRUPTED 观测中断 |
| 12 | `result` | `VARCHAR(24)` | 是 | `NULL` | 运行结果。NORMAL_COMPLETED 正常完成，ABNORMAL_COMPLETED 异常完成，ABNORMAL_ENDED 异常结束。证据不足或阶段性归档时可为空 |
| 13 | `duration_ms` | `BIGINT` | 是 | `NULL` | 本轮完整耗时毫秒。未确认结束为空 |
| 14 | `motion_ms` | `BIGINT` | 否 | `'0'` | 已确认运动区间累计时长，毫秒。页面运动用时与整轮起止跨度可能不同 |
| 15 | `end_reason` | `VARCHAR(64)` | 是 | `NULL` | 结束或观测中断的原因。ASCENT_ARCHIVED 表示上行已归档，回程仍可能在跟踪 |
| 16 | `set_speed_mpm` | `DECIMAL(10,4)` | 是 | `NULL` | 开轮时实际生效的设定速度，米每分钟 |
| 17 | `interval_minutes` | `INT` | 是 | `NULL` | 开轮时有效间隔分钟数 |
| 18 | `top_dwell_seconds` | `INT` | 是 | `NULL` | 开轮时可确认的顶部停留设置，单位秒。不能当作实际停留时长 |
| 19 | `parameter_source` | `VARCHAR(32)` | 否 | `'UNKNOWN'` | 参数来源为 FIELD_READBACK 现场读回、CONFIRMED_COMMAND 命令确认、UNKNOWN 未知 |
| 20 | `parameter_version` | `BIGINT` | 是 | `NULL` | 平台已确认参数版本 |
| 21 | `config_version_id` | `BIGINT` | 否 | — | 开轮配置版本，逻辑关联 system_config_version.id |
| 22 | `participant_snapshot` | `JSON` | 否 | — | 参与设备部件、必需集合、覆盖、聚合口径、标定和参数证据 |
| 23 | `run_evidence` | `JSON` | 是 | `NULL` | 实际行程、数据缺口和结束判定依据 |
| 24 | `motion_by_day` | `JSON` | 是 | `NULL` | 按自然日拆分的有效运动累计 |
| 25 | `curve_reference` | `JSON` | 是 | `NULL` | 已冻结的曲线补充，来源仅超级管理员可查看 |
| 26 | `voided_at` | `DATETIME(3)` | 是 | `NULL` | 作废时间，UTC |
| 27 | `voided_by` | `BIGINT` | 是 | `NULL` | 作废操作人标识，结合操作审计核对 |
| 28 | `void_reason` | `VARCHAR(500)` | 是 | `NULL` | 作废原因 |
| 29 | `schedule_id` | `BIGINT` | 是 | `NULL` | 排程，逻辑关联 schedule_plan.id。无证据为空 |
| 30 | `schedule_version` | `BIGINT` | 是 | `NULL` | 当次排程版本快照 |
| 31 | `execution_key` | `VARCHAR(128)` | 是 | `NULL` | 有证据时填写排程触发身份 |
| 32 | `rule_version` | `VARCHAR(64)` | 否 | — | 本轮运行识别规则版本 |
| 33 | `active_system_id` | `BIGINT` | 是 | 存储生成列 | 生成列。RUNNING 或 PAUSED 时取 system_id，其余取 NULL，配合唯一索引限制活动轮 |
| 34 | `created_at` | `DATETIME(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 创建时间，UTC |
| 35 | `updated_at` | `DATETIME(3)` | 否 | — | 本轮事实更新时间，UTC |
| 36 | `record_key` | `VARCHAR(64)` | 是 | `NULL` | 本轮稳定业务键。重试、阶段更新及文件索引可按此键对应同一轮。与展示轮号 run_code 分开 |
| 37 | `runtime_snapshot` | `JSON` | 是 | `NULL` | 运行状态机与有效累计恢复快照。只从新表读写 |
| 38 | `height_snapshot` | `JSON` | 是 | `NULL` | 该轮已计算高度曲线缓存，不含另一套原始事实 |
| 39 | `summary_version` | `BIGINT` | 否 | `'0'` | 运行累计版本，防止旧缓存覆盖 |
| 40 | `force_display_policy` | `VARCHAR(16)` | 否 | `'STANDARD'` | 本轮拉力显示策略，如 STANDARD 标准展示、ACTUAL 实际幅值。进一步核对当时可用的规则和明细 |
| 41 | `operation_mode` | `TINYINT` | 是 | `NULL` | 只为确认自动运行写入1，过去模式不明的旧数据保持 NULL |
| 42 | `runtime_pending_owner` | `VARCHAR(255)` | 是 | `NULL` | 仍需确认的归档事务所属实例，非空时相关查询可暂时过滤该轮 |
| 43 | `motion_timing_basis` | `VARCHAR(24)` | 是 | `NULL` | 运动计时依据。CONFIRMED_MOTION 表示已按核实的上下行运动结算，旧轮次按其记录的规则解释 |
| 44 | `deleted` | `TINYINT` | 否 | `'0'` | 逻辑删除标识，1 表示已隐藏。作废另看 voided_at 等字段 |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 业务关联 | 按系统主键限定范围 |
| `source_id` | [data_source](data_source.md) · `id` | 业务关联 | 来源主键，与来源编码分开 |
| `config_version_id` | [system_config_version](system_config_version.md) · `id` | 业务关联 | 配置记录主键，与业务版本序号不同 |
| `voided_by` | [user_account](user_account.md) · `id` | 业务关联 | 按作废人标识核对，历史来源另查审计 |
| `schedule_id` | [schedule_plan](schedule_plan.md) · `id` | 业务关联 | 保留字段，存在排程证据时再核对 |

**从其他表查回本表**

- [alarm_event](alarm_event.md) 的 `run_id_at_trigger` 对应本表 `id`（业务关联）。
- [alarm_event](alarm_event.md) 的 `linked_run_keys` 对应本表 `record_key`（快照内业务键）。
- [alarm_event](alarm_event.md) 的 `system_id + run_code` 对应本表 `system_id + run_code`（业务核对）。
- [component_sample](component_sample.md) 的 `run_id` 对应本表 `id`（业务关联）。
- [device_force_total](device_force_total.md) 的 `run_id` 对应本表 `id`（业务关联）。
- [field_behavior_log](field_behavior_log.md) 的 `run_id` 对应本表 `id`（业务关联）。
- [run_force_representative](run_force_representative.md) 的 `run_id` 对应本表 `id`（数据库外键）。
- [run_height_summary](run_height_summary.md) 的 `run_id` 对应本表 `id`（业务关联）。
- [run_metric_summary](run_metric_summary.md) 的 `run_id` 对应本表 `id`（业务关联）。
- [sw_history_evidence_archive](sw_history_evidence_archive.md) 的 `system_id + run_code` 对应本表 `system_id + run_code`（业务核对）。
- [system_work_settlement](system_work_settlement.md) 的 `run_id` 对应本表 `id`（业务关联）。

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_run_active` | 唯一 | `active_system_id` |
| `uk_run_code` | 唯一 | `system_id, run_code` |
| `uk_run_daily_seq` | 唯一 | `system_id, run_date, daily_run_seq` |
| `uk_run_execution` | 唯一 | `system_id, execution_key` |
| `uk_run_record_key` | 唯一 | `record_key` |
| `ix_run_result` | 普通 | `system_id, result, started_at, id` |
| `ix_run_source` | 普通 | `source_id, started_at, id` |
| `ix_run_time` | 普通 | `system_id, started_at, id` |
| `ix_runtime_run_pending` | 普通 | `runtime_pending_owner, id` |

全备记录的 CHECK 约束名称有 `ck_run_daily_seq`、`ck_run_deleted_flag`、`ck_run_duration`、`ck_run_end`、`ck_run_operation_mode`、`ck_run_parameters`、`ck_run_result`、`ck_run_schedule`、`ck_run_snapshot`、`ck_run_state`、`ck_run_time_basis`、`ck_run_times`、`ck_run_void`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
