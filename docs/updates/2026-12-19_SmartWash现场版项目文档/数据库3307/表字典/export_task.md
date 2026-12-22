# 导出任务 · `export_task`

[返回数据库目录](../README.md) · [模块 7 导出、旧数据与预留功能](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

每行对应一个属于申请人和系统的导出任务，保存请求指纹、状态与文件信息。

**主键**　`id`　　**字段**　14 个　　**索引**　5 个　　**12 月 18 日盘点**　64 行

## 在系统里的用途

**后端业务**　接收导出请求并核对重复提交，后台领单生成文件，下载时再核对权限、任务与文件标识。

**前端页面**　系统历史范围导出、单轮 Excel、数据管理筛选导出与任务进度。

**核对要点**　任务创建成功表示请求已受理。文件通常由后端文件存储持有，runtime_snapshot 包含清单等元数据。浏览器取消等待不能证明任务停止。

对应代码见 [ExportDataStore](../../../../../src/main/java/com/company/project/repository/cleaning/ExportDataStore.java#L31)、[ExportJobs](../../../../../src/main/java/com/company/project/service/statistics/ExportJobs.java)。

后端分册见[导出任务与文件下载](../../后端22版/11_导出任务与文件下载.md)、[后台任务与线程](../../后端22版/20_后台任务与线程.md)。前端分册见[导出任务与下载](../../前端13版/12_导出任务与下载.md)、[拉力明细与设备合力](../../前端13版/15_拉力明细与设备合力.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 导出任务主键 |
| 2 | `task_code` | `VARCHAR(64)` | 否 | — | 任务公开编号 |
| 3 | `request_id` | `VARCHAR(128)` | 否 | — | 同账号同系统幂等请求号 |
| 4 | `request_hash` | `CHAR(64)` | 否 | — | 导出条件指纹 |
| 5 | `creator_user_id` | `BIGINT` | 否 | — | 逻辑关联 user_account.id |
| 6 | `system_id` | `BIGINT` | 否 | — | 业务所属系统，逻辑关联 site_system.id |
| 7 | `export_type` | `VARCHAR(32)` | 否 | — | 按页面区分的导出模板类型 |
| 8 | `status` | `VARCHAR(24)` | 否 | — | 任务状态。QUEUED 排队，RUNNING 处理，SUCCEEDED 成功，FAILED 失败，CANCELLED 取消 |
| 9 | `phase` | `VARCHAR(32)` | 否 | — | 任务当前阶段 |
| 10 | `store_id` | `VARCHAR(128)` | 是 | `NULL` | 文件存储实例 |
| 11 | `runtime_snapshot` | `JSON` | 否 | — | 条件、版本、进度及文件清单。不含账户密码 |
| 12 | `created_at` | `DATETIME(3)` | 否 | — | 登记时间 UTC |
| 13 | `updated_at` | `DATETIME(3)` | 否 | — | 更新时间 UTC |
| 14 | `deleted` | `TINYINT` | 否 | `'0'` | 逻辑删除标志。0 为未删除，1 为已删除 |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `creator_user_id` | [user_account](user_account.md) · `id` | 业务关联 | 按账号身份核对，页面通常显示名称 |
| `system_id` | [site_system](site_system.md) · `id` | 业务关联 | 按系统主键限定范围 |

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_export_code` | 唯一 | `task_code` |
| `uk_export_request` | 唯一 | `system_id, creator_user_id, request_id` |
| `ix_export_owner` | 普通 | `creator_user_id, deleted, created_at, id` |
| `ix_export_queue` | 普通 | `status, created_at, id` |

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
