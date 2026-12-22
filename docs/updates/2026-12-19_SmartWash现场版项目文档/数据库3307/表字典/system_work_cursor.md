# 旧计时观测游标 · `system_work_cursor`

[返回数据库目录](../README.md) · [模块 6 运行工时与结算](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

按系统与来源记录上次被旧计时流程接受的状态、会话和序号。

**主键**　`system_id, source_id`　　**字段**　6 个　　**索引**　1 个　　**12 月 18 日盘点**　0 行

## 在系统里的用途

**后端业务**　旧规则的观测衔接可用此表。新计时主要以工时结算及区间证据为准。

**前端页面**　没有直接页面。不能据此表为空判断页面累计工时丢失或实时采集中断。

**核对要点**　实时入库进度看 ingestion_checkpoint 及待写队列。本表的 last_sequence 只描述工时业务观测。

对应代码见 [SystemWorkStore](../../../../../src/main/java/com/company/project/repository/cleaning/SystemWorkStore.java#L39)、[JdbcRuntimeHistoryDao](../../../../../src/main/java/com/company/project/repository/cleaning/JdbcRuntimeHistoryDao.java#L173)。

后端分册见[周期统计与工时](../../后端22版/10_周期统计与工时.md)、[实时入库与故障恢复](../../后端22版/08_实时入库与故障恢复.md)。前端分册见[动力详情与拉力趋势](../../前端13版/07_动力详情与拉力趋势.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `system_id` **PK** | `BIGINT` | 否 | — | 所属系统主键 |
| 2 | `source_id` **PK** | `BIGINT` | 否 | — | 对应的采集来源主键 |
| 3 | `session_key` | `VARCHAR(180)` | 否 | — | 计时观测会话键，识别数据来源会话切换 |
| 4 | `last_sequence` | `BIGINT` | 否 | — | 该计时会话已处理到的观测序号 |
| 5 | `observed_ms` | `BIGINT` | 否 | — | 最后观测时刻，Unix 纪元毫秒 |
| 6 | `work_state` | `VARCHAR(16)` | 否 | — | 上次计时观测的工作状态，供后续衔接 |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 业务关联 | 按系统主键限定范围 |
| `source_id` | [data_source](data_source.md) · `id` | 业务关联 | 来源主键，与来源编码分开 |

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `system_id, source_id` |

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
