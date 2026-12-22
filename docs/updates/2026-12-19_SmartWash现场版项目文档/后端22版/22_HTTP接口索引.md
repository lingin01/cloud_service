# 22　HTTP 接口索引

[返回目录](README.md) · SmartWash 后端 22 版 · 2026-12-19

按 22 版主源码的 Spring 控制器注解整理。共 **21 个控制器、117 个处理方法**，展开全部别名后有 **268 组 HTTP 方法与路径组合**。这些数字包含联调和停用入口，不能理解为现场有 268 项可用功能。

## 怎样查找

- 先按业务选下面的小节。写“追加路径”时，将其中一个前缀与表内路径直接相连。“仅前缀”表示没有额外路径。“完整路径”可以直接查找。花括号代表路径变量。
- 例如查历史详情，指挥中心前缀 `/api/command-center` 加 `/history/detail` 得到 `GET /api/command-center/history/detail`。轮次编码、设备和通道等查询参数见 [历史列表与运行详情](09_历史列表与运行详情.md)。点击右侧方法名可直接查看参数、校验、返回类型及调用目标。
- 表中列出路径映射。实际权限先看 [SecurityConfig](../../../../src/main/java/com/company/project/config/SecurityConfig.java)，再看方法本身和 [PageAccess](../../../../src/main/java/com/company/project/presentation/web/PageAccess.java) 的系统范围、角色或操作校验。角色前缀无法替代登录和授权。见 [账号登录与权限](12_账号登录与权限.md)。

## 现场使用边界

| 特殊情况 | 服务端行为 |
|---|---|
| 联调状态 | [FieldLabStatusController](../../../../src/main/java/com/company/project/controller/FieldLabStatusController.java) 仅在 `cleaning.lab.enabled=true` 时装载。生产环境排除该控制器后为 116 个处理方法、266 组映射，仍包含停用入口 |
| 旧现场行为日志、行为事件 | 4 个方法、5 条直接路径。通过必要校验后由 [SuperBehaviorLogQueryService](../../../../src/main/java/com/company/project/presentation/web/SuperBehaviorLogQueryService.java) 抛出 `410 BEHAVIOR_HISTORY_RETIRED` |
| 旧事件通用入口 | [兼容列表](../../../../src/main/java/com/company/project/controller/AlarmEventController.java#L97) 中 `NON_ALARM` 分支和兼容详情中的行为查询分支会走停用逻辑。正常告警查询仍有独立处理 |
| 事件流、文件下载、页面活动 | 分别可能返回 SSE、文件内容和空响应。对接时以相应方法的响应类型与状态码为准 |

本索引通过本地源码静态核对生成，不包含反向代理转发规则、框架内部路由或运行时探测结果。

## 01　账号认证 · AuthController

对应分册为[账号登录与权限](12_账号登录与权限.md)。

前缀可取 `/api/auth`。

| 功能 | 方法 | 追加路径 | 源码入口 |
|---|---|---|---|
| 登录 | POST | `/login` | [login](../../../../src/main/java/com/company/project/controller/AuthController.java#L28) |
| 刷新令牌 | POST | `/refresh` | [refresh](../../../../src/main/java/com/company/project/controller/AuthController.java#L40) |
| 当前账号信息 | GET | `/user-info` | [userInfo](../../../../src/main/java/com/company/project/controller/AuthController.java#L52) |
| 登出 | POST | `/logout` | [logout](../../../../src/main/java/com/company/project/controller/AuthController.java#L64) |

## 02　账号查询 · ReadOnlyUserController

对应分册为[账号登录与权限](12_账号登录与权限.md)。

| 功能 | 方法 | 完整路径 | 源码入口 |
|---|---|---|---|
| 普通用户视角 | GET | `/api/normal/users` | [normalUsers](../../../../src/main/java/com/company/project/controller/ReadOnlyUserController.java#L31) |
| 高级用户视角 | GET | `/api/advanced/users` | [advancedUsers](../../../../src/main/java/com/company/project/controller/ReadOnlyUserController.java#L36) |
| 超级管理员视角 | GET | `/api/super/users` | [superUsers](../../../../src/main/java/com/company/project/controller/ReadOnlyUserController.java#L41) |
| 通用用户查询 | GET | `/api/users` | [users](../../../../src/main/java/com/company/project/controller/ReadOnlyUserController.java#L47) |

## 03　账号维护 · UserController

对应分册为[账号登录与权限](12_账号登录与权限.md)。

前缀可取 `/api/super/accounts`、`/api/admin/user`。

| 功能 | 方法 | 追加路径 | 源码入口 |
|---|---|---|---|
| 分页查账号 | GET | `/page` | [page](../../../../src/main/java/com/company/project/controller/UserController.java#L37) |
| 按编号查账号 | GET | `/{id}` | [getById](../../../../src/main/java/com/company/project/controller/UserController.java#L63) |
| 新建账号 | POST | 仅前缀 | [save](../../../../src/main/java/com/company/project/controller/UserController.java#L75) |
| 修改账号 | PUT | `/{id}` | [update](../../../../src/main/java/com/company/project/controller/UserController.java#L89) |
| 删除账号 | DELETE | `/{id}` | [delete](../../../../src/main/java/com/company/project/controller/UserController.java#L102) |
| 更新账号密码 | PUT | `/{id}/password` | [updatePassword](../../../../src/main/java/com/company/project/controller/UserController.java#L116) |

## 04　指挥中心 · CommandCenterController

对应分册为[首页与实时推送](16_首页与实时推送.md)、[历史列表与运行详情](09_历史列表与运行详情.md)、[设备指令与回执](13_设备指令与回执.md)、[运行参数与设置](14_运行参数与设置.md)、[周期统计与工时](10_周期统计与工时.md)。

前缀可取 `/api/normal`、`/api/advanced`、`/api/super`、`/api/command-center`。

| 功能 | 方法 | 追加路径 | 源码入口 |
|---|---|---|---|
| 首页快照 | GET | `/home` | [home](../../../../src/main/java/com/company/project/controller/CommandCenterController.java#L44) |
| 首页推送 | GET | `/home/stream` | [homeStream](../../../../src/main/java/com/company/project/controller/CommandCenterController.java#L60) |
| 急停受理 | POST | `/emergency-stop` | [emergencyStop](../../../../src/main/java/com/company/project/controller/CommandCenterController.java#L73) |
| 按指令码查状态 | GET | `/commands/{commandCode}` | [command](../../../../src/main/java/com/company/project/controller/CommandCenterController.java#L88) |
| 按请求号查状态 | GET | `/commands/by-request/{requestId}` | [commandByRequest](../../../../src/main/java/com/company/project/controller/CommandCenterController.java#L95) |
| 动力设备详情 | GET | `/winch/detail` | [winchDetail](../../../../src/main/java/com/company/project/controller/CommandCenterController.java#L115) |
| 拉力趋势 | GET | `/winch/tension/trend` | [winchTrend](../../../../src/main/java/com/company/project/controller/CommandCenterController.java#L128) |
| 均值对照 | GET | `/winch/tension/average-comparison` | [winchAverages](../../../../src/main/java/com/company/project/controller/CommandCenterController.java#L138) |
| 修改拉力阈值 | PUT | `/winch/tension-thresholds` | [updateThresholds](../../../../src/main/java/com/company/project/controller/CommandCenterController.java#L156) |
| 统计档案 | GET | `/archive` | [archive](../../../../src/main/java/com/company/project/controller/CommandCenterController.java#L174) |
| 历史列表 | GET | `/history/list` | [historyList](../../../../src/main/java/com/company/project/controller/CommandCenterController.java#L187) |
| 单轮详情 | GET | `/history/detail` | [historyDetail](../../../../src/main/java/com/company/project/controller/CommandCenterController.java#L200) |
| 指定高度点 | GET | `/history/point` | [historyPoint](../../../../src/main/java/com/company/project/controller/CommandCenterController.java#L213) |
| 参数设置页 | GET | `/parameter-settings` | [parameterSettings](../../../../src/main/java/com/company/project/controller/CommandCenterController.java#L226) |
| 参数解锁 | POST | `/parameter-settings/unlock` | [unlockParameters](../../../../src/main/java/com/company/project/controller/CommandCenterController.java#L234) |
| 更改参数密码 | PUT | `/parameter-settings/password` | [changeParameterPassword](../../../../src/main/java/com/company/project/controller/CommandCenterController.java#L242) |
| 更新参数 | PUT | `/parameter-settings` | [updateParameters](../../../../src/main/java/com/company/project/controller/CommandCenterController.java#L258) |

## 05　单设备接口 · CleaningController

对应分册为[PLC采集与实时数据](06_PLC采集与实时数据.md)、[设备指令与回执](13_设备指令与回执.md)、[运行参数与设置](14_运行参数与设置.md)、[首页与实时推送](16_首页与实时推送.md)。

前缀可取 `/api/cleaning/devices/{deviceId}`。

| 功能 | 方法 | 追加路径 | 源码入口 |
|---|---|---|---|
| 急停受理 | POST | `/emergency-stop` | [emergencyStop](../../../../src/main/java/com/company/project/controller/CleaningController.java#L29) |
| 写设备设置 | PUT | `/settings` | [updateSettings](../../../../src/main/java/com/company/project/controller/CleaningController.java#L43) |
| 实时快照 | GET | `/realtime` | [realtime](../../../../src/main/java/com/company/project/controller/CleaningController.java#L58) |
| 读取设备设置 | GET | `/settings` | [settings](../../../../src/main/java/com/company/project/controller/CleaningController.java#L69) |
| 按请求号查指令 | GET | `/commands/{requestId}` | [operation](../../../../src/main/java/com/company/project/controller/CleaningController.java#L83) |
| 设备统计 | GET | `/statistics` | [statistics](../../../../src/main/java/com/company/project/controller/CleaningController.java#L95) |
| 设备推送 | GET | `/realtime/stream` | [stream](../../../../src/main/java/com/company/project/controller/CleaningController.java#L106) |

## 06　系统档案 · SystemArchiveController

对应分册为[设备档案与采集配置](05_设备档案与采集配置.md)。

前缀可取 `/api/advanced/systems`、`/api/super/systems`、`/api/admin/systems`。

| 功能 | 方法 | 追加路径 | 源码入口 |
|---|---|---|---|
| 档案列表 | GET | 仅前缀 | [list](../../../../src/main/java/com/company/project/controller/SystemArchiveController.java#L30) |
| 修改系统档案 | PUT | `/{systemId}` | [update](../../../../src/main/java/com/company/project/controller/SystemArchiveController.java#L35) |

## 07　设备与点表管理 · DeviceManagementController

对应分册为[设备档案与采集配置](05_设备档案与采集配置.md)。

前缀可取 `/api/super/management`、`/api/advanced/management`。

| 功能 | 方法 | 追加路径 | 源码入口 |
|---|---|---|---|
| 系统列表 | GET | `/systems` | [systems](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L47) |
| 新增系统 | POST | `/systems` | [addSystem](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L52) |
| 保存系统 | PUT | `/systems/{system}` | [saveSystem](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L58) |
| 删除系统 | DELETE | `/systems/{system}` | [deleteSystem](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L65) |
| 动力设备列表 | GET | `/systems/{system}/devices` | [devices](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L72) |
| 新增设备 | POST | `/systems/{system}/devices` | [addDevice](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L78) |
| 保存设备 | PUT | `/systems/{system}/devices/{device}` | [saveDevice](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L84) |
| 删除设备 | DELETE | `/systems/{system}/devices/{device}` | [deleteDevice](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L92) |
| 部件列表 | GET | `/systems/{system}/devices/{device}/components` | [components](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L99) |
| 新增部件 | POST | `/systems/{system}/devices/{device}/components` | [addComponent](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L105) |
| 保存部件 | PUT | `/systems/{system}/devices/{device}/components/{part}` | [saveComponent](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L112) |
| 删除部件 | DELETE | `/systems/{system}/devices/{device}/components/{part}` | [deleteComponent](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L120) |
| 来源列表 | GET | `/systems/{system}/sources` | [sources](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L128) |
| 新增来源 | POST | `/systems/{system}/sources` | [addSource](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L134) |
| 保存来源 | PUT | `/systems/{system}/sources/{source}` | [saveSource](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L140) |
| 删除来源 | DELETE | `/systems/{system}/sources/{source}` | [deleteSource](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L148) |
| 生效配置及版本 | GET | `/systems/{system}/sources/{source}/configuration` | [configuration](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L155) |
| 通信维护状态 | GET | `/systems/{system}/sources/{source}/communication-maintenance` | [communicationMaintenance](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L169) |
| 申请通信维护变更 | PUT | `/systems/{system}/sources/{source}/communication-maintenance` | [requestCommunicationMaintenance](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L177) |
| 旧点表预览 | GET | `/systems/{system}/sources/{source}/legacy-configuration` | [legacyConfiguration](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L192) |
| 查询点表草稿 | GET | `/systems/{system}/sources/{source}/configuration-draft` | [draft](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L217) |
| 保存点表草稿 | PUT | `/systems/{system}/sources/{source}/configuration-draft` | [saveDraft](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L224) |
| 发布配置 | PUT | `/systems/{system}/sources/{source}/configuration` | [publish](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L232) |
| 发布运行参数映射 | PUT | `/systems/{system}/sources/{source}/run-parameter-mapping` | [publishRunParameterMapping](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L241) |
| 初始化参数默认值 | PUT | `/systems/{system}/sources/{source}/run-parameter-defaults` | [initializeParameterDefault](../../../../src/main/java/com/company/project/controller/DeviceManagementController.java#L252) |

## 08　点位目录 · PlcPointCatalogController

对应分册为[设备档案与采集配置](05_设备档案与采集配置.md)、[PLC采集与实时数据](06_PLC采集与实时数据.md)。

| 功能 | 方法 | 完整路径 | 源码入口 |
|---|---|---|---|
| 查询已发布点位 | GET | `/api/super/systems/{systemId}/sources/{sourceId}/point-catalog` | [points](../../../../src/main/java/com/company/project/controller/PlcPointCatalogController.java#L30) |

## 09　采集策略 · PlcCollectionPolicyController

对应分册为[设备档案与采集配置](05_设备档案与采集配置.md)、[PLC采集与实时数据](06_PLC采集与实时数据.md)。

前缀可取 `/api/advanced`、`/api/super`、`/api/admin`。

| 功能 | 方法 | 追加路径 | 源码入口 |
|---|---|---|---|
| 查询策略 | GET | `/systems/{systemId}/sources/{sourceId}/collection-policy` | [get](../../../../src/main/java/com/company/project/controller/PlcCollectionPolicyController.java#L37) |
| 更新策略 | PUT | `/systems/{systemId}/sources/{sourceId}/collection-policy` | [put](../../../../src/main/java/com/company/project/controller/PlcCollectionPolicyController.java#L46) |
| 来源选项 | GET | `/collection-policy/sources` | [sources](../../../../src/main/java/com/company/project/controller/PlcCollectionPolicyController.java#L72) |

## 10　运行处理规则 · RuntimeProcessingSettingsController

对应分册为[运行参数与设置](14_运行参数与设置.md)。

前缀可取 `/api/super/systems/{systemCode}/processing-settings`。

| 功能 | 方法 | 追加路径 | 源码入口 |
|---|---|---|---|
| 读取处理设置 | GET | 仅前缀 | [get](../../../../src/main/java/com/company/project/controller/RuntimeProcessingSettingsController.java#L27) |
| 更新处理设置 | PUT | 仅前缀 | [put](../../../../src/main/java/com/company/project/controller/RuntimeProcessingSettingsController.java#L32) |

## 11　拉力范围设置 · ForceSettingsController

对应分册为[运行参数与设置](14_运行参数与设置.md)。

前缀可取 `/api/normal/parameter-settings/force-limits`、`/api/advanced/parameter-settings/force-limits`、`/api/super/parameter-settings/force-limits`、`/api/command-center/parameter-settings/force-limits`。

| 功能 | 方法 | 追加路径 | 源码入口 |
|---|---|---|---|
| 查询范围 | GET | 仅前缀 | [read](../../../../src/main/java/com/company/project/controller/ForceSettingsController.java#L43) |
| 修改范围 | PUT | 仅前缀 | [update](../../../../src/main/java/com/company/project/controller/ForceSettingsController.java#L62) |

## 12　行程草稿 · TravelDraftController

对应分册为[运行参数与设置](14_运行参数与设置.md)。

前缀可取 `/api/normal/parameter-settings/travel-draft`、`/api/advanced/parameter-settings/travel-draft`、`/api/super/parameter-settings/travel-draft`、`/api/command-center/parameter-settings/travel-draft`。

| 功能 | 方法 | 追加路径 | 源码入口 |
|---|---|---|---|
| 读取草稿 | GET | 仅前缀 | [read](../../../../src/main/java/com/company/project/controller/TravelDraftController.java#L32) |
| 保存草稿 | PUT | 仅前缀 | [save](../../../../src/main/java/com/company/project/controller/TravelDraftController.java#L40) |

## 13　告警规则 · AlarmRuleController

对应分册为[告警规则与事件](15_告警规则与事件.md)。

前缀可取 `/api/super/systems/{systemCode}/alarm-rules`。

| 功能 | 方法 | 追加路径 | 源码入口 |
|---|---|---|---|
| 读取规则 | GET | 仅前缀 | [list](../../../../src/main/java/com/company/project/controller/AlarmRuleController.java#L24) |
| 发布规则 | PUT | 仅前缀 | [publish](../../../../src/main/java/com/company/project/controller/AlarmRuleController.java#L30) |
| 保存规则草稿 | PUT | `/draft` | [saveDraft](../../../../src/main/java/com/company/project/controller/AlarmRuleController.java#L37) |

## 14　告警与事件 · AlarmEventController

对应分册为[告警规则与事件](15_告警规则与事件.md)。

| 功能 | 方法 | 完整路径 | 源码入口 |
|---|---|---|---|
| 最新告警 | GET | `/api/normal/alarms/latest`<br>`/api/advanced/alarms/latest`<br>`/api/super/alarms/latest`<br>`/api/command-center/alarms/latest` | [latest](../../../../src/main/java/com/company/project/controller/AlarmEventController.java#L35) |
| 告警变化 | GET | `/api/normal/alarms/changes`<br>`/api/advanced/alarms/changes`<br>`/api/super/alarms/changes`<br>`/api/command-center/alarms/changes` | [changes](../../../../src/main/java/com/company/project/controller/AlarmEventController.java#L40) |
| 历史告警 | GET | `/api/normal/alarms/history`<br>`/api/advanced/alarms/history`<br>`/api/super/alarms/history`<br>`/api/command-center/alarms/history` | [history](../../../../src/main/java/com/company/project/controller/AlarmEventController.java#L53) |
| 事件历史 | GET | `/api/normal/events/history`<br>`/api/advanced/events/history`<br>`/api/super/events/history` | [events](../../../../src/main/java/com/company/project/controller/AlarmEventController.java#L66) |
| 事件详情 | GET | `/api/normal/events/{eventCode}`<br>`/api/advanced/events/{eventCode}`<br>`/api/super/events/{eventCode}` | [event](../../../../src/main/java/com/company/project/controller/AlarmEventController.java#L80) |
| 旧行为事件列表（停用） | GET | `/api/super/behavior-events` | [behaviorEvents](../../../../src/main/java/com/company/project/controller/AlarmEventController.java#L85) |
| 旧行为事件详情（停用） | GET | `/api/super/behavior-events/{eventCode}` | [behaviorEvent](../../../../src/main/java/com/company/project/controller/AlarmEventController.java#L90) |
| 兼容事件列表（分支停用） | GET | `/api/command-center/events/history` | [legacyEvents](../../../../src/main/java/com/company/project/controller/AlarmEventController.java#L96) |
| 兼容事件详情（分支停用） | GET | `/api/command-center/events/{eventCode}` | [legacyEvent](../../../../src/main/java/com/company/project/controller/AlarmEventController.java#L102) |

## 15　拉力与合力 · ForceDataController

对应分册为[拉力数据管理](17_拉力数据管理.md)。

| 功能 | 方法 | 完整路径 | 源码入口 |
|---|---|---|---|
| 设备选项 | GET | `/api/normal/devices`<br>`/api/advanced/devices`<br>`/api/super/devices` | [devices](../../../../src/main/java/com/company/project/controller/ForceDataController.java#L36) |
| 数据管理选项 | GET | `/api/command-center/data-management/devices` | [managementOptions](../../../../src/main/java/com/company/project/controller/ForceDataController.java#L41) |
| 部件拉力列表 | GET | `/api/command-center/data-management/force-readings` | [forceReadings](../../../../src/main/java/com/company/project/controller/ForceDataController.java#L46) |
| 部件可选日期 | GET | `/api/command-center/data-management/force-readings/dates` | [forceReadingDates](../../../../src/main/java/com/company/project/controller/ForceDataController.java#L51) |
| 合力可选日期 | GET | `/api/command-center/data-management/device-force-totals/dates` | [deviceForceTotalDates](../../../../src/main/java/com/company/project/controller/ForceDataController.java#L56) |
| 部件筛选项 | GET | `/api/command-center/data-management/force-readings/filter-options` | [forceReadingFilterOptions](../../../../src/main/java/com/company/project/controller/ForceDataController.java#L61) |
| 合力筛选项 | GET | `/api/command-center/data-management/device-force-totals/filter-options` | [deviceForceTotalFilterOptions](../../../../src/main/java/com/company/project/controller/ForceDataController.java#L66) |
| 设备合力列表 | GET | `/api/command-center/data-management/device-force-totals` | [deviceForceTotals](../../../../src/main/java/com/company/project/controller/ForceDataController.java#L71) |
| 拉力分页 | GET | `/api/normal/forces`<br>`/api/advanced/forces`<br>`/api/super/forces`<br>`/api/command-center/data-management/forces` | [forces](../../../../src/main/java/com/company/project/controller/ForceDataController.java#L76) |
| 拉力单条 | GET | `/api/normal/forces/{id}`<br>`/api/advanced/forces/{id}`<br>`/api/super/forces/{id}`<br>`/api/command-center/data-management/forces/{id}` | [force](../../../../src/main/java/com/company/project/controller/ForceDataController.java#L82) |
| 拉力序列 | GET | `/api/normal/force-series`<br>`/api/advanced/force-series`<br>`/api/super/force-series`<br>`/api/command-center/data-management/force-series` | [forceSeries](../../../../src/main/java/com/company/project/controller/ForceDataController.java#L88) |
| 合力分页 | GET | `/api/normal/totals`<br>`/api/advanced/totals`<br>`/api/super/totals`<br>`/api/command-center/data-management/totals` | [totals](../../../../src/main/java/com/company/project/controller/ForceDataController.java#L94) |
| 合力序列 | GET | `/api/normal/total-series`<br>`/api/advanced/total-series`<br>`/api/super/total-series`<br>`/api/command-center/data-management/total-series` | [totalSeries](../../../../src/main/java/com/company/project/controller/ForceDataController.java#L100) |
| 旧行为日志列表（停用） | GET | `/api/super/behavior-logs`<br>`/api/command-center/data-management/behavior-logs` | [behavior](../../../../src/main/java/com/company/project/controller/ForceDataController.java#L106) |
| 拉力诊断 | GET | `/api/super/force-diagnostics` | [forceDiagnostics](../../../../src/main/java/com/company/project/controller/ForceDataController.java#L111) |

## 16　业务导出 · DataExportController

对应分册为[导出任务与文件下载](11_导出任务与文件下载.md)。

前缀可取 `/api/normal/exports`、`/api/advanced/exports`、`/api/super/exports`、`/api/command-center/exports`。

| 功能 | 方法 | 追加路径 | 源码入口 |
|---|---|---|---|
| 单轮导出 | POST | `/single-run` | [singleRun](../../../../src/main/java/com/company/project/controller/DataExportController.java#L21) |
| 新建导出任务 | POST | 仅前缀 | [create](../../../../src/main/java/com/company/project/controller/DataExportController.java#L38) |
| 任务列表 | GET | 仅前缀 | [list](../../../../src/main/java/com/company/project/controller/DataExportController.java#L51) |
| 单个任务 | GET | `/{taskCode}` | [task](../../../../src/main/java/com/company/project/controller/DataExportController.java#L65) |
| 文件下载 | GET | `/{taskCode}/files/{fileCode}` | [download](../../../../src/main/java/com/company/project/controller/DataExportController.java#L81) |

## 17　诊断导出 · SuperDiagnosticExportController

对应分册为[导出任务与文件下载](11_导出任务与文件下载.md)、[日志与现场诊断](18_日志与现场诊断.md)。

前缀可取 `/api/super/diagnostic-exports`。

| 功能 | 方法 | 追加路径 | 源码入口 |
|---|---|---|---|
| 新建诊断导出 | POST | 仅前缀 | [create](../../../../src/main/java/com/company/project/controller/SuperDiagnosticExportController.java#L25) |
| 诊断任务列表 | GET | 仅前缀 | [list](../../../../src/main/java/com/company/project/controller/SuperDiagnosticExportController.java#L31) |
| 查询诊断任务 | GET | `/{taskCode}` | [task](../../../../src/main/java/com/company/project/controller/SuperDiagnosticExportController.java#L36) |
| 下载诊断文件 | GET | `/{taskCode}/files/{fileCode}` | [download](../../../../src/main/java/com/company/project/controller/SuperDiagnosticExportController.java#L42) |

## 18　逐轮诊断文件 · RoundDiagnosticCsvController

对应分册为[日志与现场诊断](18_日志与现场诊断.md)。

前缀可取 `/api/super/systems/{systemCode}/round-diagnostic-csv`。

| 功能 | 方法 | 追加路径 | 源码入口 |
|---|---|---|---|
| 查询开关及状态 | GET | 仅前缀 | [get](../../../../src/main/java/com/company/project/controller/RoundDiagnosticCsvController.java#L32) |
| 设置记录开关 | PUT | 仅前缀 | [set](../../../../src/main/java/com/company/project/controller/RoundDiagnosticCsvController.java#L36) |

## 19　现场点位诊断 · PlcDiagnosticController

对应分册为[PLC采集与实时数据](06_PLC采集与实时数据.md)、[日志与现场诊断](18_日志与现场诊断.md)。

| 功能 | 方法 | 完整路径 | 源码入口 |
|---|---|---|---|
| 查询实时点位 | GET | `/api/super/field-points/realtime` | [realtime](../../../../src/main/java/com/company/project/controller/PlcDiagnosticController.java#L24) |
| 旧行为日志详情（停用） | GET | `/api/super/behavior-logs/{id}` | [detail](../../../../src/main/java/com/company/project/controller/PlcDiagnosticController.java#L35) |

## 20　页面活动 · PageActivityController

对应分册为[日志与现场诊断](18_日志与现场诊断.md)。

| 功能 | 方法 | 完整路径 | 源码入口 |
|---|---|---|---|
| 收集页面活动 | POST | `/api/page-activity` | [collect](../../../../src/main/java/com/company/project/controller/PageActivityController.java#L57) |

## 21　现场模拟联调 · FieldLabStatusController

对应分册为[启动与运行配置](04_启动与运行配置.md)。

| 功能 | 方法 | 完整路径 | 源码入口 |
|---|---|---|---|
| 联调环境状态（仅联调） | GET | `/api/super/field-lab/status`<br>`/api/command-center/field-lab/status` | [status](../../../../src/main/java/com/company/project/controller/FieldLabStatusController.java#L23) |
