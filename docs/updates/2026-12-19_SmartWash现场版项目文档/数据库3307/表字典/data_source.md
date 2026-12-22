# 采集来源 · `data_source`

[返回数据库目录](../README.md) · [模块 1 账号、系统与设备档案](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

一行表示某个系统的一个通信来源，如一个 PLC 数据源。

**主键**　`id`　　**字段**　10 个　　**索引**　4 个　　**12 月 18 日盘点**　1 行

## 在系统里的用途

**后端业务**　设备注册、采集配置和读组调度使用来源编码。采样、操作与事件在持久化时使用来源主键。

**前端页面**　首页和实时点位读数、采集设置中的来源列表。

**核对要点**　页面运行上下文里的 deviceId 可能指来源编码。数据库的 power_device.id 则标识动力设备。两类 ID 不能互换。

对应代码见 [SchemaJdbc](../../../../../src/main/java/com/company/project/repository/cleaning/SchemaJdbc.java#L47)、[PlcPublishedConfigurationStore](../../../../../src/main/java/com/company/project/repository/cleaning/PlcPublishedConfigurationStore.java#L65)。

后端分册见[设备档案与采集配置](../../后端22版/05_设备档案与采集配置.md)、[PLC采集与实时数据](../../后端22版/06_PLC采集与实时数据.md)。前端分册见[首页实时数据与罐体展示](../../前端13版/06_首页实时数据与罐体展示.md)、[采集设置与点表发布](../../前端13版/16_采集设置与点表发布.md)、[实时点位与现场诊断](../../前端13版/18_实时点位与现场诊断.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 来源稳定主键 |
| 2 | `system_id` | `BIGINT` | 否 | — | 所属系统，外键关联 site_system.id |
| 3 | `source_code` | `VARCHAR(64)` | 否 | — | 系统内稳定接入标识，如 plc-001 |
| 4 | `source_name` | `VARCHAR(100)` | 否 | — | 来源名称，如现场控制柜 |
| 5 | `source_kind` | `VARCHAR(24)` | 否 | — | 来源类型为 PLC、HOST、GATEWAY |
| 6 | `protocol` | `VARCHAR(24)` | 否 | — | 当前发布协议，如 MODBUS_TCP、MQTT。适配器注册表校验 |
| 7 | `enabled` | `TINYINT` | 否 | `'0'` | 是否启用接入 |
| 8 | `deleted` | `TINYINT` | 否 | `'0'` | 逻辑删除标志。0 为未删除，1 为已删除 |
| 9 | `created_at` | `DATETIME(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 创建时间，UTC |
| 10 | `updated_at` | `DATETIME(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 修改时间，UTC |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 数据库外键 | 按系统主键限定范围 |

**从其他表查回本表**

- [alarm_definition](alarm_definition.md) 的 `source_id` 对应本表 `id`（业务关联）。
- [alarm_event](alarm_event.md) 的 `source_id` 对应本表 `id`（业务关联）。
- [component_sample](component_sample.md) 的 `source_id` 对应本表 `id`（业务关联）。
- [device_force_total](device_force_total.md) 的 `source_id` 对应本表 `id`（业务关联）。
- [field_behavior_log](field_behavior_log.md) 的 `source_id` 对应本表 `id`（业务关联）。
- [ingestion_checkpoint](ingestion_checkpoint.md) 的 `source_id` 对应本表 `id`（业务关联）。
- [operation_record](operation_record.md) 的 `source_id` 对应本表 `id`（业务关联）。
- [run_record](run_record.md) 的 `source_id` 对应本表 `id`（业务关联）。
- [system_work_cursor](system_work_cursor.md) 的 `source_id` 对应本表 `id`（业务关联）。
- [system_work_settlement](system_work_settlement.md) 的 `source_id` 对应本表 `id`（业务关联）。

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_source_code` | 唯一 | `system_id, source_code` |
| `uk_source_runtime` | 唯一 | `source_code` |
| `ix_source_list` | 普通 | `system_id, deleted, enabled, id` |

全备记录的 CHECK 约束名称有 `ck_source_flags`、`ck_source_kind`、`ck_source_protocol`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
