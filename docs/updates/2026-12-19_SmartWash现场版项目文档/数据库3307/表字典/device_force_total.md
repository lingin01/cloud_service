# 动力设备合力 · `device_force_total`

[返回数据库目录](../README.md) · [模块 3 实时采集与运行归档](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

同一设备、采集批次和合力来源对应一条合力记录。传感器合力与电机口径分开。

**主键**　`id`　　**字段**　20 个　　**索引**　5 个　　**12 月 18 日盘点**　252,990 行

## 在系统里的用途

**后端业务**　按相同来源、会话、序号、设备和采集条件整理合力证据，保存实测和展示值及质量。

**前端页面**　总拉力管理、按设备合力筛选导出。首页上的实时总量另由实时视图提供。

**核对要点**　先分清设备级与系统级，再核对 total_source、quality 和同批次标识。明细缺失时不能把缺测当成零补加，也不能直接把两种来源相加。

对应代码见 [DeviceForceTotalStore](../../../../../src/main/java/com/company/project/repository/cleaning/DeviceForceTotalStore.java#L95)、[ForceManagementData](../../../../../src/main/java/com/company/project/repository/cleaning/ForceManagementData.java#L41)。

后端分册见[拉力数据管理](../../后端22版/17_拉力数据管理.md)、[历史列表与运行详情](../../后端22版/09_历史列表与运行详情.md)。前端分册见[拉力明细与设备合力](../../前端13版/15_拉力明细与设备合力.md)、[导出任务与下载](../../前端13版/12_导出任务与下载.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 设备合力行主键 |
| 2 | `system_id` | `BIGINT` | 否 | — | 所属系统，关联 site_system.id |
| 3 | `device_id` | `BIGINT` | 否 | — | 所属动力设备，关联 power_device.id |
| 4 | `source_id` | `BIGINT` | 否 | — | 采集来源，关联 data_source.id |
| 5 | `source_session` | `VARCHAR(64)` | 否 | — | 采集会话，与来源和序号配合定位同批读数 |
| 6 | `sample_seq` | `BIGINT` | 否 | — | 该来源会话中的采样序号 |
| 7 | `config_version_id` | `BIGINT` | 否 | — | 解释这批数据时使用的配置记录主键 |
| 8 | `mapping_version` | `BIGINT` | 是 | `NULL` | 读数采用的点位映射版本，区别于配置记录主键 |
| 9 | `read_group_key` | `VARCHAR(100)` | 否 | — | 合力来源的读取组标识，供同批核对 |
| 10 | `run_id` | `BIGINT` | 是 | `NULL` | 对应运行主键，未归轮的读数可以为空 |
| 11 | `total_source` | `VARCHAR(16)` | 否 | — | 合力来源。SENSOR_TOTAL 表示传感器合力，SERVO_TOTAL 表示电机口径 |
| 12 | `sampled_at` | `DATETIME(3)` | 否 | — | 合力所依据的采样时刻，UTC |
| 13 | `direction` | `VARCHAR(16)` | 否 | — | 采样时判定的运动方向 |
| 14 | `segment_id` | `VARCHAR(64)` | 是 | `NULL` | 连续动作段标识，可用于区分同一高度的不同经过 |
| 15 | `height_m` | `DECIMAL(12,2)` | 是 | `NULL` | 该动力设备当时的高度，米 |
| 16 | `speed_mpm` | `DECIMAL(12,1)` | 是 | `NULL` | 该设备当时的速度，米/分钟。该表没有独立 speed_basis 字段 |
| 17 | `actual_kg` | `DECIMAL(26,6)` | 是 | `NULL` | 同批完整实测合力，千克。旧数据未经核实或缺测时可为空 |
| 18 | `display_kg` | `DECIMAL(26,6)` | 是 | `NULL` | 按展示规则保存的合力，千克，需结合质量解释 |
| 19 | `quality` | `VARCHAR(16)` | 否 | — | 合力质量。GOOD 完整有效，PARTIAL 部分可用，MISSING 缺测 |
| 20 | `device_name` | `VARCHAR(100)` | 否 | — | 保存合力时对应的设备名称 |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 业务关联 | 按系统主键限定范围 |
| `device_id` | [power_device](power_device.md) · `id` | 业务关联 | 按动力设备主键关联 |
| `source_id` | [data_source](data_source.md) · `id` | 业务关联 | 来源主键，与来源编码分开 |
| `config_version_id` | [system_config_version](system_config_version.md) · `id` | 业务关联 | 配置记录主键，与业务版本序号不同 |
| `run_id` | [run_record](run_record.md) · `id` | 业务关联 | 按同一轮关联，另核对系统范围 |

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_device_force_frame` | 唯一 | `system_id, device_id, source_id, source_session, sample_seq, total_source` |
| `ix_device_force_run` | 普通 | `run_id, sampled_at, id` |
| `ix_device_force_time` | 普通 | `system_id, sampled_at, id` |
| `ix_total_management` | 普通 | `system_id, sampled_at, source_id, device_id, run_id, total_source, quality, source_session, sample_seq` |

全备记录的 CHECK 约束名称有 `ck_device_force_actual`、`ck_device_force_source`、`ck_device_force_value`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
