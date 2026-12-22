# 工时结算凭据 · `system_work_settlement`

[返回数据库目录](../README.md) · [模块 6 运行工时与结算](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

按系统、来源、结算类型和段键保存一次结算的时间证据。

**主键**　`system_id, source_id, settlement_type, segment_key`　　**字段**　8 个　　**索引**　2 个　　**12 月 18 日盘点**　132 行

## 在系统里的用途

**后端业务**　自动轮结束或手动段确认时登记。重复结算会按键比较已有证据，避免同一段再次增加累计时长。

**前端页面**　没有单独的结算页面，间接影响运行工时，后台原始采样清理也使用这类凭据。

**核对要点**　自动轮通常用 run_id 查证。手动段可没有运行主记录。motion_ms 与包含符合规则的停留区间的结算工时口径不同。

对应代码见 [SystemWorkStore](../../../../../src/main/java/com/company/project/repository/cleaning/SystemWorkStore.java#L82)、[EvidenceCommitCheck](../../../../../src/main/java/com/company/project/repository/cleaning/EvidenceCommitCheck.java#L154)。

后端分册见[周期统计与工时](../../后端22版/10_周期统计与工时.md)、[原始采样自动清理](../../后端22版/19_原始采样自动清理.md)。前端分册见[动力详情与拉力趋势](../../前端13版/07_动力详情与拉力趋势.md)、[单轮详情与曲线切换](../../前端13版/10_单轮详情与曲线切换.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `system_id` **PK** | `BIGINT` | 否 | — | 所属系统主键 |
| 2 | `source_id` **PK** | `BIGINT` | 否 | — | 对应的采集来源主键 |
| 3 | `settlement_type` **PK** | `VARCHAR(16)` | 否 | — | 结算类型。AUTOMATIC 表示自动轮，MANUAL 表示手动工作段 |
| 4 | `segment_key` **PK** | `VARCHAR(180)` | 否 | — | 结算段的稳定业务标识，与系统、来源和类型共同防止重复结算 |
| 5 | `run_id` | `BIGINT` | 是 | `NULL` | 自动结算可指向的运行主键。手动工作段可为空 |
| 6 | `motion_ms` | `BIGINT` | 是 | `NULL` | 本次自动轮结算对应的运动时长，毫秒 |
| 7 | `interval_snapshot` | `JSON` | 否 | — | 结算时采用的时间区间证据，重放时核对内容是否一致 |
| 8 | `settled_at` | `DATETIME(3)` | 否 | — | 工时结算写入时刻，UTC |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 业务关联 | 按系统主键限定范围 |
| `source_id` | [data_source](data_source.md) · `id` | 业务关联 | 来源主键，与来源编码分开 |
| `run_id` | [run_record](run_record.md) · `id` | 业务关联 | 按同一轮关联，另核对系统范围 |

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `system_id, source_id, settlement_type, segment_key` |
| `uk_work_settlement_run` | 唯一 | `run_id` |

全备记录的 CHECK 约束名称有 `ck_work_settlement_motion`、`ck_work_settlement_type`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
