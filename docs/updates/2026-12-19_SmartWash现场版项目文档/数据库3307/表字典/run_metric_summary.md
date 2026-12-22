# 单轮指标摘要 · `run_metric_summary`

[返回数据库目录](../README.md) · [模块 5 单轮与周期统计](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

按轮次、对象、指标及统计口径保存总和、次数和极值等摘要。

**主键**　`id`　　**字段**　18 个　　**索引**　3 个　　**12 月 18 日盘点**　7,717 行

## 在系统里的用途

**后端业务**　随归轮计算指标和系统拉力摘要，为后续查询、对账及证据清理提供依据。

**前端页面**　单轮指标与合力、导出等使用相应摘要或运行快照。不能据页面有一个平均数就认定每次都读取本表。

**核对要点**　同一口径且 valid_count 大于零时，均值按 sum_value 除以 valid_count。expected_count 用于判断覆盖程度。应区分实际与展示口径。

对应代码见 [RunDataStore](../../../../../src/main/java/com/company/project/repository/cleaning/RunDataStore.java#L354)、[SummaryDataStore](../../../../../src/main/java/com/company/project/repository/cleaning/SummaryDataStore.java)、[EvidenceCommitCheck](../../../../../src/main/java/com/company/project/repository/cleaning/EvidenceCommitCheck.java#L247)。

后端分册见[历史列表与运行详情](../../后端22版/09_历史列表与运行详情.md)、[周期统计与工时](../../后端22版/10_周期统计与工时.md)。前端分册见[系统历史列表与日期筛选](../../前端13版/09_系统历史列表与日期筛选.md)、[单轮详情与曲线切换](../../前端13版/10_单轮详情与曲线切换.md)、[导出任务与下载](../../前端13版/12_导出任务与下载.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 运行指标摘要主键 |
| 2 | `run_id` | `BIGINT` | 否 | — | 所属运行主记录，逻辑关联 run_record.id |
| 3 | `scope` | `VARCHAR(16)` | 否 | — | 对象范围为 SYSTEM 系统、DEVICE 设备、COMPONENT 部件 |
| 4 | `scope_id` | `BIGINT` | 否 | — | 由 scope 决定所指系统、动力设备或部件的主键，不可跨类型直接比较 |
| 5 | `metric_code` | `VARCHAR(32)` | 否 | — | 固定指标，如 ROPE_FORCE、MOTOR_FORCE、ROPE_TOTAL |
| 6 | `value_basis` | `VARCHAR(16)` | 否 | — | 数值口径。ACTUAL 使用实际值，DISPLAY 使用展示值，比较时需保持一致 |
| 7 | `aggregation_key` | `VARCHAR(64)` | 否 | — | 参与部件、覆盖和计算规则的可比较口径键 |
| 8 | `sum_value` | `DECIMAL(30,6)` | 否 | `'0.000000'` | 本口径所有有效观测值的合计。取均值还需除以有效次数 |
| 9 | `expected_count` | `BIGINT` | 否 | `'0'` | 应有观察次数 |
| 10 | `valid_count` | `BIGINT` | 否 | `'0'` | 有效观察次数，平均分母 |
| 11 | `min_value` | `DECIMAL(20,6)` | 是 | `NULL` | 最小值，零有效次数时为空 |
| 12 | `max_value` | `DECIMAL(20,6)` | 是 | `NULL` | 最大值，零有效次数时为空 |
| 13 | `min_at` | `DATETIME(3)` | 是 | `NULL` | 最小值观察时间，UTC |
| 14 | `max_at` | `DATETIME(3)` | 是 | `NULL` | 最大值观察时间，UTC |
| 15 | `min_evidence` | `JSON` | 是 | `NULL` | 最小值批次、原始测点及设备高度证据 |
| 16 | `max_evidence` | `JSON` | 是 | `NULL` | 最大值批次、原始测点及设备高度证据 |
| 17 | `rule_version` | `VARCHAR(64)` | 否 | — | 统计规则版本 |
| 18 | `updated_at` | `DATETIME(3)` | 否 | — | 累计更新时间，UTC |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `run_id` | [run_record](run_record.md) · `id` | 业务关联 | 按同一轮关联，另核对系统范围 |
| `scope_id` | [site_system](site_system.md) · `id` | 按类型匹配 | 先核对 `scope`，仅在类型对应时匹配 |
| `scope_id` | [power_device](power_device.md) · `id` | 按类型匹配 | 先核对 `scope`，仅在类型对应时匹配 |
| `scope_id` | [device_component](device_component.md) · `id` | 按类型匹配 | 先核对 `scope`，仅在类型对应时匹配 |

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_run_metric` | 唯一 | `run_id, scope, scope_id, metric_code, value_basis, aggregation_key` |
| `ix_metric_scope` | 普通 | `scope, scope_id, metric_code, value_basis, run_id` |

全备记录的 CHECK 约束名称有 `ck_metric_basis`、`ck_metric_counts`、`ck_metric_extrema`、`ck_metric_scope`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
