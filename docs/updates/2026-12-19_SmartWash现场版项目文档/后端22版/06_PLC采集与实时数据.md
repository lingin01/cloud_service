# 06　PLC 采集与实时数据

[返回目录](README.md) · [自动运行与归轮选点](07_自动运行与归轮选点.md) · [实时入库与故障恢复](08_实时入库与故障恢复.md)

适用范围为 2026 年 12 月 19 日部署的后端 22 版。下文的“帧”指适配器交付的一批采集数据，一批可由多次 Modbus 请求组成。判断实时页是否新鲜要看采集帧，判断历史是否跟上要看有序分发和事务提交。这两条路径从同一个运行批次分开。

## 1. 从点表到一次读数

生产配置启用 `cleaning.plc.enabled` 和 `cleaning.plc.database-configuration`。[PlcDataIngress.loadDefinitions](../../../../src/main/java/com/company/project/presentation/plc/PlcDataIngress.java#L179) 按 5 秒间隔检查已发布定义。系统、来源和点表分别由 `site_system`、`data_source`、`system_config_version` 提供。映射版本变化时，先刷新该来源的参数和拉力显示设置，再发布给设备服务。刷新失败时，有旧定义的来源继续用旧定义。定位现场点址应核对采集当时的映射版本，不能只看工程中的示例 YAML。

[PlcReadGroup](../../../../src/main/java/com/company/project/domain/bo/plc/PlcReadGroup.java#L6) 将物理读组映射到业务通道。下表以已映射的业务字段举例，具体读地址、功能码、字序、倍率和启用项由点表确定。

| 读取组 | 典型内容 | 业务处理 |
| --- | --- | --- |
| `RUN_STATE` | 整机状态、模式、方向、周期标志、下次启动时间 | 运行通道中的状态帧。更新状态及运行观察，不单独当作力值测量 |
| `SENSOR_FORCE` | 钢绳传感器 `ropeTension` | 与转矩和高度速度组组成同一测量批次 |
| `MOTOR_FORCE` | 电机转矩 `winchTorque` | 保留原码，按传动参数换算等效力 |
| `HEIGHT_SPEED` | 编码器 `encoderCount`、高度、轴速度、组速度 | 提供位置、运动和速度证据 |
| `RUN_PARAMETERS`、`POSITION_LIMITS`、`EMERGENCY_FEEDBACK` | 启动参数、上下限、急停反馈 | 控制通道处理回读与核验。急停反馈有专门的核验路径 |
| `FAULT_STATUS` | 故障总位、报码、轴故障及事件点 | 告警通道。快速输入、其他按钮和补充事件可独立成批 |

[PlcReadScheduler.apply](../../../../src/main/java/com/company/project/infrastructure/plc/PlcReadScheduler.java#L78) 按点表建立读块。三个测量组共用测量周期，[PlcCollectionPolicy](../../../../src/main/java/com/company/project/domain/bo/plc/PlcCollectionPolicy.java#L45) 会检查周期一致性。若配置要求模式覆盖整个力值批次，调度器在读块前后各读一次模式。独立快速输入任务的 50 毫秒间隔、分发线程的 50 毫秒周期和测量组周期分别控制不同动作，不能据此推算每路传感器固定每秒采集 20 次。

[ModbusTcpDevice.readBlock](../../../../src/main/java/com/company/project/infrastructure/plc/ModbusTcpDevice.java#L68) 解码后保存工程值、原值、有效位、点位观测时刻和协议证据。`snapshot` 再生成本批序号与采集时间。维护时至少保留下列身份信息。

| 字段 | 用途 |
| --- | --- |
| `deviceId`、`acquisition.sessionId`、`sequence` | 共同定位来源及会话内批次。重启切换会话后不能只比序号 |
| `sampledAt`、点位 `observedAt` | 分别表示整批形成时间、该点实际读取时间。速度差分要看实测时间间隔 |
| `mappingVersion`、`policyVersion` | 识别点表与采集策略。重放历史时要找回当时的映射 |
| `group`、`readGroups`、`qualityReason` | 判别是测量、状态、告警还是控制回读，并说明本批质量问题 |

## 2. 采集线程和业务线程如何分工

```mermaid
flowchart TD
    A["PlcDataIngress.readAndPublish"] --> B["PlcDeviceService.runCycle"]
    B --> C["PlcReadScheduler.step 与 ModbusTcpDevice"]
    C --> D["PlcMessageBuffer.offerSnapshot"]
    D -->|"测量最新值，按来源覆盖"| E["onRealtimeSnapshot → liveState"]
    D -->|"运行状态及测量，保持顺序"| F["有序暂存 → dispatchSnapshots"]
    F --> G["acceptDeviceSnapshot → 归轮与历史任务"]
    D -->|"控制、告警"| H["独立关键队列 → dispatchCritical"]
    E --> I["latest / currentView"]
    G --> I
    H --> I
    I --> J["实时查询 / 实时推送"]
```

1. [PlcDataIngress.start 与 dispatchCycle](../../../../src/main/java/com/company/project/presentation/plc/PlcDataIngress.java#L69) 登记自适应 I/O 任务 `plc-device-io` 和独立分发任务 `plc-device-dispatch`。I/O 任务执行采集，再取各来源的最新测量送实时视图。分发任务依次处理回执、控制、告警、运行期限和有序历史。控制、告警和有序分发每次各有 128 项上限。
2. [PlcMessageBuffer.offerSnapshot](../../../../src/main/java/com/company/project/info/buffer/plc/PlcMessageBuffer.java#L190) 将控制和告警放入独立队列。运行测量同时更新最新值和有序通道。纯状态帧进入有序通道，不覆盖最近的测量值。启用历史落盘时有序通道使用 `PlcHistorySpool`，未启用时才用内存队列。
3. [dispatchSnapshots](../../../../src/main/java/com/company/project/presentation/plc/PlcDataIngress.java#L295) 取队首，核对采集版本，登记分发位置，再调用表现层、业务层、首批测量核验和采集记录。处理返回后确认出队。持久化历史缺少对应点表时，保留队首等待恢复。分发完成不代表本轮已在 MySQL 提交。
4. [CleaningServiceImpl.acceptRealtimeSnapshot](../../../../src/main/java/com/company/project/service/cleaning/CleaningServiceImpl.java#L112) 更新 `liveState`。同类的 [acceptDeviceSnapshot](../../../../src/main/java/com/company/project/service/cleaning/CleaningServiceImpl.java#L169) 在有序路径处理运行状态、告警和归轮。过晚到达的采样不会倒推最新运行状态，适用时保留迟到证据。同批重试可复用尚未交付完成的换算结果。

## 3. 读数能否用于业务

### 通信和模式

[PlcReadScheduler.step](../../../../src/main/java/com/company/project/infrastructure/plc/PlcReadScheduler.java#L351) 区分设备拒绝某个读块与通信中断。前者可保留在线批次并标明无效点，后者发布离线事实，不能拿通信中断前的半批测量当作完整数据。检查质量时先核对设备在线，再核对所需点的 `valid`、原码与时刻。

| 结果 | 含义 |
| --- | --- |
| `TRANSPORT_FAILURE` | 传输失败，普通运行路径发布离线帧 |
| `PARTIAL_READ` | 当前批次新读点中有无效值，检查涉及的读块 |
| `MODE_NOT_OBSERVED` | 未取得可确认的前后模式读数 |
| `MODE_CHANGED_IN_WINDOW` | 测量期间模式变化，不能据单侧模式证明整批归属 |
| `MEASUREMENT_WINDOW_EXCEEDED` | 模式核对批次超过该读组周期 |

模式核对条件见 [modeAlignmentIssue](../../../../src/main/java/com/company/project/infrastructure/plc/PlcReadScheduler.java#L434)。运行测量可带上近期有效的状态和告警数据，复用点的观测时刻可能早于测量时间。缺少模式证据的值不得靠页面上一次显示的自动模式自行归轮。

### 位置、速度及拉力

- **高度。** [PlcEngineering.height](../../../../src/main/java/com/company/project/domain/bo/plc/PlcEngineering.java#L10) 对编码器原始计数 0 跳过换算。非零计数恰好等于底部标定计数仍是有效位置。先用计数差除以 8,192 得到转数，在 12 转、24 转处分段换算，再按已验证最低位或参考高度校正。
- **速度。** [SamplingEvidence.resolve](../../../../src/main/java/com/company/project/service/cleaning/SamplingEvidence.java#L48) 按来源、版本和批次复用结果。会话、映射或策略变化时不沿用旧基线。[speed](../../../../src/main/java/com/company/project/service/cleaning/SamplingEvidence.java#L193) 先检查直接速度和运动证据，必要时计算 `|高度差| × 60 ÷ 秒数`。时间倒退或间隔超过 5 秒时放弃前值。确认静止可记 0，已证明在运动且满足前置条件时才允许使用已生效设定速度，证据不足保留空值。自动轮的独立选点还会核对本批方向和速度来源。
- **拉力。** [RopeRawReading](../../../../src/main/java/com/company/project/service/cleaning/RopeRawReading.java#L6) 按有符号原码识别特殊值 −1000、零、低于 10 或高于 20,000 的读数。阈值作用于原码。设备标定后的公斤力、页面显示值、原码是不同字段。[SamplingEvidence.allZero](../../../../src/main/java/com/company/project/service/cleaning/SamplingEvidence.java#L178) 另查同批已配置的拉力与编码器点是否整体为零。

### 状态与页面

[SystemRealtimeStatusBo.Status.fromD201](../../../../src/main/java/com/company/project/domain/bo/SystemRealtimeStatusBo.java#L41) 将 D201 的 1、2、3、4、5、7 分别映射为运行、待机、检修、故障、复位中、顶部等待。[CleaningDeviceConverter](../../../../src/main/java/com/company/project/service/cleaning/CleaningDeviceConverter.java#L96) 进一步结合故障总位和各轴方向。D201 无有效枚举时，只有故障总位明确复位且四轴方向明确，才能按方向推断待机或运行。检查底部位置还必须核对高度、速度、方向和活动轮，单凭速度为零不能排除顶部等待。

[CleaningServiceImpl.latest](../../../../src/main/java/com/company/project/service/cleaning/CleaningServiceImpl.java#L361) 比较实时和有序两路的时间、序号，必要时使用恢复状态，再合并较新的状态和告警。[CleaningSystemState.restore](../../../../src/main/java/com/company/project/service/cleaning/CleaningSystemState.java#L129) 在重启后可保留上次显示值并标识尚未在线。实时查询入口为 [GET /api/cleaning/devices/{deviceId}/realtime](../../../../src/main/java/com/company/project/controller/CleaningController.java#L58)，同路径追加 [`/stream`](../../../../src/main/java/com/company/project/controller/CleaningController.java#L106) 使用服务端事件流。

## 4. 现场判断示例

[12 月 19 日核验摘要](../版本与核验摘要.md#更新与监测)记录，最近一轮 `20261219002` 已正常结束并结算。08:40 两次采集均显示四轴在线、待机、速度为零，高度约 1.151～1.207 米，最新采样年龄分别为 0.13 和 0.07 秒。两次数据库快照年龄分别约 0 和 3 秒，队列为空。由此可以判断当时已回底，不能将静止期间数据库快照时间不变直接解释为 PLC 延迟。

若页面实时值仍在刷新而历史缺轮，先检查有序队列和 `PLC实时继续，历史未接收` 缺口日志，再按 [07 分册](07_自动运行与归轮选点.md) 检查开轮和上行归档，最后按 [08 分册](08_实时入库与故障恢复.md) 核实事务提交。
