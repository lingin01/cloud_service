# 动力设备 · `power_device`

[返回数据库目录](../README.md) · [模块 1 账号、系统与设备档案](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

一行表示某系统中的一台动力设备，保存槽位、名称、安装位置及稳定运行键。

**主键**　`id`　　**字段**　13 个　　**索引**　4 个　　**12 月 18 日盘点**　4 行

## 在系统里的用途

**后端业务**　组装系统拓扑，解析动力编码与运行键，关联其下的传感器、编码器及电机。

**前端页面**　首页动力卡片、动力详情、历史选动力以及数据管理的设备筛选。

**核对要点**　槽位用于显示顺序。改名后应按稳定键和历史名称快照核对旧轮次。档案启用状态和本轮实际参与范围要分别看。

对应代码见 [SchemaJdbc](../../../../../src/main/java/com/company/project/repository/cleaning/SchemaJdbc.java#L57)、[ManagementArchiveStore](../../../../../src/main/java/com/company/project/repository/cleaning/ManagementArchiveStore.java#L50)。

后端分册见[设备档案与采集配置](../../后端22版/05_设备档案与采集配置.md)、[历史列表与运行详情](../../后端22版/09_历史列表与运行详情.md)。前端分册见[首页实时数据与罐体展示](../../前端13版/06_首页实时数据与罐体展示.md)、[动力详情与拉力趋势](../../前端13版/07_动力详情与拉力趋势.md)、[单轮详情与曲线切换](../../前端13版/10_单轮详情与曲线切换.md)、[拉力明细与设备合力](../../前端13版/15_拉力明细与设备合力.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 动力设备稳定主键 |
| 2 | `system_id` | `BIGINT` | 否 | — | 所属系统，外键关联 site_system.id |
| 3 | `device_code` | `VARCHAR(64)` | 否 | — | 设备编号，同系统唯一，可修改 |
| 4 | `device_name` | `VARCHAR(100)` | 否 | — | 动力设备名称 |
| 5 | `installation_position` | `VARCHAR(150)` | 是 | `NULL` | 安装位置 |
| 6 | `enabled` | `TINYINT` | 否 | `'0'` | 档案是否启用。运行参与由配置声明 |
| 7 | `created_at` | `DATETIME(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 创建时间，UTC |
| 8 | `updated_at` | `DATETIME(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 修改时间，UTC |
| 9 | `deleted` | `TINYINT` | 否 | `'0'` | 逻辑删除标志。0 为未删除，1 为已删除 |
| 10 | `runtime_key` | `VARCHAR(64)` | 是 | `NULL` | 不可编辑的现场绑定身份。不同于可修改设备编号 |
| 11 | `slot_no` | `INT` | 否 | `'1'` | 现场映射顺序，正整数且不限定四台 |
| 12 | `last_maintenance_at` | `DATETIME(3)` | 是 | `NULL` | 最近维护时间 UTC |
| 13 | `threshold_snapshot` | `JSON` | 是 | `NULL` | 本设备阈值草稿与现场确认版本 |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 数据库外键 | 按系统主键限定范围 |

**从其他表查回本表**

- [alarm_event](alarm_event.md) 的 `object_id` 对应本表 `id`（按类型匹配），先核对 `object_type`，仅在类型对应时匹配。
- [component_sample](component_sample.md) 的 `device_id` 对应本表 `id`（业务关联）。
- [device_component](device_component.md) 的 `device_id` 对应本表 `id`（数据库外键）。
- [device_force_total](device_force_total.md) 的 `device_id` 对应本表 `id`（业务关联）。
- [field_behavior_log](field_behavior_log.md) 的 `object_id` 对应本表 `id`（按类型匹配），先核对 `object_type`，仅在类型对应时匹配。
- [operation_record](operation_record.md) 的 `target_id` 对应本表 `id`（按类型匹配），先核对 `target_type`，仅在类型对应时匹配。
- [period_height_summary](period_height_summary.md) 的 `scope_id` 对应本表 `id`（按类型匹配），先核对 `scope`，仅在类型对应时匹配。
- [run_force_representative](run_force_representative.md) 的 `device_id` 对应本表 `id`（业务关联）。
- [run_height_summary](run_height_summary.md) 的 `scope_id` 对应本表 `id`（按类型匹配），先核对 `scope`，仅在类型对应时匹配。
- [run_metric_summary](run_metric_summary.md) 的 `scope_id` 对应本表 `id`（按类型匹配），先核对 `scope`，仅在类型对应时匹配。

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_device_code` | 唯一 | `system_id, device_code` |
| `uk_device_runtime` | 唯一 | `system_id, runtime_key` |
| `ix_device_list` | 普通 | `system_id, deleted, enabled, id` |

全备记录的 CHECK 约束名称有 `ck_device_flags`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
