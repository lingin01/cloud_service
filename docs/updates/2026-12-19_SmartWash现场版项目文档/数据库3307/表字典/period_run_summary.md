# 周期运行统计 · `period_run_summary`

[返回数据库目录](../README.md) · [模块 5 单轮与周期统计](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

一个系统在一个统计窗口的运行次数、运动时长、分范围快照及计算版本。

**主键**　`id`　　**字段**　19 个　　**索引**　2 个　　**12 月 18 日盘点**　36 行

## 在系统里的用途

**后端业务**　后台登记需要更新的周期，按窗口发布已重算的统计结果。

**前端页面**　统计档案及相关周期查询。已提交的历史列表可以早于周期汇总更新。

**核对要点**　次数按开轮日归属，运动时长可按自然日拆分。请求版本领先已算版本时要检查重算进度，不能把旧结果当成最新值。

对应代码见 [SummaryDataStore](../../../../../src/main/java/com/company/project/repository/cleaning/SummaryDataStore.java#L43)、[JdbcRuntimeHistoryDao](../../../../../src/main/java/com/company/project/repository/cleaning/JdbcRuntimeHistoryDao.java#L197)。

后端分册见[周期统计与工时](../../后端22版/10_周期统计与工时.md)、[后台任务与线程](../../后端22版/20_后台任务与线程.md)。前端分册见[统计档案与数据对比](../../前端13版/11_统计档案与数据对比.md)、[动力详情与拉力趋势](../../前端13版/07_动力详情与拉力趋势.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 周期运行统计主键 |
| 2 | `system_id` | `BIGINT` | 否 | — | 业务所属系统，逻辑关联 site_system.id |
| 3 | `period_type` | `VARCHAR(16)` | 否 | — | 统计窗口。DAY 日、MONTH 月、QUARTER 季、HALF_YEAR 半年、YEAR 年 |
| 4 | `period_start` | `DATE` | 否 | — | 北京时间周期起日，包含 |
| 5 | `period_end` | `DATE` | 否 | — | 北京时间下一周期起日，不包含 |
| 6 | `started_count` | `BIGINT` | 否 | `'0'` | 按实际开始时间归属的启动次数 |
| 7 | `normal_completed_count` | `BIGINT` | 否 | `'0'` | 按开始周期归属的正常完成次数 |
| 8 | `abnormal_completed_count` | `BIGINT` | 否 | `'0'` | 按开始周期归属的异常完成次数 |
| 9 | `abnormal_ended_count` | `BIGINT` | 否 | `'0'` | 按开始周期归属的异常结束次数 |
| 10 | `interrupted_count` | `BIGINT` | 否 | `'0'` | 观测中断轮次数 |
| 11 | `open_count` | `BIGINT` | 否 | `'0'` | 尚未结束轮次数 |
| 12 | `motion_ms` | `BIGINT` | 否 | `'0'` | 周期内实际发生的运动毫秒，跨午夜拆分 |
| 13 | `data_through` | `DATETIME(3)` | 是 | `NULL` | 可靠处理的数据截止时间，UTC |
| 14 | `computed_at` | `DATETIME(3)` | 否 | — | 计算时间，UTC |
| 15 | `rule_version` | `VARCHAR(64)` | 否 | — | 归属及统计规则版本，新口径可覆盖重建 |
| 16 | `requested_version` | `BIGINT` | 否 | `'1'` | 统计更新请求版本 |
| 17 | `computed_version` | `BIGINT` | 否 | `'0'` | 已完成版本 |
| 18 | `scope_snapshots` | `JSON` | 是 | `NULL` | 该周期系统及各设备统计视图，恢复同一套查询契约 |
| 19 | `actual_height_rebuild_pending` | `TINYINT` | 否 | `'0'` | 历史修订后，实际值和展示值的高度汇总是否仍需重建 |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 业务关联 | 按系统主键限定范围 |

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_period_run` | 唯一 | `system_id, period_type, period_start` |

全备记录的 CHECK 约束名称有 `ck_period_actual_height_rebuild`、`ck_prun_counts`、`ck_prun_partition`、`ck_prun_range`、`ck_prun_type`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
