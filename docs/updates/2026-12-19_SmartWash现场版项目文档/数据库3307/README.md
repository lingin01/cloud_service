# SmartWash 现场数据库 3307 文档目录

[返回 SmartWash 现场版项目总说明](../README.md)

业务库使用 3307 端口，配套[后端 22 版](../后端22版/README.md)和[前端 13 版](../前端13版/README.md)。本册按业务职责把 **33 张表、496 个字段分成七个模块**。点击下方英文表名，可直接查看该表的字段、关联方向、索引和前后端用途。

现场结构以 **2026 年 12 月 18 日中午采集记录** 为准，另计当天下午已确认新增的一个索引。字段注释等属性参考 12 月 15 日全备，业务解释对照 12 月 19 日版本资料。本文未重新连接现场，盘点行数只代表采集当时。详细依据见 [结构依据与索引核对](05_结构依据与索引核对.md)。

## 从哪里开始读

| 想了解的内容 | 文档 |
|---|---|
| 先看系统怎样使用数据库，再看一轮数据如何流转 | [业务模块与数据流](01_业务模块与数据流.md) |
| 区分数据库外键、业务键、页面标识和统计关联 | [表间关联与键值对照](02_表间关联与键值对照.md) |
| 从表找到写入、读取、事务、恢复和重算的 Java 实现 | [后端业务读写对照](03_后端业务读写对照.md) |
| 从页面上的时间、速度、拉力或状态查 HTTP 接口与数据来源 | [前端页面与接口对照](04_前端页面与接口对照.md) |
| 核实结构版本、时间点、字段来源、索引和旧表范围 | [结构依据与索引核对](05_结构依据与索引核对.md) |
| 只有字段名，想查出现在哪些表 | [字段反查索引](06_字段反查索引.md) |

## 按模块查表

| 模块 | 表数 | 字段数 | 索引数 | 业务范围 |
|---|---:|---:|---:|---|
| 1　账号、系统与设备档案 | 5 | 69 | 21 | 确定谁可以访问哪个系统、每个采集来源和动力部件属于哪里。 |
| 2　配置、参数与设备指令 | 3 | 63 | 15 | 管理发布版本、拟下发值、现场反馈和操作回执。 |
| 3　实时采集与运行归档 | 8 | 135 | 33 | 把连续的来源读数组织成可查的运行、明细、合力与代表点。 |
| 4　告警定义与事件 | 2 | 54 | 14 | 区分规则、触发事实、现场解除与人工处理。 |
| 5　单轮与周期统计 | 4 | 75 | 11 | 按统计对象、时间、指标和高度保存计算结果。 |
| 6　运行工时与结算 | 6 | 33 | 8 | 处理工时去重、跨日拆分、分日累计和周期更新。 |
| 7　导出、旧数据与预留功能 | 5 | 67 | 19 | 区分正在使用的导出任务和旧表、归档及尚无在线读写证据的表。 |
| **合计** | **33** | **496** | **121** | 包括主键、其他唯一索引和普通索引。 |

### 1　账号、系统与设备档案

| 单表文档 | 用途 | 字段数 | 主键列 |
|---|---|---:|---|
| [user_account](表字典/user_account.md) | 用户账号 | 11 | `id` |
| [site_system](表字典/site_system.md) | 清洗系统档案 | 19 | `id` |
| [data_source](表字典/data_source.md) | 采集来源 | 10 | `id` |
| [power_device](表字典/power_device.md) | 动力设备 | 13 | `id` |
| [device_component](表字典/device_component.md) | 设备部件 | 16 | `id` |

### 2　配置、参数与设备指令

| 单表文档 | 用途 | 字段数 | 主键列 |
|---|---|---:|---|
| [system_config_version](表字典/system_config_version.md) | 配置版本 | 10 | `id` |
| [system_parameter](表字典/system_parameter.md) | 系统运行参数 | 19 | `id` |
| [operation_record](表字典/operation_record.md) | 设备操作与管理审计 | 34 | `id` |

### 3　实时采集与运行归档

| 单表文档 | 用途 | 字段数 | 主键列 |
|---|---|---:|---|
| [system_last_state](表字典/system_last_state.md) | 系统最新状态 | 6 | `system_id` |
| [ingestion_checkpoint](表字典/ingestion_checkpoint.md) | 采集提交检查点 | 5 | `processor_key, source_id, source_session` |
| [run_number_reservation](表字典/run_number_reservation.md) | 每日轮号分配 | 3 | `system_id, run_date` |
| [run_record](表字典/run_record.md) | 运行主记录 | 44 | `id` |
| [component_sample](表字典/component_sample.md) | 部件采样明细 | 45 | `id` |
| [device_force_total](表字典/device_force_total.md) | 动力设备合力 | 20 | `id` |
| [run_force_representative](表字典/run_force_representative.md) | 单轮曲线代表点 | 9 | `run_id, device_id, component_id, representative_height_m` |
| [force_collection_day](表字典/force_collection_day.md) | 拉力数据可选日期 | 3 | `system_id, list_kind, collection_day` |

### 4　告警定义与事件

| 单表文档 | 用途 | 字段数 | 主键列 |
|---|---|---:|---|
| [alarm_definition](表字典/alarm_definition.md) | 兼容告警定义 | 20 | `id` |
| [alarm_event](表字典/alarm_event.md) | 告警事件与恢复 | 34 | `id` |

### 5　单轮与周期统计

| 单表文档 | 用途 | 字段数 | 主键列 |
|---|---|---:|---|
| [run_metric_summary](表字典/run_metric_summary.md) | 单轮指标摘要 | 18 | `id` |
| [run_height_summary](表字典/run_height_summary.md) | 单轮高度汇总 | 18 | `id` |
| [period_run_summary](表字典/period_run_summary.md) | 周期运行统计 | 19 | `id` |
| [period_height_summary](表字典/period_height_summary.md) | 周期高度统计 | 20 | `id` |

### 6　运行工时与结算

| 单表文档 | 用途 | 字段数 | 主键列 |
|---|---|---:|---|
| [system_work_cursor](表字典/system_work_cursor.md) | 旧计时观测游标 | 6 | `system_id, source_id` |
| [system_work_interval](表字典/system_work_interval.md) | 工时覆盖区间 | 4 | `system_id, business_date, start_ms` |
| [system_work_settlement](表字典/system_work_settlement.md) | 工时结算凭据 | 8 | `system_id, source_id, settlement_type, segment_key` |
| [system_work_day](表字典/system_work_day.md) | 系统日工时 | 3 | `system_id, business_date` |
| [system_work_total](表字典/system_work_total.md) | 系统累计工时 | 4 | `system_id` |
| [system_work_period](表字典/system_work_period.md) | 系统周期工时 | 8 | `system_id, period_type, period_start` |

### 7　导出、旧数据与预留功能

| 单表文档 | 用途 | 字段数 | 主键列 |
|---|---|---:|---|
| [export_task](表字典/export_task.md) | 导出任务 | 14 | `id` |
| [field_behavior_log](表字典/field_behavior_log.md) | 旧现场行为日志 | 19 | `id` |
| [sw_history_evidence_archive](表字典/sw_history_evidence_archive.md) | 旧历史证据归档 | 9 | `system_id, run_code, evidence_kind, source_sha256` |
| [schedule_plan](表字典/schedule_plan.md) | 排程定义 | 17 | `id` |
| [agent_registry](表字典/agent_registry.md) | 智能体登记 | 8 | `id` |

## 常见问题

- **首页数据在变，为什么找不到新一轮。** 对照 [system_last_state](表字典/system_last_state.md)、[ingestion_checkpoint](表字典/ingestion_checkpoint.md) 和 [run_record](表字典/run_record.md)，再看后端 [实时入库与故障恢复](../后端22版/08_实时入库与故障恢复.md)。
- **某根钢绳某个高度的速度从哪里来。** 先查 [run_force_representative](表字典/run_force_representative.md)，再按来源行追到 [component_sample](表字典/component_sample.md)，核对速度来源与样本来源。
- **设备合力、整轮平均和周期均值为什么不同。** 分别查看 [device_force_total](表字典/device_force_total.md)、[run_metric_summary](表字典/run_metric_summary.md)、[period_height_summary](表字典/period_height_summary.md)，再查前端 [统计档案与数据对比](../前端13版/11_统计档案与数据对比.md)。
- **修改参数后是否已经生效。** 对照 [system_parameter](表字典/system_parameter.md) 的期望值、观测值和版本，以及 [operation_record](表字典/operation_record.md) 的原操作回执。
- **旧行为日志和原始采样清理是什么关系。** [field_behavior_log](表字典/field_behavior_log.md) 是旧业务表。现场文件日志及两天留存规则见后端 [日志与现场诊断](../后端22版/18_日志与现场诊断.md)、[原始采样自动清理](../后端22版/19_原始采样自动清理.md)。

各表和专题可在本文件夹内互相跳转。源码、版本分册和核验回执链接使用项目相对路径，保留原项目目录即可继续访问。
