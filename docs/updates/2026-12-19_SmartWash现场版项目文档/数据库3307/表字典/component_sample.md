# 部件采样明细 · `component_sample`

[返回数据库目录](../README.md) · [模块 3 实时采集与运行归档](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

每行保存一条部件指标及其采集上下文。同一批次可以对应多台设备和多个部件。

**主键**　`id`　　**字段**　45 个　　**索引**　10 个　　**12 月 18 日盘点**　387,950 行

## 在系统里的用途

**后端业务**　保存被选中的正式明细、测量依据和质量。详情可从代表点回查来源，拉力管理和导出也会读取这张表。

**前端页面**　拉力数据管理、单轮曲线的来源与质量核对、单轮和批量导出。

**核对要点**　看实际值、展示值、来源和质量四项。GOOD 描述质量，MEASURED 与 REFERENCE 区分来源。按已应用设定补速仍需保留来源。业务明细条数与原始采样文件里的帧数应分别统计。

对应代码见 [RunDataStore](../../../../../src/main/java/com/company/project/repository/cleaning/RunDataStore.java#L33)、[ForceManagementData](../../../../../src/main/java/com/company/project/repository/cleaning/ForceManagementData.java#L39)、[EvidenceCommitCheck](../../../../../src/main/java/com/company/project/repository/cleaning/EvidenceCommitCheck.java#L77)。

后端分册见[自动运行与归轮选点](../../后端22版/07_自动运行与归轮选点.md)、[历史列表与运行详情](../../后端22版/09_历史列表与运行详情.md)、[拉力数据管理](../../后端22版/17_拉力数据管理.md)。前端分册见[单轮详情与曲线切换](../../前端13版/10_单轮详情与曲线切换.md)、[拉力明细与设备合力](../../前端13版/15_拉力明细与设备合力.md)、[导出任务与下载](../../前端13版/12_导出任务与下载.md)。

速度来源枚举见 [DetailSpeedBasis](../../../../../src/main/java/com/company/project/domain/bo/telemetry/RunHistoryBo.java#L234)。历史处理范围见[现场补速摘要](../../版本与核验摘要.md#缺失速度核对)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 采样主键 |
| 2 | `system_id` | `BIGINT` | 否 | — | 业务所属系统，逻辑关联 site_system.id |
| 3 | `device_id` | `BIGINT` | 否 | — | 被测动力设备，逻辑关联 power_device.id，服务校验所属系统 |
| 4 | `component_id` | `BIGINT` | 否 | — | 被测部件，逻辑关联 device_component.id，服务校验所属设备及指标类型 |
| 5 | `source_id` | `BIGINT` | 否 | — | 采集来源，逻辑关联 data_source.id |
| 6 | `source_session` | `VARCHAR(64)` | 否 | — | 稳定采集会话，重放沿用 |
| 7 | `sample_seq` | `BIGINT` | 否 | — | 会话内采样序号，重放沿用 |
| 8 | `point_key` | `VARCHAR(100)` | 否 | — | 来源内部的逻辑点位标识，和同批次序号一起区分不同测量点 |
| 9 | `config_version_id` | `BIGINT` | 否 | — | 解析绑定换算版本，逻辑关联 system_config_version.id |
| 10 | `run_id` | `BIGINT` | 是 | `NULL` | 所属运行主记录，逻辑关联 run_record.id，待机或无确定运行时为空 |
| 11 | `metric_code` | `VARCHAR(32)` | 否 | — | ROPE_FORCE 传感器力、MOTOR_FORCE 电机等效力、HEIGHT 高度 |
| 12 | `sampled_at` | `DATETIME(3)` | 否 | — | 采样或观察时间，UTC |
| 13 | `received_at` | `DATETIME(3)` | 否 | — | 接收时间，UTC |
| 14 | `time_basis` | `VARCHAR(24)` | 否 | — | 时间依据。SOURCE_TIME 取来源时间，ADAPTER_OBSERVED 取适配器观测时间 |
| 15 | `read_group_key` | `VARCHAR(100)` | 否 | — | 本采集批次内的读取组或来源同步组身份 |
| 16 | `raw_value` | `DECIMAL(20,6)` | 是 | `NULL` | 真实原码，编码器保留有符号整数。非工程值 |
| 17 | `signed_value` | `DECIMAL(20,6)` | 是 | `NULL` | 带符号工程力 kg，保留旧符号 |
| 18 | `force_no` | `VARCHAR(96)` | 是 | `NULL` | 本轮编号及高度码，允许跨测点重复 |
| 19 | `actual_value` | `DECIMAL(20,6)` | 是 | `NULL` | 最终实际工程值，不做用户显示钳位 |
| 20 | `unit` | `VARCHAR(16)` | 否 | — | kg 或 m。工程值单位 |
| 21 | `pulse_count` | `BIGINT` | 是 | `NULL` | 现场确实提供的脉冲数，当前未提供则为空 |
| 22 | `context_height_m` | `DECIMAL(12,6)` | 是 | `NULL` | 力值对应的有效本机高度，米。无高度能力为空 |
| 23 | `speed_mpm` | `DECIMAL(12,6)` | 是 | `NULL` | 该采样的速度，米/分钟，未知时可为空。来源由 speed_basis 解释 |
| 24 | `quality` | `VARCHAR(16)` | 否 | — | 采样质量。GOOD 有效，INVALID 无效，MISSING 未读到，STALE 过期。是否参考补点另看 sample_origin |
| 25 | `quality_reason` | `VARCHAR(128)` | 是 | `NULL` | 质量原因码，如 SENSOR_FAULT、ENCODER_ZERO |
| 26 | `direction` | `VARCHAR(16)` | 否 | `'UNKNOWN'` | 方向为 UP 上行、DOWN 下行、STOP 停止、UNKNOWN 未知 |
| 27 | `segment_id` | `VARCHAR(64)` | 是 | `NULL` | 本机连续运动段身份 |
| 28 | `selected_height_m` | `DECIMAL(12,6)` | 是 | `NULL` | 代表点对应的目标高度，米 |
| 29 | `selection_reason` | `VARCHAR(32)` | 是 | `NULL` | 高度代表点、边界、异常、极值或定时留样原因码 |
| 30 | `created_at` | `DATETIME(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 保存时间，UTC |
| 31 | `display_value` | `DECIMAL(20,6)` | 是 | `NULL` | 按该轮展示规则冻结的工程值，单位同 unit |
| 32 | `sample_key` | `VARCHAR(128)` | 是 | `NULL` | 同一来源批次的稳定键。多个测点共享 |
| 33 | `batch_snapshot` | `JSON` | 是 | `NULL` | 每批仅首条测点存同步批次及选点证据，其他测点为空 |
| 34 | `batch_anchor` | `TINYINT` | 否 | `'0'` | 同步批次的入口标志，用于定位保留批次快照的行 |
| 35 | `selection_mask` | `BIGINT` | 否 | `'0'` | 兼容页面组筛选的选点掩码，采集与关系不依赖其数量 |
| 36 | `operation_mode` | `TINYINT` | 是 | `NULL` | 已确认的同批模式，0 手动、1 自动。NULL 表示旧记录未知或证据不足 |
| 37 | `force_rule_version` | `BIGINT` | 是 | `NULL` | 采集时生效的展示规则版本 |
| 38 | `object_name_snapshot` | `JSON` | 是 | `NULL` | 留样时动力和部件名称 |
| 39 | `sample_origin` | `VARCHAR(16)` | 否 | `'MEASURED'` | 样本来源。MEASURED 为本轮观测，REFERENCE 为历史参考 |
| 40 | `origin_snapshot` | `JSON` | 是 | `NULL` | 来源采样 ID、轮次、原时间和原因 |
| 41 | `business_observed_at` | `DATETIME(3)` | 是 | `NULL` | 参考点归属目标轮的业务时间 |
| 42 | `detail_rule_version` | `VARCHAR(32)` | 是 | `NULL` | 正式拉力明细留样规则 |
| 43 | `detail_height_m` | `DECIMAL(12,6)` | 是 | `NULL` | 正式明细留样的高度档值，单位米，按对应留样规则解释。与代表点目标高度分开 |
| 44 | `motion_event` | `VARCHAR(16)` | 是 | `NULL` | 明细的动作标记。UP 上行、DOWN 下行、BOTTOM_STOP 底部停止、TOP_STOP 顶部停止 |
| 45 | `speed_basis` | `VARCHAR(24)` | 是 | `NULL` | 速度依据。MEASURED 实测，HEIGHT_DELTA 高度差计算，CONFIRMED_STOP 已确认停止，APPLIED_SETTING 按已应用设定值补入，UNAVAILABLE 不可用。早期记录可为空 |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 业务关联 | 按系统主键限定范围 |
| `device_id` | [power_device](power_device.md) · `id` | 业务关联 | 按动力设备主键关联 |
| `component_id` | [device_component](device_component.md) · `id` | 业务关联 | 按部件主键关联并核对动力设备归属 |
| `source_id` | [data_source](data_source.md) · `id` | 业务关联 | 来源主键，与来源编码分开 |
| `config_version_id` | [system_config_version](system_config_version.md) · `id` | 业务关联 | 配置记录主键，与业务版本序号不同 |
| `run_id` | [run_record](run_record.md) · `id` | 业务关联 | 按同一轮关联，另核对系统范围 |

**从其他表查回本表**

- [run_force_representative](run_force_representative.md) 的 `source_sample_id` 对应本表 `id`（数据库外键）。

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_sample_identity` | 唯一 | `source_id, source_session, sample_seq, component_id, metric_code` |
| `ix_component_period_range` | 普通 | `system_id, batch_anchor, sampled_at, run_id` |
| `ix_force_management` | 普通 | `system_id, sampled_at, source_id, device_id, component_id, run_id, metric_code, unit, sample_origin, source_session, sample_seq` |
| `ix_sample_batch` | 普通 | `run_id, batch_anchor, sample_seq, id` |
| `ix_sample_component` | 普通 | `component_id, sampled_at, id` |
| `ix_sample_device` | 普通 | `device_id, metric_code, sampled_at, id` |
| `ix_sample_run` | 普通 | `run_id, sampled_at, id` |
| `ix_sample_system` | 普通 | `system_id, sampled_at, id` |
| `ix_sample_run_quality` | 普通 | `run_id, selection_reason, direction, metric_code, quality` |

其中 `ix_sample_run_quality` 来自[新增索引核验摘要](../../版本与核验摘要.md#历史详情索引)，其余索引来自当天中午的盘点。

全备记录的 CHECK 约束名称有 `ck_meter_force_detail`、`ck_sample_direction`、`ck_sample_force`、`ck_sample_force_rule_version`、`ck_sample_manual_run`、`ck_sample_metric_unit`、`ck_sample_operation_mode`、`ck_sample_quality`、`ck_sample_seq`、`ck_sample_speed`、`ck_sample_time_basis`、`ck_sample_value`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
