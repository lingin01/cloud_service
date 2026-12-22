# 系统周期工时 · `system_work_period`

[返回数据库目录](../README.md) · [模块 6 运行工时与结算](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

每个系统和周期起点按周期类型登记一个工时统计结果及版本。

**主键**　`system_id, period_type, period_start`　　**字段**　8 个　　**索引**　1 个　　**12 月 18 日盘点**　29 行

## 在系统里的用途

**后端业务**　日值变动后通知相关窗口。后台比较请求版本与已计算版本，刷新需要更新的结果。

**前端页面**　相应周期档案工时和统计读数。当前页面能否进入独立档案路由见前端分册。

**核对要点**　work_ms 可以为空。先核对版本与计算时间，再解释为有工时、无工时或尚未就绪，避免把未计算显示成零。

对应代码见 [SummaryDataStore](../../../../../src/main/java/com/company/project/repository/cleaning/SummaryDataStore.java#L109)、[JdbcRuntimeHistoryDao](../../../../../src/main/java/com/company/project/repository/cleaning/JdbcRuntimeHistoryDao.java#L193)。

后端分册见[周期统计与工时](../../后端22版/10_周期统计与工时.md)、[后台任务与线程](../../后端22版/20_后台任务与线程.md)。前端分册见[统计档案与数据对比](../../前端13版/11_统计档案与数据对比.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `system_id` **PK** | `BIGINT` | 否 | — | 所属系统主键 |
| 2 | `period_type` **PK** | `VARCHAR(16)` | 否 | — | 统计窗口。DAY 日、MONTH 月、QUARTER 季、HALF_YEAR 半年、YEAR 年 |
| 3 | `period_start` **PK** | `DATE` | 否 | — | 窗口开始日，包含该日 |
| 4 | `period_end` | `DATE` | 否 | — | 下一窗口起始日，不含该日 |
| 5 | `work_ms` | `BIGINT` | 是 | `NULL` | 本窗口确认的工时毫秒数，尚未得到结果时可为空 |
| 6 | `requested_version` | `BIGINT` | 否 | `'1'` | 最近一次请求重算的版本 |
| 7 | `computed_version` | `BIGINT` | 否 | `'0'` | 当前已完成计算的版本 |
| 8 | `computed_at` | `DATETIME(3)` | 是 | `NULL` | 本次结果计算时刻，UTC |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 业务关联 | 按系统主键限定范围 |

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `system_id, period_type, period_start` |

全备记录的 CHECK 约束名称有 `ck_system_work_period_range`、`ck_system_work_period_type`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
