# 系统运行参数 · `system_parameter`

[返回数据库目录](../README.md) · [模块 2 配置、参数与设备指令](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

一行描述某系统的一项参数，同时保留期望值、观测值和生效信息。

**主键**　`id`　　**字段**　19 个　　**索引**　3 个　　**12 月 18 日盘点**　5 行

## 在系统里的用途

**后端业务**　参数写入与现场回读分别更新，结合最近操作记录确认生效版本和结果。

**前端页面**　设置参数页读取保存值、现场值和回执。首页下次启动读数还有独立的实时来源。

**核对要点**　核对参数修改时一起看 desired_version、applied_version、observed_at 和 observed_quality。读数过期、仍待确认或点位不可写均可能造成页面与保存值不同。

对应代码见 [CommandDataStore](../../../../../src/main/java/com/company/project/repository/cleaning/CommandDataStore.java#L42)。

后端分册见[设备指令与回执](../../后端22版/13_设备指令与回执.md)、[运行参数与设置](../../后端22版/14_运行参数与设置.md)。前端分册见[运行参数与拉力设置](../../前端13版/13_运行参数与拉力设置.md)、[首页实时数据与罐体展示](../../前端13版/06_首页实时数据与罐体展示.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 参数主键 |
| 2 | `system_id` | `BIGINT` | 否 | — | 所属系统，外键关联 site_system.id |
| 3 | `parameter_key` | `VARCHAR(64)` | 否 | — | 系统内唯一业务参数键 |
| 4 | `parameter_name` | `VARCHAR(100)` | 否 | — | 中文参数名称 |
| 5 | `unit` | `VARCHAR(16)` | 否 | — | 业务单位。时刻可用 HH:mm，间隔用 s |
| 6 | `value_type` | `VARCHAR(16)` | 否 | — | 值类型为 TIME_OF_DAY 当天时刻、INTEGER 整数、DECIMAL 小数 |
| 7 | `desired_value` | `VARCHAR(128)` | 是 | `NULL` | 规范拟下发值，HH:mm 或十进制字符串 |
| 8 | `desired_version` | `BIGINT` | 否 | `'0'` | 拟下发版本。同组参数在事务内使用同一版本 |
| 9 | `observed_value` | `VARCHAR(128)` | 是 | `NULL` | 最后已知的规范现场读回值 |
| 10 | `observed_at` | `DATETIME(3)` | 是 | `NULL` | 最后有效读回时间，UTC |
| 11 | `observed_quality` | `VARCHAR(16)` | 否 | `'MISSING'` | 读回质量为 GOOD 有效、INVALID 无效、MISSING 缺测、STALE 过期 |
| 12 | `applied_version` | `BIGINT` | 是 | `NULL` | 已确认生效的请求版本，不等于 PLC 原生版本 |
| 13 | `apply_state` | `VARCHAR(16)` | 否 | `'UNSUPPORTED'` | 生效状态为 SAVED 保存、PENDING 待确认、APPLIED 生效、FAILED 失败、UNCONFIRMED 未确认、UNSUPPORTED 未支持 |
| 14 | `writable` | `TINYINT` | 否 | `'0'` | 映射是否具备写能力，非用户权限 |
| 15 | `write_mapping_key` | `VARCHAR(100)` | 是 | `NULL` | 配置中的下发映射键 |
| 16 | `feedback_mapping_key` | `VARCHAR(100)` | 是 | `NULL` | 配置中的现场读回映射键 |
| 17 | `modified_by` | `BIGINT` | 是 | `NULL` | 最近平台修改人，逻辑关联 user_account.id |
| 18 | `modified_at` | `DATETIME(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 拟下发值最近修改时间，UTC |
| 19 | `last_operation_id` | `BIGINT` | 是 | `NULL` | 逻辑关联 operation_record.id |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 数据库外键 | 按系统主键限定范围 |
| `modified_by` | [user_account](user_account.md) · `id` | 业务关联 | 按账号身份核对，页面通常显示名称 |
| `last_operation_id` | [operation_record](operation_record.md) · `id` | 业务关联 | 最近一次关联操作 |

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_parameter_key` | 唯一 | `system_id, parameter_key` |
| `ix_parameter_state` | 普通 | `system_id, apply_state, id` |

全备记录的 CHECK 约束名称有 `ck_parameter_applied`、`ck_parameter_apply`、`ck_parameter_observed`、`ck_parameter_quality`、`ck_parameter_type`、`ck_parameter_version`、`ck_parameter_write`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
