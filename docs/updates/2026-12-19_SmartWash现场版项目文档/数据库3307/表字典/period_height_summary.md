# 周期高度统计 · `period_height_summary`

[返回数据库目录](../README.md) · [模块 5 单轮与周期统计](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

按系统、周期、对象、指标、高度和聚合规则保存可比较的高度统计。

**主键**　`id`　　**字段**　20 个　　**索引**　3 个　　**12 月 18 日盘点**　60,918 行

## 在系统里的用途

**后端业务**　后台汇总单轮高度结果，按窗口和聚合口径更新后供均值曲线和周期查询读取。

**前端页面**　动力详情中的均值对比、归档页相应高度统计。

**核对要点**　普通等权轮均值按各轮有效均值计算。上月按日平均等特殊口径要核对聚合键和有效日，不能混入普通按轮结果。缺失不按零处理。

对应代码见 [SummaryDataStore](../../../../../src/main/java/com/company/project/repository/cleaning/SummaryDataStore.java#L332)。

后端分册见[周期统计与工时](../../后端22版/10_周期统计与工时.md)。前端分册见[动力详情与拉力趋势](../../前端13版/07_动力详情与拉力趋势.md)、[统计档案与数据对比](../../前端13版/11_统计档案与数据对比.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 周期高度统计主键 |
| 2 | `system_id` | `BIGINT` | 否 | — | 业务所属系统，逻辑关联 site_system.id |
| 3 | `period_type` | `VARCHAR(16)` | 否 | — | 统计窗口。DAY 日、MONTH 月、QUARTER 季、HALF_YEAR 半年、YEAR 年 |
| 4 | `period_start` | `DATE` | 否 | — | 北京时间周期起日，包含 |
| 5 | `period_end` | `DATE` | 否 | — | 北京时间周期结束边界，不包含 |
| 6 | `scope` | `VARCHAR(16)` | 否 | — | 对象范围为 SYSTEM 系统、DEVICE 设备、COMPONENT 部件 |
| 7 | `scope_id` | `BIGINT` | 否 | — | 由 scope 决定所指系统、动力设备或部件的主键，不可跨类型直接比较 |
| 8 | `metric_code` | `VARCHAR(32)` | 否 | — | 固定拉力指标 |
| 9 | `height_m` | `DECIMAL(12,6)` | 否 | — | 目标高度网格，米 |
| 10 | `value_basis` | `VARCHAR(16)` | 否 | — | 数值口径。ACTUAL 使用实际值，DISPLAY 使用展示值，比较时需保持一致 |
| 11 | `aggregation_key` | `VARCHAR(64)` | 否 | — | 可比较的测点覆盖和规则口径键 |
| 12 | `run_mean_sum` | `DECIMAL(30,6)` | 否 | `'0.000000'` | 普通按轮统计时各参与轮次高度均值之和。特殊按日口径另核对聚合键 |
| 13 | `participating_run_count` | `BIGINT` | 否 | `'0'` | 按轮统计时有有效高度均值的轮数，作为均值分母。特殊口径另核对计权单位 |
| 14 | `expected_run_count` | `BIGINT` | 否 | `'0'` | 本周期本口径应参与轮数，用于覆盖率 |
| 15 | `min_value` | `DECIMAL(20,6)` | 是 | `NULL` | 各参与轮次该高度的最小观测值再取最小 |
| 16 | `max_value` | `DECIMAL(20,6)` | 是 | `NULL` | 各参与轮次该高度的最大观测值再取最大 |
| 17 | `rule_version` | `VARCHAR(64)` | 否 | — | 分桶及等权统计规则版本 |
| 18 | `data_through` | `DATETIME(3)` | 是 | `NULL` | 可靠处理截止时间，UTC |
| 19 | `computed_at` | `DATETIME(3)` | 否 | — | 计算时间，UTC |
| 20 | `height_snapshot` | `JSON` | 是 | `NULL` | 该行高度指标的读取视图，含速度及观测覆盖 |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 业务关联 | 按系统主键限定范围 |
| `scope_id` | [site_system](site_system.md) · `id` | 按类型匹配 | 先核对 `scope`，仅在类型对应时匹配 |
| `scope_id` | [power_device](power_device.md) · `id` | 按类型匹配 | 先核对 `scope`，仅在类型对应时匹配 |
| `scope_id` | [device_component](device_component.md) · `id` | 按类型匹配 | 先核对 `scope`，仅在类型对应时匹配 |

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_period_height` | 唯一 | `system_id, period_type, period_start, scope, scope_id, metric_code, height_m, value_basis, aggregation_key` |
| `ix_pheight_curve` | 普通 | `scope, scope_id, metric_code, period_type, period_start, value_basis, aggregation_key, height_m` |

全备记录的 CHECK 约束名称有 `ck_pheight_basis`、`ck_pheight_counts`、`ck_pheight_extrema`、`ck_pheight_range`、`ck_pheight_scope`、`ck_pheight_type`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
