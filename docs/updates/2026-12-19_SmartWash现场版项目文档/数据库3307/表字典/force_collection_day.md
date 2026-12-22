# 拉力数据可选日期 · `force_collection_day`

[返回数据库目录](../README.md) · [模块 3 实时采集与运行归档](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

每个系统、列表类别和采集日只有一个登记项。

**主键**　`system_id, list_kind, collection_day`　　**字段**　3 个　　**索引**　1 个　　**12 月 18 日盘点**　66 行

## 在系统里的用途

**后端业务**　按正式明细及设备合力的可见性维护有数据日期。管理页读取日历，避免每次打开都扫描全部明细。

**前端页面**　拉力数据管理和总拉力管理的日期选择框。

**核对要点**　部件明细与设备合力分别登记。日期存在只表明相应类别有登记，不能保证指定设备和通道一定有结果。系统历史列表另从运行查询读取可用日期。

对应代码见 [ForceCollectionDayStore](../../../../../src/main/java/com/company/project/repository/cleaning/ForceCollectionDayStore.java#L81)、[ForceManagementData](../../../../../src/main/java/com/company/project/repository/cleaning/ForceManagementData.java#L96)。

后端分册见[拉力数据管理](../../后端22版/17_拉力数据管理.md)。前端分册见[拉力明细与设备合力](../../前端13版/15_拉力明细与设备合力.md)、[系统历史列表与日期筛选](../../前端13版/09_系统历史列表与日期筛选.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `system_id` **PK** | `BIGINT` | 否 | — | 日历所属系统主键 |
| 2 | `list_kind` **PK** | `VARCHAR(24)` | 否 | — | 日历类别。FORCE_READINGS 记录部件明细日，DEVICE_FORCE_TOTALS 记录设备合力日 |
| 3 | `collection_day` **PK** | `DATE` | 否 | — | 按北京时间归属的采集日期 |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 业务关联 | 按系统主键限定范围 |

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `system_id, list_kind, collection_day` |

全备记录的 CHECK 约束名称有 `ck_force_collection_kind`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
