# 单轮曲线代表点 · `run_force_representative`

[返回数据库目录](../README.md) · [模块 3 实时采集与运行归档](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

按轮次、设备、部件、代表高度记录选中的曲线点，并保留来源明细引用。

**主键**　`run_id, device_id, component_id, representative_height_m`　　**字段**　9 个　　**索引**　2 个　　**12 月 18 日盘点**　117,207 行

## 在系统里的用途

**后端业务**　上行归档和后续结算保存选点，末段出现更合适的点时会复核替换关系。读取指定通道时可直接使用显示值、速度和时间。

**前端页面**　单轮“查看详情”默认通道及按需切换的钢绳或电机曲线，动力趋势的相应查询。

**核对要点**　representative_height_m 是目标档位，actual_height_m 是可确认的实测高度。按 source_sample_id 回查实际来源。整轮的总行数不能当成单通道点数。

对应代码见 [RunDataStore](../../../../../src/main/java/com/company/project/repository/cleaning/RunDataStore.java#L31)、[ForceDataQueries](../../../../../src/main/java/com/company/project/repository/cleaning/ForceDataQueries.java#L34)、[EvidenceCommitCheck](../../../../../src/main/java/com/company/project/repository/cleaning/EvidenceCommitCheck.java#L180)。

后端分册见[自动运行与归轮选点](../../后端22版/07_自动运行与归轮选点.md)、[历史列表与运行详情](../../后端22版/09_历史列表与运行详情.md)。前端分册见[单轮详情与曲线切换](../../前端13版/10_单轮详情与曲线切换.md)、[动力详情与拉力趋势](../../前端13版/07_动力详情与拉力趋势.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `run_id` **PK** | `BIGINT` | 否 | — | 轮次主键，外键指向 run_record.id |
| 2 | `device_id` **PK** | `BIGINT` | 否 | — | 该代表点所属的动力设备主键 |
| 3 | `component_id` **PK** | `BIGINT` | 否 | — | 来源传感器或电机等部件主键 |
| 4 | `representative_height_m` **PK** | `DECIMAL(12,6)` | 否 | — | 曲线档位目标高，米，参与复合主键 |
| 5 | `source_sample_id` | `BIGINT` | 否 | — | 对应部件明细主键，外键指向 component_sample.id |
| 6 | `actual_height_m` | `DECIMAL(12,6)` | 是 | `NULL` | 可确认的实际高度，米。参考点或引用高度可能没有可核实的实测值 |
| 7 | `display_kg` | `DECIMAL(20,6)` | 否 | — | 选点时冻结的显示拉力，千克 |
| 8 | `speed_mpm` | `DECIMAL(12,6)` | 是 | `NULL` | 代表点对应的速度，米/分钟。来源须追溯原明细 |
| 9 | `sampled_at` | `DATETIME(3)` | 否 | — | 代表点对应的采样时刻，UTC |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `run_id` | [run_record](run_record.md) · `id` | 数据库外键 | 按同一轮关联，另核对系统范围 |
| `device_id` | [power_device](power_device.md) · `id` | 业务关联 | 按动力设备主键关联 |
| `component_id` | [device_component](device_component.md) · `id` | 业务关联 | 按部件主键关联并核对动力设备归属 |
| `source_sample_id` | [component_sample](component_sample.md) · `id` | 数据库外键 | 回到原始部件明细 |

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `run_id, device_id, component_id, representative_height_m` |
| `uk_force_representative_sample` | 唯一 | `source_sample_id` |

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
