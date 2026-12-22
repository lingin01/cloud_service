package com.company.project.service.cleaning;

import com.company.project.domain.bo.*;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo.Point;
import com.company.project.domain.bo.plc.PlcFaultDefinition;
import java.math.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import static com.company.project.domain.bo.SystemRealtimeStatusBo.Status;

/** 将已经采集的 PLC 点位换算为清洗业务状态和工程量。缺测保留为 null，均值使用有效读数。 */
final class CleaningDeviceConverter {
    // 速度和编码器跳变只比较时间相近的两笔采样。
    private static final Duration MAX_SPEED_SAMPLE_GAP = Duration.ofSeconds(2);
    // 缺少速度设置点时的兼容上限，同时作为编码器跳变判断的位移上限。
    private static final BigDecimal FALLBACK_MAX_SPEED = BigDecimal.valueOf(15);
    /** 一台绞机最近一次用于计算速度的高度、轴计时、方向及结果。 */
    private record SpeedBase(BigDecimal height, BigDecimal seconds, String direction, BigDecimal speed, Instant sampledAt) { }
    // 按 PLC 设备和绞机槽位隔离速度计算基准。
    private final Map<String, SpeedBase> speedBases = new HashMap<>();
    private record CaptureMapping(String session, Long version) {}
    private final Map<String,CaptureMapping> captureMappings=new HashMap<>();

    /** 使用快照本身提供的测量点换算实时数据。 */
    public TelemetrySample toRealtime(PlcDeviceSnapshotBo snapshot, TelemetrySample previous) {
        return toRealtime(snapshot, previous, null);
    }
    /** 加入现场标定，按设备配置换算编码器和电机力。 */
    public TelemetrySample toRealtime(PlcDeviceSnapshotBo snapshot, TelemetrySample previous,
            com.company.project.config.PlcAccessProperties.Device configuration) {
        return toRealtime(snapshot, previous, configuration, Map.of());
    }

    /** 将各绞机仍在持续的严重故障码一并带入换算。 */
    TelemetrySample toRealtime(PlcDeviceSnapshotBo snapshot, TelemetrySample previous,
            com.company.project.config.PlcAccessProperties.Device configuration, Map<Integer, String> activeFaults) {
        return toRealtime(snapshot,previous,configuration,activeFaults,null);
    }
    /** 本批速度设定值无效时，可用最近确认生效的速度辅助判断。 */
    TelemetrySample toRealtime(PlcDeviceSnapshotBo snapshot, TelemetrySample previous,
            com.company.project.config.PlcAccessProperties.Device configuration, Map<Integer, String> activeFaults,
            BigDecimal appliedSpeed) {
        return toRealtime(snapshot,previous,configuration,activeFaults,appliedSpeed,Set.of());
    }
    /** 综合当前 PLC 快照、现场标定和仍有效的故障记录，输出系统及四台绞机状态。 */
    TelemetrySample toRealtime(PlcDeviceSnapshotBo snapshot, TelemetrySample previous,
            com.company.project.config.PlcAccessProperties.Device configuration, Map<Integer, String> activeFaults,
            BigDecimal appliedSpeed, Set<Integer> retainedFaults) {
        return toRealtime(snapshot, previous, configuration, activeFaults, appliedSpeed, retainedFaults, false);
    }

    TelemetrySample toRealtime(PlcDeviceSnapshotBo snapshot, TelemetrySample previous,
            com.company.project.config.PlcAccessProperties.Device configuration, Map<Integer, String> activeFaults,
            BigDecimal appliedSpeed, Set<Integer> retainedFaults, boolean configuredAlarmRules) {
        var sample = convert(snapshot,previous,configuration,activeFaults,appliedSpeed,retainedFaults,configuredAlarmRules);
        var batch = snapshot.acquisition();
        // 状态、告警和离线批可以推进自己的序号。留值不能借用这些批次的身份冒充实测。
        if (!snapshot.online() || batch.sessionId() == null || batch.sessionId().isBlank()
                || (batch.group() != com.company.project.domain.bo.plc.PlcAcquisition.Group.RUNTIME
                    && batch.group() != com.company.project.domain.bo.plc.PlcAcquisition.Group.LEGACY)) return sample;
        boolean measured = snapshot.points().stream().anyMatch(point -> {
            var group = com.company.project.domain.bo.plc.PlcReadGroup.legacy(point.field(), batch.group());
            return point.valid() && point.value() != null && group.measurement()
                    && (batch.readGroups().contains(group) || batch.readGroups().isEmpty()
                            && batch.group() == com.company.project.domain.bo.plc.PlcAcquisition.Group.LEGACY);
        });
        return measured ? sample.withAcquisitionSessionId(batch.sessionId()) : sample;
    }

    private TelemetrySample convert(PlcDeviceSnapshotBo snapshot, TelemetrySample previous,
            com.company.project.config.PlcAccessProperties.Device configuration, Map<Integer, String> activeFaults,
            BigDecimal appliedSpeed, Set<Integer> retainedFaults, boolean configuredAlarmRules) {
        if (!snapshot.online()) return disconnected(snapshot, previous);
        if (snapshot.acquisition().mappingVersion()!=null) {
            var adopted=new CaptureMapping(snapshot.acquisition().sessionId(),snapshot.acquisition().mappingVersion());
            if (!adopted.equals(captureMappings.put(snapshot.deviceId(),adopted))) {
                previous=null;
                speedBases.keySet().removeIf(key->key.startsWith(snapshot.deviceId()+"/"));
            }
        }
        var points = snapshot.points();
        // 优先使用本批设置速度，回退到已生效速度。只有快照缺少设置点时才采用兼容上限。
        BigDecimal setting = number(points,"settingsSpeed",1);
        if(!validSpeedSetting(setting))setting=appliedSpeed;
        BigDecimal speedLimit=validSpeedSetting(setting)?setting.add(new BigDecimal("0.5"))
                :point(points,"settingsSpeed",1)==null?FALLBACK_MAX_SPEED:null;
        boolean mappedLayout = configuration!=null && configuration.getPoints().stream().anyMatch(p->p.isEnabled()
                && ("systemState".equals(p.getField()) || "encoderCount".equals(p.getField()) || "winchUp".equals(p.getField())));
        boolean versionedEncoder = snapshot.acquisition().mappingVersion()!=null
                && points.stream().anyMatch(p->"encoderCount".equals(p.field()));
        if (!mappedLayout && !versionedEncoder && point(points, "systemState", 1) == null && point(points, "winchUp", 1) == null)
            return legacy(snapshot, previous, speedLimit, configuredAlarmRules,
                    snapshot.acquisition().mappingVersion()!=null && configuration==null);
        BigDecimal stateCode = number(points, "systemState", 1);
        Status reportedStatus = stateCode == null ? null : Status.fromD201(stateCode.intValue());
        Status status = reportedStatus == null ? Status.STANDBY : reportedStatus;
        // M3 激活时，D3 中有定义的报码才进入当前严重故障。M3 明确复位时清除延续的故障。
        Boolean totalFault = flag(points, "fault", 1);
        var reportedCode=number(points,"faultCode",1);
        boolean faultCleared=Boolean.FALSE.equals(totalFault);
        var fault = Boolean.TRUE.equals(totalFault) ? reportedCode : null;
        if(fault!=null&&!configuredAlarmRules&&!PlcFaultDefinition.of(fault.intValue()).mapped())fault=null;
        Set<Integer> liveFaults=new HashSet<>();
        if(!configuredAlarmRules) {
            if(!faultCleared)liveFaults.addAll(retainedFaults);
            if(fault!=null)liveFaults.add(fault.intValue());
        }
        String faultCode = fault == null || fault.signum() == 0 ? "" : fault.toPlainString();
        var directions = List.of(localDirection(points, 1), localDirection(points, 2),
                localDirection(points, 3), localDirection(points, 4));
        boolean stateValid = reportedStatus != null;
        String stateSource = stateValid ? "D201" : "WINCH_FEEDBACK";
        // 检修状态优先。D201 无有效枚举时，只有 M3 明确为 0 且四台方向均明确才推断运行或待机。
        boolean faultActive = Boolean.TRUE.equals(totalFault) || !faultCleared && (!activeFaults.isEmpty() || !liveFaults.isEmpty());
        if (status != Status.MAINTENANCE && faultActive) {
            status = Status.FAULT;
            stateValid = true;
        } else if (!stateValid && Boolean.FALSE.equals(totalFault) && !directions.contains("UNKNOWN")) {
            status = directions.stream().anyMatch(d -> !"STOP".equals(d)) ? Status.RUNNING : Status.STANDBY;
            stateValid = true;
        }
        if (!stateValid) stateSource = "D201";
        boolean systemFault = status == Status.FAULT;
        List<TelemetrySample.RopeSample> ropes = new ArrayList<>();
        List<TelemetrySample.WinchSample> winches = new ArrayList<>();
        List<BigDecimal> tensions = new ArrayList<>(), speeds = new ArrayList<>(), heights = new ArrayList<>();
        // 八路绳索按固定槽位输出。已换算为 kg 的点直接使用，其余按现场系数换算。
        for (int i = 1; i <= 8; i++) {
            Point p = point(points, "ropeTension", i);
            boolean badRaw = p!=null && RopeRawReading.invalid(p.rawValue());
            BigDecimal tension = p == null || !p.valid() || badRaw ? null : p.value();
            if (tension != null && !"kg".equals(p.unit()))
                tension = tension.subtract(BigDecimal.TEN).multiply(new BigDecimal("0.1019716"));
            boolean failed = liveFaults.contains(27 + i);
            BigDecimal actual = failed ? null : ForceValues.actualKg(tension);
            if (actual != null) tensions.add(actual);
            String sensor = p == null ? "" : text(p.sensorId());
            ropes.add(new TelemetrySample.RopeSample(p == null ? "" : text(p.ropeId()).isBlank() ? sensor : p.ropeId(),
                    sensor, p == null ? "" : text(p.winchId()), actual, actual != null, tension, null,
                    p == null ? null : p.observedAt(), failed ? "SENSOR_FAULT"
                    : (badRaw || p != null && !p.valid() && p.rawValue() != null) ? "INVALID_READING" : null));
        }
        // 每台绞机对应相邻两路绳索。优先从本机点位取得设备编号，再尝试从绳索绑定取得。
        for (int i = 1; i <= 4; i++) {
            final int slot = i;
            Point identity = points.stream().filter(p -> p.index() == slot && !text(p.winchId()).isBlank()
                    && !"ropeTension".equals(p.field())).findFirst().orElse(null);
            String id = identity == null ? ropes.get((i - 1) * 2).winchId() : identity.winchId();
            String direction = directions.get(i - 1);
            // 原始计数 0 视为无效。具备底部标定时按编码器换算，否则尝试使用直接高度点。
            BigDecimal encoder = number(points, "encoderCount", i);
            boolean encoderZero=encoder!=null&&encoder.signum()==0;
            boolean calibrated = com.company.project.domain.bo.plc.PlcEngineering.hasHeightCalibration(configuration, i);
            BigDecimal height = encoderZero?null:encoder != null && calibrated
                    ? com.company.project.domain.bo.plc.PlcEngineering.height(configuration,i,encoder):number(points, "winchHeight", i);
            boolean encoderJump = encoder != null && calibrated && height != null
                    && encoderJump(snapshot, previous, i, height);
            if (encoderJump) height = null;
            // 有轴计时的设备按高度差估算速度。直接速度点用于没有轴计时点的兼容场景。
            BigDecimal speed = speed(snapshot.deviceId() + "/" + i, height,
                    number(points, "axisRunSeconds", i), direction,snapshot.sampledAt(),speedLimit);
            if (speed == null && !encoderZero && !encoderJump && point(points, "axisRunSeconds", i) == null)
                speed = usableSpeed(number(points, "winchSpeed", i),speedLimit);
            // 电机转矩按现场系数折算为等效力，再应用设备配置中的修正除数。
            BigDecimal motor = snapshot.acquisition().mappingVersion()!=null && configuration==null?null:number(points,"winchTorque",i);
            Point motorPoint = point(points, "winchTorque", i);
            if (motor != null && !"kg".equals(motorPoint.unit())) motor = motor.multiply(new BigDecimal("0.35"))
                    .multiply(new BigDecimal("163.0883")).divide(new BigDecimal("9.80665").multiply(new BigDecimal("0.16")), MathContext.DECIMAL128);
            if(motor!=null&&configuration!=null)motor=motor.divide(configuration.getMotorForceDivisor(),MathContext.DECIMAL128);
            BigDecimal a = ropes.get((i - 1) * 2).tension(), b = ropes.get((i - 1) * 2 + 1).tension();
            int count = (a == null ? 0 : 1) + (b == null ? 0 : 1);
            BigDecimal average = count == 2 ? a.add(b).divide(BigDecimal.valueOf(2), MathContext.DECIMAL128) : null;
            // 总故障时按故障定义定位受影响的绞机，其他绞机的业务状态为待机。
            String localFault = !configuredAlarmRules && fault != null && faultWinch(fault.intValue()) == i ? faultCode
                    : faultCleared ? "" : activeFaults.getOrDefault(i, "");
            boolean deviceFault=liveFaults.stream().map(PlcFaultDefinition::of)
                    .anyMatch(definition->definition.winchSlot()==slot&&definition.winchFault());
            String localStatus = stateValid ? (systemFault ? deviceFault?Status.FAULT:Status.STANDBY : status).name() : null;
            if (height != null) heights.add(height);
            if (speed != null) speeds.add(speed);
            winches.add(new TelemetrySample.WinchSample(id, height, speed, average, true,
                    "UP".equals(direction) || "DOWN".equals(direction), localFault, motor, motor != null,
                    height != null, speed != null, localStatus, direction, count, null, motor));
        }
        String groupDirection = winches.stream().map(TelemetrySample.WinchSample::direction)
                .filter(d -> "UP".equals(d) || "DOWN".equals(d)).distinct().reduce((a, b) -> "MIXED").orElse("STOP");
        // 配有 M412/M401 时，总方向使用这两个点的判定，包括缺读或冲突时的未知状态。
        if(systemDirectionConfigured(points))groupDirection=direction(points,"systemUp","systemDown",1);
        // 平均高度可用部分读数，作为环位的系统高度要求四台绞机全部有效。
        return new TelemetrySample(snapshot.deviceId(), snapshot.sequence(), snapshot.sampledAt(), ropes, winches,
                average(tensions), average(speeds), average(heights),
                heights.isEmpty() ? null : Collections.max(heights).subtract(Collections.min(heights)),
                new SystemRealtimeStatusBo(status, true, stateValid,
                        Boolean.TRUE.equals(flag(points, "emergency", 1)), faultCode, groupDirection,stateSource,plcFacts(points),liveFaults),
                heights.size()==4?average(heights):null, heights.size()==4,
                tensions.size(), speeds.size(), validSpeedSetting(setting)?setting:number(points, "groupSpeed", 1));
    }
    /** 保留页面和诊断需要的系统点位，有原始值时优先留存原始值。 */
    private static Map<String,BigDecimal> plcFacts(List<Point> points) {
        Map<String,BigDecimal> facts=new LinkedHashMap<>();
        Set<String> fields=Set.of("systemState","automaticRunState","systemDirectionRaw","systemUp","systemDown","fault","faultCode","automaticCycleActive","cycleCompleted","cycleAbnormal","cycleAbnormalEnd",
                "upwardCompletedCount","downwardCompletedCount","upwardFaultCount","downwardFaultCount","automaticRunTimeRaw");
        points.stream().filter(p->p.index()==1&&p.valid()&&p.value()!=null&&p.field()!=null&&fields.contains(p.field()))
                .forEach(p->facts.put(p.field(),p.rawValue()==null?p.value():p.rawValue()));
        return Map.copyOf(facts);
    }
    /** 按底部标定换算相对高度，分段系数与 PLC 工程量换算共用。 */
    static BigDecimal height(BigDecimal count, BigDecimal bottom) {
        return com.company.project.domain.bo.plc.PlcEngineering.height(count,bottom);
    }
    /** 用于推导速度上限的设置值必须在 1 到 10 米/分钟之间。 */
    private static boolean validSpeedSetting(BigDecimal value) {
        return value!=null&&value.compareTo(BigDecimal.ONE)>=0&&value.compareTo(BigDecimal.TEN)<=0;
    }
    /** 只接纳上限已知且落在允许范围内的非负速度。 */
    private static BigDecimal usableSpeed(BigDecimal value,BigDecimal limit) {
        return value!=null&&limit!=null&&value.signum()>=0&&value.compareTo(limit)<=0?value:null;
    }
    /** 两批有效高度的位移超过 15 米/分钟所允许的范围时，判定为编码器跳变。 */
    private static boolean encoderJump(PlcDeviceSnapshotBo snapshot, TelemetrySample previous, int slot, BigDecimal height) {
        if (previous == null || !snapshot.deviceId().equals(previous.deviceId()) || previous.winches().size() < slot) return false;
        var old = previous.winches().get(slot - 1);
        if (!old.heightValid() || old.heightMeters() == null) return false;
        Duration elapsed = Duration.between(previous.sampledAt(), snapshot.sampledAt());
        if (elapsed.isNegative() || elapsed.isZero() || elapsed.compareTo(MAX_SPEED_SAMPLE_GAP) > 0) return false;
        // 位移上限按至少一秒计算，给分组采集和 PLC 刷新不同步留出余量。
        BigDecimal elapsedSeconds = BigDecimal.valueOf(Math.max(1000, elapsed.toMillis()), 3);
        return height.subtract(old.heightMeters()).abs().multiply(BigDecimal.valueOf(60))
                .compareTo(FALLBACK_MAX_SPEED.multiply(elapsedSeconds)) > 0;
    }
    /** 根据同向采样的位移和时间差计算米/分钟，按槽位更新下一次计算基准。 */
    private BigDecimal speed(String key, BigDecimal height, BigDecimal seconds, String direction, Instant sampledAt,BigDecimal speedLimit) {
        // 业务方向为停止且高度有效时，速度记为 0，并清除运动计算基准。
        if(height!=null&&"STOP".equals(direction)) {
            speedBases.remove(key);return BigDecimal.ZERO;
        }
        if (height == null || seconds == null || !Set.of("UP", "DOWN").contains(direction)) {
            speedBases.remove(key); return null;
        }
        // 开始运动、改变方向或轴计时回退时，用本批建立新的基准。
        SpeedBase old = speedBases.get(key);
        if (old == null || !old.direction().equals(direction) || seconds.compareTo(old.seconds()) < 0) {
            speedBases.put(key, new SpeedBase(height, seconds, direction,null,sampledAt)); return null;
        }
        Duration elapsed = Duration.between(old.sampledAt(), sampledAt);
        boolean stale = elapsed.compareTo(MAX_SPEED_SAMPLE_GAP) > 0;
        // 同一轴计时刻度短暂沿用上次速度。间隔超限时输出缺测，计时恢复后重新建立基准。
        if (seconds.compareTo(old.seconds()) == 0) return stale ? null : usableSpeed(old.speed(),speedLimit);
        // 单秒跳变可能只跨过整秒边界。多秒的轴计时差继续使用 PLC 计时。
        BigDecimal axisElapsed = seconds.subtract(old.seconds());
        BigDecimal result = stale || elapsed.isZero() || elapsed.isNegative() ? null
                : height.subtract(old.height()).abs().multiply(BigDecimal.valueOf(60))
                .divide(axisElapsed.compareTo(BigDecimal.ONE) == 0 ? BigDecimal.valueOf(elapsed.toNanos(), 9) : axisElapsed,
                        MathContext.DECIMAL128);
        result=usableSpeed(result,speedLimit);
        speedBases.put(key, new SpeedBase(height, seconds, direction, result, sampledAt));
        return result;
    }
    /** 绞机方向由该槽位的上行位和下行位共同决定。 */
    private static String localDirection(List<Point> points, int index) {
        return direction(points,"winchUp","winchDown",index);
    }
    /** 任一总方向点出现在快照中，即使用独立总方向判定。 */
    static boolean systemDirectionConfigured(List<Point> points) {
        return point(points,"systemUp",1)!=null||point(points,"systemDown",1)!=null;
    }
    /** 两位均为 0 表示无方向指示，缺测或同时激活时方向未知。 */
    private static String direction(List<Point> points,String upField,String downField,int index) {
        Boolean up = flag(points, upField, index), down = flag(points, downField, index);
        if (up == null || down == null || up && down) return "UNKNOWN";
        return up ? "UP" : down ? "DOWN" : "STOP";
    }
    /** 用统一的 PLC 故障定义查询报码归属的绞机槽位。 */
    static int faultWinch(int code) {
        return com.company.project.domain.bo.plc.PlcFaultDefinition.of(code).winchSlot();
    }
    /** 断连时清除速度基准，沿用上次显示读数和测量时间，并标记现场数据失效。 */
    private TelemetrySample disconnected(PlcDeviceSnapshotBo snapshot, TelemetrySample previous) {
        speedBases.keySet().removeIf(k -> k.startsWith(snapshot.deviceId() + "/"));
        boolean maintenance = previous != null && previous.status() != null
                && previous.status().systemStatus() == Status.MAINTENANCE;
        List<TelemetrySample.RopeSample> ropes = previous == null ? List.of() : previous.ropes().stream()
                .map(p -> new TelemetrySample.RopeSample(p.ropeId(), p.sensorId(), p.winchId(), p.tension(), false)).toList();
        List<TelemetrySample.WinchSample> winches = previous == null ? List.of() : previous.winches().stream()
                .map(p -> new TelemetrySample.WinchSample(p.winchId(), p.heightMeters(), p.speed(), p.tensionAverage(),
                        false, false, p.faultCode(), p.torqueKg(), false, false, false,
                        maintenance ? "MAINTENANCE" : "OFFLINE", "UNKNOWN", p.validTensionCount())).toList();
        return new TelemetrySample(snapshot.deviceId(), snapshot.sequence(), previous == null ? snapshot.sampledAt() : previous.sampledAt(),
                ropes, winches, previous==null?null:previous.groupAverageTension(),previous==null?null:previous.groupAverageSpeed(),
                previous==null?null:previous.groupAverageHeight(),previous==null?null:previous.heightSpread(),
                new SystemRealtimeStatusBo(maintenance ? Status.MAINTENANCE : Status.OFFLINE, false, true,
                        false, previous==null||previous.status()==null?"":previous.status().faultCode(), "UNKNOWN",previous==null||previous.status()==null?"D201":previous.status().source(),
                        previous==null||previous.status()==null?Map.of():previous.status().plcValues(),
                        previous==null||previous.status()==null?Set.of():previous.status().activePlcFaultCodes()),
                previous==null?null:previous.ringHeightMeters(),false,0,0,previous==null?null:previous.groupSpeedMetersPerMinute(),previous==null?null:previous.captureId());
    }
    /** 兼容旧 PLC 点位布局，使用独立的模式、故障、运行标志和直接测量点。 */
    private TelemetrySample legacy(PlcDeviceSnapshotBo snapshot, TelemetrySample previous,BigDecimal speedLimit,
            boolean configuredAlarmRules,boolean missingMapping) {
        List<Point> points = snapshot.points();
        Boolean manual = flag(points, "manualMode", 1), running = flag(points, "running", 1);
        Boolean emergency = flag(points, "emergency", 1), fault = flag(points, "fault", 1);
        BigDecimal faultValue = Boolean.TRUE.equals(fault) ? number(points, "faultCode", 1) : null;
        boolean unmapped=!configuredAlarmRules&&faultValue!=null&&faultValue.signum()!=0&&!PlcFaultDefinition.of(faultValue.intValue()).mapped();
        if(unmapped)faultValue=null;
        String faultCode = faultValue != null && faultValue.signum() != 0 ? faultValue.stripTrailingZeros().toPlainString() : "";
        // 急停反馈缺测时沿用上一批的急停状态。故障位明确复位时清空旧报码。
        boolean stopped = emergency != null ? emergency
                : previous != null && previous.status() != null && previous.status().emergencyActive();
        if (Boolean.FALSE.equals(fault)) faultCode = "";
        else if (fault == null && faultCode.isEmpty() && previous != null && previous.status() != null)
            faultCode = text(previous.status().faultCode());
        // 先判断状态所需的信息是否充分，再按急停或故障、检修、运行、待机的顺序取值。
        boolean known = snapshot.online() && ((manual != null && (manual || running != null))
                || Boolean.TRUE.equals(emergency) || Boolean.TRUE.equals(fault) || !faultCode.isEmpty());
        Status status = !snapshot.online() || !known ? Status.OFFLINE : stopped || Boolean.TRUE.equals(fault) || !faultCode.isEmpty()
                ? Status.FAULT : Boolean.TRUE.equals(manual) ? Status.MAINTENANCE
                : Boolean.TRUE.equals(running) ? Status.RUNNING : Status.STANDBY;
        Boolean up = flag(points, "up", 1), down = flag(points, "down", 1);
        String direction = Boolean.TRUE.equals(up) && !Boolean.TRUE.equals(down) ? "UP"
                : Boolean.TRUE.equals(down) && !Boolean.TRUE.equals(up) ? "DOWN"
                : up != null && down != null && !up && !down ? "STOP" : "UNKNOWN";
        var state = new SystemRealtimeStatusBo(status, snapshot.online(), known, stopped, faultCode, direction);
        List<TelemetrySample.RopeSample> ropes = new ArrayList<>();
        List<TelemetrySample.WinchSample> winches = new ArrayList<>();
        List<BigDecimal> tensions = new ArrayList<>(), speeds = new ArrayList<>(), heights = new ArrayList<>();
        for (int index = 1; index <= 8; index++) {
            Point point = point(points, "ropeTension", index);
            boolean badRaw=point!=null && RopeRawReading.invalid(point.rawValue());
            BigDecimal signed = badRaw?null:usable(snapshot, point);
            BigDecimal tension = ForceValues.actualKg(signed);
            if (tension != null) tensions.add(tension);
            ropes.add(new TelemetrySample.RopeSample(point == null ? "" : text(point.ropeId()),
                    point == null ? "" : text(point.sensorId()), point == null ? "" : text(point.winchId()),
                    tension, tension != null, signed,null,point==null?null:point.observedAt(),
                    badRaw?"INVALID_READING":null));
        }
        for (int index = 1; index <= 4; index++) {
            final int slot = index;
            Point identity = points.stream().filter(p -> !text(p.winchId()).isEmpty()
                    && (p.field() != null && (p.field().startsWith("winch") || p.field().equals("encoderFault")) && p.index() == slot
                    || "ropeTension".equals(p.field()) && (p.index() - 1) / 2 + 1 == slot)).findFirst().orElse(null);
            BigDecimal height = usable(snapshot, point(points, "winchHeight", index));
            BigDecimal speed = usableSpeed(usable(snapshot, point(points, "winchSpeed", index)),speedLimit);
            BigDecimal torque = missingMapping?null:usable(snapshot,point(points,"winchTorque",index));
            if (height != null) heights.add(height);
            if (speed != null) speeds.add(speed);
            BigDecimal first = ropes.get((index - 1) * 2).tension(), second = ropes.get((index - 1) * 2 + 1).tension();
            int pairCount = (first == null ? 0 : 1) + (second == null ? 0 : 1);
            BigDecimal average = pairCount == 2 ? first.add(second).divide(BigDecimal.valueOf(2), MathContext.DECIMAL128) : null;
            boolean localFault = Boolean.TRUE.equals(flag(points, "winchFault", index));
            boolean encoderFault = Boolean.TRUE.equals(flag(points, "encoderFault", index));
            Boolean localRunning = flag(points, "winchRunning", index);
            // 有单机运行位时优先采用，旧布局缺少该点时使用系统方向位判断是否运动。
            boolean moving = snapshot.online() && (localRunning != null ? localRunning : Boolean.TRUE.equals(up) || Boolean.TRUE.equals(down));
            Status winchStatus = !snapshot.online() || !known ? Status.OFFLINE : stopped || localFault || encoderFault
                    ? Status.FAULT : Boolean.TRUE.equals(manual) ? Status.MAINTENANCE
                    : localRunning != null ? localRunning ? Status.RUNNING : Status.STANDBY
                    : Boolean.TRUE.equals(running) ? Status.RUNNING : Status.STANDBY;
            String localCode = stopped ? "EMERGENCY_STOP" : localFault ? "WINCH_FAULT" : encoderFault ? "ENCODER_FAULT" : "";
            winches.add(new TelemetrySample.WinchSample(identity == null ? "" : text(identity.winchId()),
                    height, speed, average, snapshot.online(), moving, localCode, torque, torque != null, height != null, speed != null,
                    winchStatus.name(), direction, pairCount, null, torque));
        }
        BigDecimal ring = usable(snapshot, point(points, "ringHeight", 1));
        BigDecimal spread = heights.isEmpty() ? null : Collections.max(heights).subtract(Collections.min(heights));
        return new TelemetrySample(snapshot.deviceId(), snapshot.sequence(), snapshot.sampledAt(),
                ropes, winches, average(tensions), average(speeds), average(heights), spread,
                state, ring, ring != null, tensions.size(), speeds.size(),
                usable(snapshot, point(points, "groupSpeed", 1)));
    }

    // 旧协议的标识字段以空字符串表示缺失。
    private static String text(String value) { return value == null ? "" : value; }
    // 按逻辑字段和槽位查找点位，调用方可据此区分点位缺失和点位值无效。
    private static Point point(List<Point> points, String field, int index) {
        return points.stream().filter(p -> field.equals(p.field()) && p.index() == index).findFirst().orElse(null);
    }
    // 工程量只取 PLC 层标记有效的读数。
    private static BigDecimal number(List<Point> points, String field, int index) {
        Point p = point(points, field, index); return p != null && p.valid() ? p.value() : null;
    }
    // 按点位自己的有效电平解释布尔值，缺测仍返回未知。
    private static Boolean flag(List<Point> points, String field, int index) {
        Point p = point(points, field, index);
        return p == null || !p.valid() || p.value() == null || p.activeValue() == null
                ? null : p.value().compareTo(p.activeValue()) == 0;
    }
    // 兼容布局的测量值同时要求本批在线、点位存在且读数有效。
    private static BigDecimal usable(PlcDeviceSnapshotBo snapshot, Point point) {
        return snapshot.online() && point != null && point.valid() ? point.value() : null;
    }
    // 调用方只传入有效读数，空集合表示缺测。
    private static BigDecimal average(List<BigDecimal> values) {
        return values.isEmpty() ? null : values.stream().reduce(BigDecimal.ZERO, BigDecimal::add)
                .divide(BigDecimal.valueOf(values.size()), MathContext.DECIMAL128);
    }
}
