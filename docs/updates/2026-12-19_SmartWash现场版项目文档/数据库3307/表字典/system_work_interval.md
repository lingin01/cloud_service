# 工时覆盖区间 · `system_work_interval`

[返回数据库目录](../README.md) · [模块 6 运行工时与结算](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

在系统的一个业务日内保存合并后的计时起止区间。

**主键**　`system_id, business_date, start_ms`　　**字段**　4 个　　**索引**　2 个　　**12 月 18 日盘点**　2,388 行

## 在系统里的用途

**后端业务**　跨午夜先拆分，按系统及日期锁定相邻或重叠区间，合并后只把新增的时间计入日值和总值。

**前端页面**　累计工时与周期工时的计算依据，无独立区间列表。

**核对要点**　同一系统四台动力同时运行不会算成四倍。计时时长以毫秒差计算，接壤区间合并不重复增加交界时刻。

对应代码见 [SystemWorkStore](../../../../../src/main/java/com/company/project/repository/cleaning/SystemWorkStore.java#L178)、[SummaryDataStore](../../../../../src/main/java/com/company/project/repository/cleaning/SummaryDataStore.java#L136)。

后端分册见[周期统计与工时](../../后端22版/10_周期统计与工时.md)。前端分册见[动力详情与拉力趋势](../../前端13版/07_动力详情与拉力趋势.md)、[统计档案与数据对比](../../前端13版/11_统计档案与数据对比.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `system_id` **PK** | `BIGINT` | 否 | — | 所属系统主键 |
| 2 | `business_date` **PK** | `DATE` | 否 | — | 按北京时间划分的工时业务日 |
| 3 | `start_ms` **PK** | `BIGINT` | 否 | — | 合并后区间起点的 Unix 纪元毫秒 |
| 4 | `end_ms` | `BIGINT` | 否 | — | 合并后区间终点的 Unix 纪元毫秒，以终点减起点计算时长 |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 业务关联 | 按系统主键限定范围 |

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `system_id, business_date, start_ms` |
| `ix_system_work_interval_end` | 普通 | `system_id, business_date, end_ms, start_ms` |

全备记录的 CHECK 约束名称有 `ck_system_work_interval`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
