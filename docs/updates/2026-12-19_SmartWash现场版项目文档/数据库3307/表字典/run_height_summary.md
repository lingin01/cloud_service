# 单轮高度汇总 · `run_height_summary`

[返回数据库目录](../README.md) · [模块 5 单轮与周期统计](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

在一轮内按对象、指标、高度和计算口径组织汇总。

**主键**　`id`　　**字段**　18 个　　**索引**　3 个　　**12 月 18 日盘点**　4,721 行

## 在系统里的用途

**后端业务**　保存按高度整理的指标和合力，提供高度曲线、后续周期计算及恢复所需的结果。

**前端页面**　单轮系统总拉力等高度曲线、对比分析和相关导出。

**核对要点**　查单个通道的来源点先看代表点表。查同高度的计算结果看此表。高度相同还需核对 scope、metric_code、value_basis 和 aggregation_key。

对应代码见 [RunDataStore](../../../../../src/main/java/com/company/project/repository/cleaning/RunDataStore.java#L401)、[SummaryDataStore](../../../../../src/main/java/com/company/project/repository/cleaning/SummaryDataStore.java#L516)、[ForceManagementData](../../../../../src/main/java/com/company/project/repository/cleaning/ForceManagementData.java#L200)。

后端分册见[历史列表与运行详情](../../后端22版/09_历史列表与运行详情.md)、[周期统计与工时](../../后端22版/10_周期统计与工时.md)。前端分册见[单轮详情与曲线切换](../../前端13版/10_单轮详情与曲线切换.md)、[统计档案与数据对比](../../前端13版/11_统计档案与数据对比.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 运行高度统计主键 |
| 2 | `system_id` | `BIGINT` | 否 | — | 业务所属系统，逻辑关联 site_system.id |
| 3 | `run_id` | `BIGINT` | 否 | — | 所属运行主记录，逻辑关联 run_record.id，校验同系统 |
| 4 | `scope` | `VARCHAR(16)` | 否 | — | 对象范围为 SYSTEM 系统、DEVICE 设备、COMPONENT 部件 |
| 5 | `scope_id` | `BIGINT` | 否 | — | 由 scope 决定所指系统、动力设备或部件的主键，不可跨类型直接比较 |
| 6 | `metric_code` | `VARCHAR(32)` | 否 | — | 拉力指标代码，传感器和电机分开 |
| 7 | `height_m` | `DECIMAL(12,6)` | 否 | — | 高度网格值，米。如0.5米网格 |
| 8 | `value_basis` | `VARCHAR(16)` | 否 | — | 数值口径。ACTUAL 使用实际值，DISPLAY 使用展示值，比较时需保持一致 |
| 9 | `aggregation_key` | `VARCHAR(64)` | 否 | — | 测点集合覆盖和计算规则口径键 |
| 10 | `sum_value` | `DECIMAL(30,6)` | 否 | `'0.000000'` | 本轮该高度所有有效观察值之和 |
| 11 | `expected_count` | `BIGINT` | 否 | `'0'` | 应有观察次数 |
| 12 | `valid_count` | `BIGINT` | 否 | `'0'` | 有效观察次数，轮内均值分母 |
| 13 | `min_value` | `DECIMAL(20,6)` | 是 | `NULL` | 本轮高度窗口原始有效观察最小值 |
| 14 | `max_value` | `DECIMAL(20,6)` | 是 | `NULL` | 本轮高度窗口原始有效观察最大值 |
| 15 | `rule_version` | `VARCHAR(64)` | 否 | — | 高度分桶及统计规则版本 |
| 16 | `data_through` | `DATETIME(3)` | 是 | `NULL` | 已处理数据截止时间，UTC |
| 17 | `computed_at` | `DATETIME(3)` | 否 | — | 统计更新时间，UTC |
| 18 | `height_snapshot` | `JSON` | 是 | `NULL` | 该轮该行高度指标的读取视图 |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 业务关联 | 按系统主键限定范围 |
| `run_id` | [run_record](run_record.md) · `id` | 业务关联 | 按同一轮关联，另核对系统范围 |
| `scope_id` | [site_system](site_system.md) · `id` | 按类型匹配 | 先核对 `scope`，仅在类型对应时匹配 |
| `scope_id` | [power_device](power_device.md) · `id` | 按类型匹配 | 先核对 `scope`，仅在类型对应时匹配 |
| `scope_id` | [device_component](device_component.md) · `id` | 按类型匹配 | 先核对 `scope`，仅在类型对应时匹配 |

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_run_height` | 唯一 | `run_id, scope, scope_id, metric_code, height_m, value_basis, aggregation_key` |
| `ix_run_height_system` | 普通 | `system_id, run_id` |

全备记录的 CHECK 约束名称有 `ck_rheight_basis`、`ck_rheight_counts`、`ck_rheight_extrema`、`ck_rheight_scope`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
