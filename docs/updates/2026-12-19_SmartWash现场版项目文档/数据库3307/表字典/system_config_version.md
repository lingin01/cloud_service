# 配置版本 · `system_config_version`

[返回数据库目录](../README.md) · [模块 2 配置、参数与设备指令](../01_业务模块与数据流.md) · [结构依据](../05_结构依据与索引核对.md)

每行是一份系统配置版本，覆盖来源映射、规则、采集和展示策略等配置内容。

**主键**　`id`　　**字段**　10 个　　**索引**　3 个　　**12 月 18 日盘点**　24 行

## 在系统里的用途

**后端业务**　保存草稿、核对预期版本、发布配置。运行端加载已发布内容，采集和开轮可记录当时采用的配置。

**前端页面**　采集设置、处理设置、参数及拉力显示规则。告警规则的独立页面在 13 版受路由限制。

**核对要点**　id 是这条配置记录的主键，version_no 是系统内版本序号。已发布、运行时已采用、首次点位读取成功分属不同状态。不要仅看最高版本号。

对应代码见 [PlcPublishedConfigurationStore](../../../../../src/main/java/com/company/project/repository/cleaning/PlcPublishedConfigurationStore.java#L82)、[RuntimeProcessingSettingsStore](../../../../../src/main/java/com/company/project/repository/cleaning/RuntimeProcessingSettingsStore.java#L77)、[AlarmRuleStore](../../../../../src/main/java/com/company/project/repository/cleaning/AlarmRuleStore.java#L192)。

后端分册见[设备档案与采集配置](../../后端22版/05_设备档案与采集配置.md)、[运行参数与设置](../../后端22版/14_运行参数与设置.md)、[告警规则与事件](../../后端22版/15_告警规则与事件.md)。前端分册见[运行参数与拉力设置](../../前端13版/13_运行参数与拉力设置.md)、[采集设置与点表发布](../../前端13版/16_采集设置与点表发布.md)、[处理设置与告警规则](../../前端13版/17_处理设置与告警规则.md)。

## 字段字典

| 序号 | 字段 | 类型 | 允许空值 | 默认值或生成方式 | 业务含义 |
|---:|---|---|:---:|---|---|
| 1 | `id` **PK** | `BIGINT` | 否 | 自增 | 配置版本主键 |
| 2 | `system_id` | `BIGINT` | 否 | — | 所属系统，外键关联 site_system.id |
| 3 | `version_no` | `BIGINT` | 否 | — | 系统内递增版本号 |
| 4 | `status` | `VARCHAR(16)` | 否 | `'DRAFT'` | DRAFT 草稿、PUBLISHED 已发布 |
| 5 | `config_json` | `JSON` | 否 | — | 来源、动态部件、绑定、命令、换算、采集、运行及显示策略的有界快照 |
| 6 | `created_by` | `BIGINT` | 否 | — | 创建用户，逻辑关联 user_account.id |
| 7 | `created_at` | `DATETIME(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 创建时间，UTC |
| 8 | `published_by` | `BIGINT` | 是 | `NULL` | 发布用户，逻辑关联 user_account.id |
| 9 | `published_at` | `DATETIME(3)` | 是 | `NULL` | 发布时间，UTC |
| 10 | `change_note` | `VARCHAR(500)` | 是 | `NULL` | 变更说明 |

PK 表示主键列。默认值栏的横线表示全备结构没有显式 DEFAULT。字段顺序、基础类型和可空性以现场快照核对，默认值及生成方式按全备列示。

## 与其他表的关联

| 本表字段 | 对应表与字段 | 关联方式 | 核对条件 |
|---|---|---|---|
| `system_id` | [site_system](site_system.md) · `id` | 数据库外键 | 按系统主键限定范围 |
| `created_by` | [user_account](user_account.md) · `id` | 业务关联 | 按账号身份核对，页面通常显示名称 |
| `published_by` | [user_account](user_account.md) · `id` | 业务关联 | 按账号身份核对，页面通常显示名称 |

**从其他表查回本表**

- [component_sample](component_sample.md) 的 `config_version_id` 对应本表 `id`（业务关联）。
- [device_force_total](device_force_total.md) 的 `config_version_id` 对应本表 `id`（业务关联）。
- [field_behavior_log](field_behavior_log.md) 的 `config_version_id` 对应本表 `id`（业务关联）。
- [operation_record](operation_record.md) 的 `config_version_id` 对应本表 `id`（业务关联）。
- [run_record](run_record.md) 的 `config_version_id` 对应本表 `id`（业务关联）。
- [system_last_state](system_last_state.md) 的 `config_version_id` 对应本表 `id`（业务关联）。

## 索引与约束

| 索引名称 | 类型 | 列顺序 |
|---|---|---|
| `PRIMARY` | 主键 | `id` |
| `uk_config_version` | 唯一 | `system_id, version_no` |
| `ix_config_status` | 普通 | `system_id, status, version_no` |

全备记录的 CHECK 约束名称有 `ck_config_json`、`ck_config_publish`、`ck_config_version`。

跨表查阅可打开[关联关系](../02_表间关联与键值对照.md)、[后端读写](../03_后端业务读写对照.md)、[页面与接口](../04_前端页面与接口对照.md)或[字段反查](../06_字段反查索引.md)。
