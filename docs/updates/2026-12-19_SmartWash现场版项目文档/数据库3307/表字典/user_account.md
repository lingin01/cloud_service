# 用户账号 · `user_account`

[返回数据库目录](../README.md) · [模块 1 账号、系统与设备档案](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

每行对应一个稳定的账号身份，保存登录名、显示名、角色和可用状态。

**主键**　`id`　　**字段**　11 个　　**索引**　4 个　　**12 月 18 日盘点**　25 行

## 在系统里的用途

**后端业务**　登录时校验账号，读取角色并按登录结果记录最近登录时间。只读账号目录按角色选查询服务。

**前端页面**　登录、当前用户资料、用户管理列表。接口 GET /api/users 按身份裁剪结果。

**核对要点**　页面的姓名取 display_name 对应的昵称，序号由页码计算。删除标记不会释放唯一登录名。角色还要与可访问系统共同判断，账号表里没有每个页面的完整权限清单。

对应代码见 [User](../../../../../src/main/java/com/company/project/domain/User.java#L10)、[UserMapper](../../../../../src/main/java/com/company/project/repository/UserMapper.java#L18)、[AccountDirectoryQuery](../../../../../src/main/java/com/company/project/service/account/AccountDirectoryQuery.java)。

后端分册见[账号登录与权限](../../后端22版/12_账号登录与权限.md)。前端分册见[账号登录与路由权限](../../前端13版/05_账号登录与路由权限.md)、[用户管理与账号查询](../../前端13版/19_用户管理与账号查询.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 用户稳定主键 |
| 2 | `username` | `VARCHAR(64)` | 否 | — | 用户账号，含已删除记录全局唯一 |
| 3 | `display_name` | `VARCHAR(100)` | 否 | — | 用户名称 |
| 4 | `role` | `VARCHAR(16)` | 否 | `'NORMAL'` | 角色为 NORMAL 正常用户、ADVANCED 高级管理员、SUPER 超级管理员 |
| 5 | `password_hash` | `VARCHAR(255)` | 否 | — | 密码哈希。任何列表和审计均不得返回 |
| 6 | `last_login_at` | `DATETIME(3)` | 是 | `NULL` | 最近成功登录时间，UTC。从未登录为空 |
| 7 | `created_at` | `DATETIME(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 创建时间，UTC |
| 8 | `updated_at` | `DATETIME(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 资料、角色或密码修改时间。登录不自动刷新 |
| 9 | `enabled` | `TINYINT` | 否 | `'1'` | 账号是否可登录 |
| 10 | `deleted` | `TINYINT` | 否 | `'0'` | 逻辑删除标志。0 为未删除，1 为已删除 |
| 11 | `profile_json` | `JSON` | 是 | `NULL` | 旧账号电话邮箱头像等非权限资料，可空 |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

**从其他表查回本表**

- [alarm_definition](alarm_definition.md) 的 `updated_by` 对应本表 `id`（业务关联）。
- [alarm_event](alarm_event.md) 的 `handled_by` 对应本表 `id`（业务关联）。
- [export_task](export_task.md) 的 `creator_user_id` 对应本表 `id`（业务关联）。
- [operation_record](operation_record.md) 的 `operator_user_id` 对应本表 `id`（业务关联）。
- [operation_record](operation_record.md) 的 `target_id` 对应本表 `id`（按类型匹配），先核对 `target_type`，仅在类型对应时匹配。
- [run_record](run_record.md) 的 `voided_by` 对应本表 `id`（业务关联）。
- [schedule_plan](schedule_plan.md) 的 `updated_by` 对应本表 `id`（业务关联）。
- [system_config_version](system_config_version.md) 的 `created_by` 对应本表 `id`（业务关联）。
- [system_config_version](system_config_version.md) 的 `published_by` 对应本表 `id`（业务关联）。
- [system_parameter](system_parameter.md) 的 `modified_by` 对应本表 `id`（业务关联）。

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_user_username` | 唯一 | `username` |
| `ix_user_list` | 普通 | `deleted, created_at, id` |
| `ix_user_name` | 普通 | `deleted, display_name, id` |

全备记录的 CHECK 约束名称有 `ck_user_deleted`、`ck_user_enabled`、`ck_user_role`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
