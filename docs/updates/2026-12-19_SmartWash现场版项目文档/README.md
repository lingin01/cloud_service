# SmartWash 现场版项目总说明

[首次阅读与跨电脑目录示例](版本与核验摘要.md#怎样打开源码链接)

**现场基准 · 2026 年 12 月 19 日**　[前端 13 版](前端13版/README.md)　·　[后端 22 版](后端22版/README.md)　·　[MySQL 3307](数据库3307/README.md)

SmartWash 把清洗设备的连续读数整理成可追溯的运行记录。值班人员从首页看设备当前状态，按开始日期找到某一轮，再查看拉力、速度和高度，或把多轮数据导出。后端在采集期间持续判断设备所处阶段，并分别处理实时展示、历史入库、统计和文件保留。

| 想从哪里查起 | 首先打开 | 再往下查 |
|---|---|---|
| 从一个页面找到实现 | [页面路由与功能](前端13版/03_页面路由与功能对照.md) | [页面动作、HTTP 请求与控制器](前端13版/23_前后端接口对照.md) → [后端 HTTP 接口索引](后端22版/22_HTTP接口索引.md) |
| 从一条现场读数找到历史 | [后端主要业务流程](后端22版/01_主要业务流程.md) | [识别轮次与选点](后端22版/07_自动运行与归轮选点.md) → [事务提交与故障恢复](后端22版/08_实时入库与故障恢复.md) → [数据库中的数据流](数据库3307/01_业务模块与数据流.md) |
| 从一个表或字段反查页面 | [字段反查索引](数据库3307/06_字段反查索引.md) | [关联键](数据库3307/02_表间关联与键值对照.md) → [后端读写](数据库3307/03_后端业务读写对照.md) → [页面字段与接口](数据库3307/04_前端页面与接口对照.md) |
| 了解项目怎么拆分 | [前端结构](前端13版/02_项目结构与模块职责.md) · [后端结构](后端22版/02_项目结构与模块职责.md) | [数据库七个模块、33 张表及 496 个字段](数据库3307/README.md) |

## 一、一轮清洗怎样出现在页面上

```mermaid
flowchart TB
    PLC["现场 PLC 读数"] --> IN["后端按来源、会话和采样批次接收"]
    IN --> VIEW["实时视图"]
    VIEW --> HOME["首页快照、连续推送和动力状态"]
    IN --> ORDER["按序判断运动阶段并提交"]
    ORDER --> SAMPLE["部件明细与设备合力"]
    ORDER --> RUN["同一轮主记录<br/>上行归档 → 回底结算"]
    RUN --> LIST["系统历史列表"]
    SAMPLE --> POINT["按动力、部件和高度选点"]
    RUN --> POINT
    POINT --> DETAIL["单轮详情"]
    RUN --> SUMMARY["单轮汇总、周期统计与工时"]
    SUMMARY --> TREND["动力详情的趋势与累计工时"]
    LIST --> EXPORT["按所选范围申请导出"]
    DETAIL --> EXPORT
    EXPORT --> FILE["后台生成文件，按任务号下载"]
```

**首页更新、历史可查、整轮完成、统计发布是四个不同的时刻。** 后端持续采集，即使没人打开页面也会处理运行数据。图中箭头表示数据用途和操作顺序。具体事务和外键可分别在 [入库流程](后端22版/08_实时入库与故障恢复.md) 与 [表间关联](数据库3307/02_表间关联与键值对照.md) 中核对。

| 阶段 | 后端处理和 3307 数据 | 用户能看到什么 |
|---|---|---|
| 识别设备 | [`site_system`](数据库3307/表字典/site_system.md) 下挂 [`data_source`](数据库3307/表字典/data_source.md) 和 [`power_device`](数据库3307/表字典/power_device.md)，每台动力下挂 [`device_component`](数据库3307/表字典/device_component.md)。[采集配置](后端22版/05_设备档案与采集配置.md) 决定点位如何映射到读数 | 可访问的系统、动力编号、钢绳和其他传感器 |
| 持续采集 | [PlcDataIngress](后端22版/06_PLC采集与实时数据.md) 接收读数，更新内存视图并交给有序处理。[`system_last_state`](数据库3307/表字典/system_last_state.md) 保存恢复快照，[`ingestion_checkpoint`](数据库3307/表字典/ingestion_checkpoint.md) 记录各处理器提交进度 | 首页可以先于数据库提交显示新高度、速度和拉力 |
| 离底上行 | [RunHistoryTracker](后端22版/07_自动运行与归轮选点.md) 开轮时生成稳定的 `record_key`。[`component_sample`](数据库3307/表字典/component_sample.md) 可先保存未归轮明细，[`device_force_total`](数据库3307/表字典/device_force_total.md) 保存同批设备合力 | 设备已经运动，历史列表此时可能还没有该轮 |
| 上行归档 | 首次保存时通过 [`run_number_reservation`](数据库3307/表字典/run_number_reservation.md) 预留业务编号，[`run_record`](数据库3307/表字典/run_record.md) 取得数值主键。正常上行归档后可见 `RUNNING` 和 `ASCENT_ARCHIVED`。[`run_force_representative`](数据库3307/表字典/run_force_representative.md) 关联各通道选中的采样行 | 满足可见条件的轮次可进入列表并查看曲线，此时设备可能还在顶部等待 |
| 下行回底 | 符合结束条件后，按同一个业务键更新结束时间、结果和证据。[`run_metric_summary`](数据库3307/表字典/run_metric_summary.md) 与 [`run_height_summary`](数据库3307/表字典/run_height_summary.md) 保存单轮指标和高度汇总 | 仍是原来那一轮。中断、仅上行归档和有效完成对“今日完成次数”的贡献不同 |
| 后台汇总 | [周期统计与工时](后端22版/10_周期统计与工时.md) 分别发布周期曲线、累计工时。导出通过独立任务读已保存的数据 | 刚出现的历史轮次与最新周期平均值之间可能有时间差 |

## 二、从页面动作查接口和表

下表中 `C` 代表完整前缀 `/api/command-center`，例如 `GET C/home` 对应 `GET /api/command-center/home`。以 `/api/` 开头的其他地址已写全。点击页面名称进入前端操作流程，点击后端处理名称查看实现，点击表名查看字段与关联。

### 登录、监控与历史

| 页面和动作 | 请求 | 后端处理 | 读写对象与返回含义 |
|---|---|---|---|
| [登录](前端13版/05_账号登录与路由权限.md) `/login` | `POST /api/auth/login` → `GET /api/auth/user-info` | [校验账号与系统范围](后端22版/12_账号登录与权限.md) | 查 [`user_account`](数据库3307/表字典/user_account.md) 和系统授权，成功登录更新 `last_login_at`。[续期](前端13版/21_请求处理与登录续期.md) 调 `POST /api/auth/refresh` |
| [首页](前端13版/06_首页实时数据与罐体展示.md) `/dashboard` | `GET C/home` → `GET C/home/stream` | [首屏快照与 SSE 推送](后端22版/16_首页与实时推送.md) | 主要读内存中的实时、有序处理视图，必要时使用恢复状态。`updatedAt` 是采样时刻，`pushedAt` 是推送时刻 |
| [动力详情](前端13版/07_动力详情与拉力趋势.md) `/command-center/winch/:winchCode` | `GET C/winch/detail`，携带 `systemCode` | [组装动力读数和状态](后端22版/16_首页与实时推送.md) | 当前值取运行视图，维护信息查 `power_device`，今日完成次数查 `run_record`。`runningHours` 取 [`system_work_total`](数据库3307/表字典/system_work_total.md) 的整机累计工时 |
| 动力详情 → 本日次数 | `GET C/winch/tension/trend` | [先取轮次，再查所选曲线](后端22版/10_周期统计与工时.md) | 首次 `metadataOnly=true`。按轮查主记录、代表点和明细，系统对齐总力另用单轮高度汇总 |
| 动力详情 → 日、月、年平均 | `GET C/winch/tension/average-comparison` | [读取已发布的均值](后端22版/10_周期统计与工时.md) | [`period_run_summary`](数据库3307/表字典/period_run_summary.md) 和 [`period_height_summary`](数据库3307/表字典/period_height_summary.md)。核对周期、来源、`data_through` 与计算版本 |
| [系统历史记录](前端13版/09_系统历史列表与日期筛选.md) `/command-center/history/:systemCode` | `GET C/history/list` | [筛选可见轮次，分页取主键再取快照](后端22版/09_历史列表与运行详情.md) | 查 `run_record` 和 `data_source`。平均、最大、最小拉力用本轮快照、显示规则及确认值，列表无需逐行重算曲线 |
| [查看详情](前端13版/10_单轮详情与曲线切换.md) `/command-center/history/:systemCode/detail/:recordCode` | `GET C/history/detail` | [按通道取点并核验整轮异常](后端22版/09_历史列表与运行详情.md) | 先取动力一号钢绳 1。代表点的 `source_sample_id` 指向 `component_sample.id`。切换时补取缺少的通道，直读条件不满足时可走兼容查询 |

### 数据管理与文件导出

| 页面和动作 | 请求 | 后端处理与数据去向 |
|---|---|---|
| [拉力数据管理](前端13版/15_拉力明细与设备合力.md) | `GET C/data-management/force-readings` | [按采样时间查实测部件](后端22版/17_拉力数据管理.md)，取 `component_sample` 的高度、速度和拉力。拉力从千克转换为吨 |
| [总拉力管理](前端13版/15_拉力明细与设备合力.md) | `GET C/data-management/device-force-totals` | [按设备和合力来源查询](后端22版/17_拉力数据管理.md)，取 `device_force_total`。这是一台动力在某个采样时刻的合力 |
| 两个管理页选择日期 | 上述各自路径追加 `/filter-options`，使用 `GET` | [`force_collection_day`](数据库3307/表字典/force_collection_day.md) 区分部件和合力的可选日。两页最多选 5 个自然日，允许存在尚未归轮的采样 |
| [历史列表导出](前端13版/12_导出任务与下载.md)、数据管理导出 | `POST C/exports` | [DataExportController](后端22版/11_导出任务与文件下载.md) 创建 [`export_task`](数据库3307/表字典/export_task.md)。历史合并类型为 `RUN_MERGED`，一次最多两个日历月。这个限制用于导出范围 |
| [单轮导出](前端13版/12_导出任务与下载.md) | `POST C/exports/single-run` | 按所选轮次、动力和 `RUN_SIMPLE` 或 `RUN_FULL` 生成文件。导出读取已有运行数据，不新增运行轮次 |
| 查询进度、下载 | `GET C/exports/{taskCode}` → `GET C/exports/{taskCode}/files/{fileCode}` | 两步都带 `systemCode`。`202` 表示受理。任务表保留状态和文件信息，成品保存在服务器文件目录 |

**导出排队时先查任务号。** 同一实例串行生成文件，分批读取一致快照，实时入库持续积压时任务可回到队列。每个系统的 32 个名额包括排队和运行中的任务。重新点击导出前，先通过原任务确认当前阶段。

### 参数、指令与现场诊断

| 页面和动作 | 请求 | 后端处理与核对依据 |
|---|---|---|
| [首页急停](前端13版/08_急停操作与指令回执.md) | `POST C/emergency-stop`，再用 `GET C/commands/by-request/{requestId}` | [查原申请及回执](后端22版/13_设备指令与回执.md)。先查运行状态，再查 [`operation_record`](数据库3307/表字典/operation_record.md) 的 `request_id`、应答和反馈。收到写入应答仍须核实现场设备状态 |
| [设置参数](前端13版/13_运行参数与拉力设置.md) | `POST C/parameter-settings/unlock` 后使用 `GET`、`PUT C/parameter-settings` | [授权、保存、读回](后端22版/14_运行参数与设置.md)。[`system_parameter`](数据库3307/表字典/system_parameter.md) 分别保存目标值和观测值。写入申请同样用 `requestId` 查回执 |
| 拉力显示范围 | `GET`、`PUT C/parameter-settings/force-limits` | 已发布的 [`system_config_version`](数据库3307/表字典/system_config_version.md) 中查 `forceDisplaySettings`。行程草稿仅由 `GET C/parameter-settings/travel-draft` 读取 |
| [采集设置与点表发布](前端13版/16_采集设置与点表发布.md) | `GET /api/super/collection-policy/sources`，再用 `GET`、`PUT /api/super/management/systems/{system}/sources/{source}/configuration` | [按档案 ID 找来源与配置版本](后端22版/05_设备档案与采集配置.md)。草稿、发布、采集器实际采用要分别确认，可对照首笔有效读数 |
| [处理设置与逐轮 CSV](前端13版/17_处理设置与告警规则.md) | `GET`、`PUT /api/super/systems/{systemCode}/processing-settings`，同级另有 `round-diagnostic-csv` | 处理设置查配置版本。[逐轮 CSV](后端22版/18_日志与现场诊断.md) 另由记录器和开关文件管理。断连轮次保留时间与原始采样清理天数分别配置 |
| [实时点位](前端13版/18_实时点位与现场诊断.md) | `GET /api/super/field-points/realtime` | 查诊断缓冲区的读组、原码、转换值及版本。`field-logs` 路由仍在使用，旧 [`field_behavior_log`](数据库3307/表字典/field_behavior_log.md) 已停用 |
| [用户管理](前端13版/19_用户管理与账号查询.md) | `GET /api/users` | [只读账号查询](后端22版/12_账号登录与权限.md)。从 `user_account` 返回账号、显示名、最后登录和创建时间 |
| [页面操作与耗时](前端13版/22_页面操作日志与故障排查.md) | `POST /api/page-activity` | [服务器诊断日志](后端22版/18_日志与现场诊断.md) 记录页面活动。排查普通点击耗时应先看请求和日志，设备操作回执另查 `operation_record` |

**现场入口边界。** [独立告警页面](前端13版/14_告警弹窗与事件历史.md) 受 13 版路由守卫限制，后端仍按 [告警规则](后端22版/15_告警规则与事件.md) 处理事件。[`alarm_definition`](数据库3307/表字典/alarm_definition.md) 保存定义，版本化规则另查配置，[`alarm_event`](数据库3307/表字典/alarm_event.md) 保存告警事实。编码器状态观察在有活动轮时直接带上当时的轮次键，走运行日志，详见 [编码器事件关联](后端22版/07_自动运行与归轮选点.md)。[数据归档路由](前端13版/11_统计档案与数据对比.md) 保留 `GET C/archive`。[模型管理](前端13版/20_模型管理与监控预览.md) 使用本地资料，“历史巡检”和“数据分析”仍为占位页。系统运行历史从首页进入。

## 三、跟一轮现场记录走一遍

以 [跨日轮次 20261217006](数据库3307/01_业务模块与数据流.md) 为例。设备在北京时间 **12 月 17 日 23:10:54.687** 开始，**18 日 01:58:50.658** 结束。现场记录里的三个标识用途不同。

| 看到的标识 | 本例或字段 | 应该传到哪里 |
|---|---|---|
| 业务轮号 | `runNo = 20261217006`，对应 `run_record.run_code` | 用于现场交接、CSV 和日志核对。跨零点仍沿用开轮日的编号 |
| 页面记录键 | 列表返回的 `entries.id`，由 `record_key` 转成公开键 | 原样传入详情路由和接口的 `recordCode`。旧记录可能带兼容前缀 |
| 数据库主键 | `run_record.id = 348` | 在 3307 内关联明细的 `run_id`。页面左侧的序号只表示列表中的位置 |

1. **找这一轮。** 在首页进入“系统历史记录”，选 **12 月 17 日**。`history/list` 使用 `scope=RUN`、`stateRange=ALL`、`dateBasis=STARTED`，查询区间从首日零点到结束日次日零点，右端不含。仅查 18 日会漏掉本例。
2. **读列表。** 本轮起止跨度是 2 小时 47 分 55.971 秒，运动累计 `motion_ms=1074083`，四舍五入约 **17 分 54 秒**。页面优先使用 `timingDisplay.motion`，还要结合计时依据和人工核定值。多个轮次显示同一秒数时应对照原始毫秒和计时依据。
3. **看单根钢绳。** 点击“查看详情”，首屏带 `groupNos=1`、`sources=ROPE1`、`resolution=OVERVIEW`、`forceUnit=t`、`comparisonOnly=true`。现场记录有 3,069 行部件明细、2,046 行设备合力和 612 行全轮代表点。一根钢绳只显示选中通道的点，点数随本轮有效数据变化。
4. **沿点回查。** 查代表点的 `representative_height_m`、`display_kg` 和 `speed_mpm`，再用 `source_sample_id` 找实测或参考依据。`GOOD` 也可能是参考点，判断来源还要查 `sample_origin`。要查同批合力，用来源、会话、采样序号和动力设备一起对齐。
5. **核对工时。** [`system_work_settlement`](数据库3307/表字典/system_work_settlement.md) 用结算凭据避免重复计算。[`system_work_interval`](数据库3307/表字典/system_work_interval.md) 按北京时间拆日并合并重叠时段，新增覆盖时间进入 [`system_work_day`](数据库3307/表字典/system_work_day.md) 和整机总表，再汇总到 [`system_work_period`](数据库3307/表字典/system_work_period.md)。[`system_work_cursor`](数据库3307/表字典/system_work_cursor.md) 服务旧计时路径。四台动力同时运行时，整机工时只算一次。

## 四、遇到问题先查哪里

| 现场现象 | 优先核对 | 继续查看 |
|---|---|---|
| 首页有读数，历史仍缺一轮 | 确认开轮日和上行归档状态，再按同一来源及会话核对待写队列、处理进度、快照和待提交标记 | [入库与恢复](后端22版/08_实时入库与故障恢复.md) · [列表可见条件](后端22版/09_历史列表与运行详情.md) |
| 详情停在“正在加载记录” | 看 `history/detail` 的请求范围和耗时，再查通道、代表点校验与兼容回退。13 版未默认传入 `deferRecentCompletion` | [详情请求](前端13版/10_单轮详情与曲线切换.md) · [索引依据](数据库3307/05_结构依据与索引核对.md) · [请求耗时](前端13版/22_页面操作日志与故障排查.md) |
| 列表已有记录，今日次数或月均值还未更新 | 分别确认最终完成状态、周期截止时间及请求版本与已计算版本 | [周期计算](后端22版/10_周期统计与工时.md) · [页面字段对照](数据库3307/04_前端页面与接口对照.md) |
| 03:15 后仍有原始采样文件 | 22 版按北京时间保留今天和昨天。查正式清理任务、忙时重试、整组核验、移除数和保留原因。已核实的 17 日缺失前缀只对指定跨日轮生效 | [原始采样清理范围及日志](后端22版/19_原始采样自动清理.md) · [现场核验摘要](版本与核验摘要.md#更新与监测) |

清理范围限于通过核验的原始证据。逐轮 CSV、导出成品和数据库正式记录各有独立用途。旧证据归档 [`sw_history_evidence_archive`](数据库3307/表字典/sw_history_evidence_archive.md)、排程定义 [`schedule_plan`](数据库3307/表字典/schedule_plan.md)、智能体登记 [`agent_registry`](数据库3307/表字典/agent_registry.md) 在本版均未见前端直接读取路径，保留情况见 [数据库结构依据](数据库3307/05_结构依据与索引核对.md)。

## 五、版本与文档位置

- **版本依据**使用 [12 月 19 日现场摘要](版本与核验摘要.md#更新与监测) 和现场版源码。3307 业务库结构按 12 月 18 日采集记录及当天下午确认新增的索引整理。上文的样例数量来自当次核验。
- **目录组成**为前端 24 份、后端 23 份、数据库 40 份，加上本总说明和[版本与核验摘要](版本与核验摘要.md)，共 89 份。摘要保留了复测结论及适用范围，原始回执、配置和备份单独保管。
- **源码跳转**需要将两个项目并排存放。只阅读说明和表字典时，保持这整个文档目录即可。
