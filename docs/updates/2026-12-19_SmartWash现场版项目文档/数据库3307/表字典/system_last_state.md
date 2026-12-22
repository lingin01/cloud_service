# 系统最新状态 · `system_last_state`

[返回数据库目录](../README.md) · [模块 3 实时采集与运行归档](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

每个系统至多一条最近落库的状态快照，供启动恢复和最近测量参考。

**主键**　`system_id`　　**字段**　6 个　　**索引**　2 个　　**12 月 18 日盘点**　1 行

## 在系统里的用途

**后端业务**　持久化周期写入状态及时间，重启时按来源恢复系统上下文及已测高度。

**前端页面**　首页和动力详情可间接受益于恢复值。通常展示来自实时内存与推送。

**核对要点**　last_received_at、last_valid_at 和 updated_at 分别描述收到、有效和保存的时刻。页面推送时间另计。单条快照不能重建整轮曲线。

对应代码见 [JdbcRuntimeHistoryDao](../../../../../src/main/java/com/company/project/repository/cleaning/JdbcRuntimeHistoryDao.java#L301)、[LastMeasuredHeightStore](../../../../../src/main/java/com/company/project/repository/cleaning/LastMeasuredHeightStore.java#L25)。

后端分册见[启动与运行配置](../../后端22版/04_启动与运行配置.md)、[实时入库与故障恢复](../../后端22版/08_实时入库与故障恢复.md)、[首页与实时推送](../../后端22版/16_首页与实时推送.md)。前端分册见[首页实时数据与罐体展示](../../前端13版/06_首页实时数据与罐体展示.md)、[动力详情与拉力趋势](../../前端13版/07_动力详情与拉力趋势.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `system_id` **PK** | `BIGINT` | 否 | — | 系统主键，同时外键关联 site_system.id |
| 2 | `config_version_id` | `BIGINT` | 否 | — | 实际生效配置，逻辑关联 system_config_version.id |
| 3 | `state_json` | `JSON` | 否 | — | 当前来源、设备、部件和参数快照。按角色裁剪后才能返回 |
| 4 | `last_received_at` | `DATETIME(3)` | 否 | — | 最后收到数据时间，UTC |
| 5 | `last_valid_at` | `DATETIME(3)` | 是 | `NULL` | 系统层最后有效观察时间，逐点时间另存 JSON |
| 6 | `updated_at` | `DATETIME(3)` | 否 | — | 覆盖保存时间，UTC |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 数据库外键 | 按系统主键限定范围 |
| `config_version_id` | [system_config_version](system_config_version.md) · `id` | 业务关联 | 配置记录主键，与业务版本序号不同 |

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `system_id` |
| `ix_last_received` | 普通 | `last_received_at, system_id` |

全备记录的 CHECK 约束名称有 `ck_state_json`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
