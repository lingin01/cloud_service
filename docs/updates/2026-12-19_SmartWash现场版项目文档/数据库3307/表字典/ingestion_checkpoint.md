# 采集提交检查点 · `ingestion_checkpoint`

[返回数据库目录](../README.md) · [模块 3 实时采集与运行归档](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

一行对应处理器、来源和会话的组合，记录该处理范围已提交的序号。

**主键**　`processor_key, source_id, source_session`　　**字段**　5 个　　**索引**　2 个　　**12 月 18 日盘点**　18,277 行

## 在系统里的用途

**后端业务**　数据库事务锁定进度，检查顺序，完成业务保存后推进序号。用于重放判断和避免重复处理。

**前端页面**　没有直接页面。排查首页有新读数、历史入库暂时落后时用于核验。

**核对要点**　只在相同处理器、来源和会话内比较序号。其他处理器可能仍有待办，目录待写文件和落库结果也须分别检查。

对应代码见 [JdbcRuntimeHistoryDao](../../../../../src/main/java/com/company/project/repository/cleaning/JdbcRuntimeHistoryDao.java#L36)、[DurableHistoryInbox](../../../../../src/main/java/com/company/project/info/buffer/cleaning/DurableHistoryInbox.java)。

后端分册见[PLC采集与实时数据](../../后端22版/06_PLC采集与实时数据.md)、[实时入库与故障恢复](../../后端22版/08_实时入库与故障恢复.md)。前端分册见[首页实时数据与罐体展示](../../前端13版/06_首页实时数据与罐体展示.md)、[页面操作日志与故障排查](../../前端13版/22_页面操作日志与故障排查.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `processor_key` **PK** | `VARCHAR(64)` | 否 | — | 处理器键，如运行留样、告警、控制反馈。相互独立推进 |
| 2 | `source_id` **PK** | `BIGINT` | 否 | — | 采集来源，逻辑关联 data_source.id |
| 3 | `source_session` **PK** | `VARCHAR(64)` | 否 | — | 适配器会话身份，切换协议后新会话 |
| 4 | `last_committed_sequence` | `BIGINT` | 否 | — | 已顺序完成并提交的采集序号 |
| 5 | `updated_at` | `DATETIME(3)` | 否 | — | 进度提交时间，UTC |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `source_id` | [data_source](data_source.md) · `id` | 业务关联 | 来源主键，与来源编码分开 |

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `processor_key, source_id, source_session` |
| `ix_checkpoint_source` | 普通 | `source_id, source_session` |

全备记录的 CHECK 约束名称有 `ck_checkpoint_sequence`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
