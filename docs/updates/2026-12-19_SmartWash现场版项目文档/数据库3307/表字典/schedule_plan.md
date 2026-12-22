# 排程定义 · `schedule_plan`

[返回数据库目录](../README.md) · [模块 7 导出、旧数据与预留功能](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

按计划编号保留系统的计划起点、间隔、执行方及预计时间等定义。

**主键**　`id`　　**字段**　17 个　　**索引**　4 个　　**12 月 18 日盘点**　0 行

## 在系统里的用途

**后端业务**　22 版主 Java 源码未见直接按表名读写。部分运行、操作结构保留可选的排程关联字段。

**前端页面**　没有独立排程管理入口。首页下次启动主要来自实际回读，设置时刻还有参数设置来源。

**核对要点**　计划时间只描述预期。核对实际启动应查运行开始时间、读数和日志，不能用计划推定设备已经运行。

后端分册见[首页与实时推送](../../后端22版/16_首页与实时推送.md)、[运行参数与设置](../../后端22版/14_运行参数与设置.md)。前端分册见[首页实时数据与罐体展示](../../前端13版/06_首页实时数据与罐体展示.md)、[运行参数与拉力设置](../../前端13版/13_运行参数与拉力设置.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 排程主键 |
| 2 | `schedule_code` | `VARCHAR(64)` | 否 | — | 排程唯一编号 |
| 3 | `system_id` | `BIGINT` | 否 | — | 所属系统，外键关联 site_system.id |
| 4 | `first_start_mode` | `VARCHAR(24)` | 否 | — | AT_TIME 定时、MANUAL 人工，未接入方式不开放执行 |
| 5 | `planned_at` | `DATETIME(3)` | 是 | `NULL` | 首次计划时刻，UTC。人工方式可空 |
| 6 | `timezone` | `VARCHAR(64)` | 否 | `'Asia/Shanghai'` | 业务日历时区 |
| 7 | `interval_minutes` | `INT` | 否 | — | 间隔分钟数，正整数。现场上限由映射校验 |
| 8 | `interval_basis` | `VARCHAR(16)` | 否 | — | FROM_START 按开始起算、FROM_END 按结束起算 |
| 9 | `set_speed_mpm` | `DECIMAL(10,4)` | 否 | — | 计划速度，米每分钟 |
| 10 | `top_dwell_seconds` | `INT` | 是 | `NULL` | 顶部停留秒数，未接入为空 |
| 11 | `enabled` | `TINYINT` | 否 | `'0'` | 是否启用排程 |
| 12 | `version` | `BIGINT` | 否 | `'1'` | 当前排程版本，修改时递增 |
| 13 | `apply_state` | `VARCHAR(16)` | 否 | `'SAVED'` | 生效状态为 SAVED 保存、PENDING 待确认、APPLIED 生效、FAILED 失败、UNCONFIRMED 未确认、UNSUPPORTED 未支持 |
| 14 | `executor` | `VARCHAR(16)` | 否 | `'FIELD'` | FIELD 现场执行、PLATFORM 平台执行 |
| 15 | `next_expected_at` | `DATETIME(3)` | 是 | `NULL` | 下一次预计开始时间，UTC。规则不全为空 |
| 16 | `updated_by` | `BIGINT` | 否 | — | 最近修改用户，逻辑关联 user_account.id |
| 17 | `updated_at` | `DATETIME(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 修改时间，UTC |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 数据库外键 | 按系统主键限定范围 |
| `updated_by` | [user_account](user_account.md) · `id` | 业务关联 | 按账号身份核对，页面通常显示名称 |

**从其他表查回本表**

- [operation_record](operation_record.md) 的 `schedule_id` 对应本表 `id`（业务关联）。
- [run_record](run_record.md) 的 `schedule_id` 对应本表 `id`（业务关联）。

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_schedule_code` | 唯一 | `schedule_code` |
| `ix_schedule_due` | 普通 | `executor, enabled, next_expected_at, id` |
| `ix_schedule_list` | 普通 | `system_id, enabled, id` |

全备记录的 CHECK 约束名称有 `ck_schedule_apply`、`ck_schedule_basis`、`ck_schedule_executor`、`ck_schedule_mode`、`ck_schedule_values`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
