# 设备部件 · `device_component`

[返回数据库目录](../README.md) · [模块 1 账号、系统与设备档案](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

一行表示一台动力设备下的具体部件。类型与槽位共同区分传感器、编码器和电机。

**主键**　`id`　　**字段**　16 个　　**索引**　5 个　　**12 月 18 日盘点**　16 行

## 在系统里的用途

**后端业务**　设备拓扑、点表绑定及部件采样按设备归属定位具体部件。

**前端页面**　首页钢绳、动力详情、历史曲线以及部件拉力筛选。

**核对要点**　钢绳编号、传感器运行键和数据库部件主键各有用途。查某根钢绳时要同时限定系统和动力设备。部件更换后，旧样本仍归原部件。

对应代码见 [SchemaJdbc](../../../../../src/main/java/com/company/project/repository/cleaning/SchemaJdbc.java#L58)、[ManagementArchiveStore](../../../../../src/main/java/com/company/project/repository/cleaning/ManagementArchiveStore.java#L73)、[RunDataStore](../../../../../src/main/java/com/company/project/repository/cleaning/RunDataStore.java#L140)。

后端分册见[设备档案与采集配置](../../后端22版/05_设备档案与采集配置.md)、[历史列表与运行详情](../../后端22版/09_历史列表与运行详情.md)。前端分册见[首页实时数据与罐体展示](../../前端13版/06_首页实时数据与罐体展示.md)、[动力详情与拉力趋势](../../前端13版/07_动力详情与拉力趋势.md)、[单轮详情与曲线切换](../../前端13版/10_单轮详情与曲线切换.md)、[拉力明细与设备合力](../../前端13版/15_拉力明细与设备合力.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 部件稳定主键。更换实物生成新 ID |
| 2 | `device_id` | `BIGINT` | 否 | — | 所属动力设备，外键关联 power_device.id |
| 3 | `component_type` | `VARCHAR(24)` | 否 | — | TENSION_SENSOR 拉力传感器、HEIGHT_ENCODER 高度编码器、DRIVE_MOTOR 电机 |
| 4 | `slot_no` | `SMALLINT` | 否 | — | 设备内同类部件槽位，正整数，不固定传感器数量 |
| 5 | `component_code` | `VARCHAR(64)` | 否 | — | 部件编号，本设备内唯一 |
| 6 | `component_name` | `VARCHAR(100)` | 否 | — | 部件名称 |
| 7 | `rope_code` | `VARCHAR(64)` | 是 | `NULL` | 传感器对应钢绳编号，非传感器为空 |
| 8 | `rope_name` | `VARCHAR(100)` | 是 | `NULL` | 钢绳展示名称，如钢绳1-1 |
| 9 | `enabled` | `TINYINT` | 否 | `'0'` | 是否启用部件 |
| 10 | `deleted` | `TINYINT` | 否 | `'0'` | 逻辑删除标志。0 为未删除，1 为已删除 |
| 11 | `active_slot` | `SMALLINT` | 是 | 存储生成列 | 生成列。启用且未删除时取 slot_no，其他情况为 NULL，供唯一索引限制在用槽位 |
| 12 | `created_at` | `DATETIME(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 创建时间，UTC |
| 13 | `updated_at` | `DATETIME(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 修改时间，UTC |
| 14 | `runtime_key` | `VARCHAR(64)` | 是 | `NULL` | 不可编辑的测点绑定身份 |
| 15 | `rope_key` | `VARCHAR(64)` | 是 | `NULL` | 不可编辑的钢绳绑定身份，非传感器为空 |
| 16 | `attributes_json` | `JSON` | 是 | `NULL` | 部件安装属性、原阈值与迁移证据 |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `device_id` | [power_device](power_device.md) · `id` | 数据库外键 | 按动力设备主键关联 |

**从其他表查回本表**

- [alarm_event](alarm_event.md) 的 `object_id` 对应本表 `id`（按类型匹配），先核对 `object_type`，仅在类型对应时匹配。
- [component_sample](component_sample.md) 的 `component_id` 对应本表 `id`（业务关联）。
- [field_behavior_log](field_behavior_log.md) 的 `object_id` 对应本表 `id`（按类型匹配），先核对 `object_type`，仅在类型对应时匹配。
- [period_height_summary](period_height_summary.md) 的 `scope_id` 对应本表 `id`（按类型匹配），先核对 `scope`，仅在类型对应时匹配。
- [run_force_representative](run_force_representative.md) 的 `component_id` 对应本表 `id`（业务关联）。
- [run_height_summary](run_height_summary.md) 的 `scope_id` 对应本表 `id`（按类型匹配），先核对 `scope`，仅在类型对应时匹配。
- [run_metric_summary](run_metric_summary.md) 的 `scope_id` 对应本表 `id`（按类型匹配），先核对 `scope`，仅在类型对应时匹配。

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_component_code` | 唯一 | `device_id, component_code` |
| `uk_component_runtime` | 唯一 | `device_id, runtime_key` |
| `uk_component_slot` | 唯一 | `device_id, component_type, active_slot` |
| `ix_component_list` | 普通 | `device_id, deleted, enabled, component_type, id` |

全备记录的 CHECK 约束名称有 `ck_component_flags`、`ck_component_rope`、`ck_component_slot`、`ck_component_type`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
