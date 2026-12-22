package com.company.project.presentation.web;

import com.company.project.domain.bo.LastMeasuredHeight;
import com.company.project.domain.bo.SystemRealtimeStatusBo;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.vo.page.PageResponses.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** 只做公开身份、单位和页面字段转换；不生成设备状态或故障判定。 */
@Component
public class PageSnapshotConverter {
    private static final Logger log = LoggerFactory.getLogger(PageSnapshotConverter.class);
    private final com.company.project.config.PlcAccessProperties plc;
    public PageSnapshotConverter(){this(null);}
    @org.springframework.beans.factory.annotation.Autowired
    public PageSnapshotConverter(com.company.project.config.PlcAccessProperties plc){this.plc=plc;}
    private static final BigDecimal HOME_INITIAL_HEIGHT = new BigDecimal("1.0");

    /** 首页系统高度按一号动力展示，分机卡片保留各自的实测质量。 */
    public HomeSnapshot home(PageSystemBo system, Optional<TelemetrySample> latest) {
        return home(system,latest,Map.of());
    }
    public HomeSnapshot home(PageSystemBo system, Optional<TelemetrySample> latest, Map<String,LastMeasuredHeight> previousHeights) {
        var snapshot = withPeerHeights(buildSnapshot(system,latest,previousHeights),latest);
        return withInitialDisplayValues(snapshot);
    }

    private HomeSnapshot withPeerHeights(HomeSnapshot snapshot,Optional<TelemetrySample> latest) {
        // 只采用本批有效轴，禁止把上一批留值或已替代的轴再次用作来源。
        var donor=snapshot.winches().stream().filter(w -> "GOOD".equals(w.heightQuality())
                && w.currentHeight()!=null && w.groupNo()!=null)
                .min(java.util.Comparator.comparingInt(Winch::groupNo)).orElse(null);
        if (Boolean.TRUE.equals(snapshot.online()) && donor!=null && latest.isPresent()) {
            var limits=snapshot.heightLimits();
            var cards=snapshot.winches().stream().map(w -> "GOOD".equals(w.heightQuality()) ? w :
                    w.toBuilder().currentHeight(donor.currentHeight()).initialHeight(null)
                        .heightQuality("REFERENCE_W"+donor.groupNo())
                        .heightPositionText(com.company.project.domain.bo.plc.PlcEngineering.position(
                                donor.currentHeight(),limits.min(),limits.max())).build()).toList();
            snapshot=snapshot.toBuilder().winches(cards).build();
        }
        var reference = snapshot.winches().stream().filter(w -> Integer.valueOf(1).equals(w.groupNo())).findFirst();
        var height = reference.map(Winch::currentHeight).orElse(null);
        boolean offline = !Boolean.TRUE.equals(snapshot.online());
        var initial = offline && height == null ? initialDisplayHeight(snapshot.heightLimits().min()) : null;
        String quality = reference.map(Winch::heightQuality).orElse("NO_MEASUREMENT");
        return snapshot.toBuilder().systemCurrentHeight(height).systemHeightQuality(quality)
                .initialHeight(initial).heightPositionText(com.company.project.domain.bo.plc.PlcEngineering.position(
                        height == null ? initial : height,snapshot.heightLimits().min(),snapshot.heightLimits().max())).build();
    }

    /** 单机离线使用首页初始读数，在线时保留缺测语义。 */
    HomeSnapshot detailSnapshot(PageSystemBo system, Optional<TelemetrySample> latest) {
        return detailSnapshot(system,latest,Map.of());
    }

    HomeSnapshot detailSnapshot(PageSystemBo system, Optional<TelemetrySample> latest,Map<String,LastMeasuredHeight> previous) {
        var snapshot = withPeerHeights(buildSnapshot(system,latest,previous),latest);
        return Boolean.FALSE.equals(snapshot.online()) ? withInitialDisplayValues(snapshot) : snapshot;
    }

    private HomeSnapshot withInitialDisplayValues(HomeSnapshot snapshot) {
        var sensors = snapshot.sensors().stream().map(sensor -> sensor.pressure() != null ? sensor
                : sensor.toBuilder().pressure(BigDecimal.ZERO).build()).toList();
        boolean offline = !Boolean.TRUE.equals(snapshot.online());
        var winches = snapshot.winches().stream().map(winch -> winch.toBuilder()
                .currentHeight(offline && winch.currentHeight()==null ? initialDisplayHeight(winch.initialHeight()) : winch.currentHeight())
                .initialHeight(offline && winch.currentHeight()==null ? initialDisplayHeight(winch.initialHeight()) : winch.initialHeight())
                .speed(winch.speed()==null && "UNCONFIRMED".equals(winch.speedSource()) ? BigDecimal.ZERO : winch.speed())
                .totalTension(Objects.requireNonNullElse(winch.totalTension(), BigDecimal.ZERO)).build()).toList();
        return snapshot.toBuilder().sensors(sensors).winches(winches)
                .systemCurrentHeight(offline && snapshot.systemCurrentHeight()==null ? initialDisplayHeight(snapshot.initialHeight()) : snapshot.systemCurrentHeight())
                .initialHeight(offline && snapshot.systemCurrentHeight()==null ? initialDisplayHeight(snapshot.initialHeight()) : snapshot.initialHeight())
                .averageSpeed(snapshot.averageSpeed()==null && "UNCONFIRMED".equals(snapshot.averageSpeedSource())
                        ? BigDecimal.ZERO : snapshot.averageSpeed())
                .totalTension(Objects.requireNonNullElse(snapshot.totalTension(), BigDecimal.ZERO)).build();
    }

    private static BigDecimal initialDisplayHeight(BigDecimal minimum) {
        return minimum != null && minimum.signum() >= 0 ? minimum : HOME_INITIAL_HEIGHT;
    }

    private HomeSnapshot buildSnapshot(PageSystemBo system, Optional<TelemetrySample> latest,Map<String,LastMeasuredHeight> previousHeights) {
        //	准备采样数据、设备标定参数、在线状态
        var context = prepareContext(system, latest);

        //	处理系统状态、当前高度、初始高度、运动是否明确
        var systemView = buildSystemView(context);

        //	按配置逐台组装卷压机及所属传感器
        var devicesView = buildDevicesView(context, systemView,previousHeights);

        //	计算总拉力、平均拉力、平均速度
        var summary = calculateSummary(context,devicesView);

        //	汇集故障来源，诊断信息仅写后端日志
        var feedback = buildFeedback(context, systemView, devicesView);

        //	将处理结果装入 HomeSnapshot 返回
        return assembleHome(context, systemView, devicesView, summary, feedback);
    }

    /** 本次请求的输入，不在转换器实例中保存可变的组装状态。 */
    private record HomeContext(PageSystemBo system, TelemetrySample sample, SystemRealtimeStatusBo state,
                               BigDecimal minimum, BigDecimal maximum, BigDecimal tankHeight, boolean online) {
        boolean offline() { return !online; }
        boolean disconnectPending() {
            return !online && state != null && SystemRealtimeStatusBo.DISCONNECT_DEBOUNCE_SOURCE.equals(state.source());
        }
    }

    private record SystemView(String status, boolean statusValid, BigDecimal initialMinimum,
                              BigDecimal currentHeight, BigDecimal initialHeight, boolean movementKnown) { }

    private record DevicesView(List<Winch> winches, List<Sensor> sensors, List<FaultSource> faults) { }

    private record HomeSummary(BigDecimal totalTension, BigDecimal averageTension, BigDecimal averageSpeed,String speedSource,
                               Instant speedAt,String speedQuality) { }

    private record HomeFeedback(List<FaultSource> faults) { }

    /** 读取设备标定和传入采样，统一后续步骤使用的上下文。 */
    private HomeContext prepareContext(PageSystemBo system, Optional<TelemetrySample> latest) {
        var calibration = plc == null ? null : plc.activeDevice(system.deviceId()).orElse(null);
        var sample = latest.orElse(null);
        var state = sample == null ? null : sample.status();
        return new HomeContext(system, sample, state,
                calibration == null ? null : calibration.getHeightMin(),
                calibration == null ? null : calibration.getHeightMax(),
                calibration == null ? new BigDecimal("30") : calibration.getTankHeight(),
                state != null && state.online());
    }

    /** 区分系统实际高度、保留高度和离线时的初始示意，并确定状态与运动是否可知。 */
    private SystemView buildSystemView(HomeContext context) {
        var sample = context.sample();
        var state = context.state();
        var min = context.minimum();
        BigDecimal initialMinimum = context.offline() && min != null && min.signum() >= 0 ? min : null;
        BigDecimal height = sample != null && (context.offline() || sample.heightValid()
                || sample.retainedRealtimeValues().contains("SYSTEM/HEIGHT"))
                ? usableHeight(sample.ringHeightMeters(), context.offline(), sample.heightValid()
                        || sample.retainedRealtimeValues().contains("SYSTEM/HEIGHT")) : null;
        boolean statusValid = context.offline() ? !context.disconnectPending() : state.statusValid();
        String status = null;
        if (context.disconnectPending()) status = "CONNECTING";
        else if (context.offline()) {
            status = "OFFLINE";
        } else if (statusValid && state.systemStatus() != null) {
            status = pageStatus(state.systemStatus().name());
        }
        boolean movementKnown = sample != null && state != null && context.online()
                && ("D201".equals(state.source()) || "WINCH_FEEDBACK".equals(state.source()))
                && sample.winches().stream().allMatch(winch -> !"UNKNOWN".equals(winch.direction()));
        return new SystemView(status, statusValid, initialMinimum, height,
                height == null ? initialMinimum : null, movementKnown);
    }

    /** 每台动力先组装自己的传感器，再汇集为首页列表，保持配置顺序。 */
    private DevicesView buildDevicesView(HomeContext context, SystemView systemView,Map<String,LastMeasuredHeight> previousHeights) {
        List<Winch> winches = new ArrayList<>();
        List<Sensor> sensors = new ArrayList<>();
        List<FaultSource> faults = new ArrayList<>();
        for (var configured : context.system().winches()) {
            var reading = findWinchSample(context.sample(), configured.winchId());
            var sensorViews = configured.sensors().stream()
                    .map(sensor -> buildSensorView(context, configured, sensor)).toList();
            var card = buildWinchView(context, systemView, configured, reading, sensorViews);
            winches.add(withLastMeasuredHeight(context,configured,reading,card,previousHeights));
            sensors.addAll(sensorViews);
            if (context.online() && !usesConfiguredAlarmRules(context.state()) && reading != null && reportedFault(reading.faultCode())) {
                faults.add(FaultSource.builder().objectType("WINCH").objectCode(configured.winchCode())
                        .objectName(configured.winchName()).faultCode(reading.faultCode())
                        .reasonCode("EMERGENCY_STOP".equals(reading.faultCode()) ? "SYSTEM_EMERGENCY" : reading.faultCode())
                        .message("已采集设备故障来源；具体原因以现场状态映射为准").build());
            }
        }
        return new DevicesView(List.copyOf(winches), List.copyOf(sensors), List.copyOf(faults));
    }

    /** 四台均可恢复最近有效显示高度。不给业务快照补高度或修改时间。 */
    private Winch withLastMeasuredHeight(HomeContext context, PageSystemBo.Winch configured,
                                         TelemetrySample.WinchSample reading, Winch card,
                                         Map<String,LastMeasuredHeight> previousHeights) {
        if (previousHeights.isEmpty() || configured.winchId() == null || "GOOD".equals(card.heightQuality()))
            return card;
        var prior = previousHeights.get(configured.winchId());
        if (prior == null) return card;
        var sample = context.sample();
        if (sample != null && sample.sampledAt() != null) {
            if (context.online() && prior.observedAt().isAfter(sample.sampledAt())) return card;
            if (context.offline() && reading != null && reading.heightValid() && card.currentHeight() != null
                    && sample.sampledAt().isAfter(prior.observedAt())) return card;
        }
        return card.toBuilder().currentHeight(prior.meters()).initialHeight(null).heightQuality("LAST_KNOWN")
                .heightPositionText(com.company.project.domain.bo.plc.PlcEngineering.position(
                        prior.meters(),context.minimum(),context.maximum())).build();
    }

    private TelemetrySample.WinchSample findWinchSample(TelemetrySample sample, String winchId) {
        return sample == null ? null : sample.winches().stream()
                .filter(value -> Objects.equals(winchId, value.winchId())).findFirst().orElse(null);
    }

    /** 三个内部编号同时匹配，避免关联到其他动力或钢绳的读数。 */
    private TelemetrySample.RopeSample findRopeSample(TelemetrySample sample, String winchId,
                                                     PageSystemBo.Sensor sensor) {
        return sample == null ? null : sample.ropes().stream()
                .filter(value -> Objects.equals(winchId, value.winchId())
                        && Objects.equals(sensor.sensorId(), value.sensorId())
                        && Objects.equals(sensor.ropeId(), value.ropeId()))
                .findFirst().orElse(null);
    }

    /** 一个传感器的身份、展示拉力、质量和状态在同一处组装。 */
    private Sensor buildSensorView(HomeContext context, PageSystemBo.Winch winch, PageSystemBo.Sensor sensor) {
        var rope = findRopeSample(context.sample(), winch.winchId(), sensor);
        boolean current = context.online() && rope != null && rope.valid() && rope.displayTensionKg() != null;
        boolean retained = rope != null && rope.displayTensionKg() != null
                && (context.offline() && rope.valid() || context.sample().retainedRealtimeValues().contains(
                        "FORCE/" + rope.winchId() + "/" + rope.sensorId() + "/" + rope.ropeId()));
        BigDecimal pressure = current || retained ? rope.displayTensionKg()
                : rope == null ? BigDecimal.ZERO : null;
        String quality = current ? "GOOD" : retained ? "LAST_KNOWN"
                : context.offline() && !context.disconnectPending() ? "OFFLINE" : "NO_MEASUREMENT";
        String missingReason = context.disconnectPending() ? SystemRealtimeStatusBo.DISCONNECT_DEBOUNCE_SOURCE
                : context.offline() ? "PLC_OFFLINE" : current ? null
                : rope == null ? "NO_MEASUREMENT" : retained ? "RETAINED_VALUE" : "DISPLAY_UNAVAILABLE";
        boolean fieldMeasurement = rope != null && (rope.valid() || retained);
        String sensorStatus = sensorState(context.state(), fieldMeasurement, winch.groupNo(), sensor);
        if (context.online() && rope != null && rope.confirmedInvalid()) {
            quality = "INVALID";
            missingReason = rope.invalidReason();
            pressure = BigDecimal.ZERO;
        }
        String displayStatus = context.disconnectPending() ? null : context.offline() ? "OFFLINE" : sensorStatus;
        String displayText = context.disconnectPending() ? "正在连接" : context.offline() ? "离线" : sensorStateText(sensorStatus);
        return Sensor.builder().sensorCode(sensor.sensorCode()).sensorName(sensor.sensorName())
                .winchCode(winch.winchCode()).groupNo(winch.groupNo()).ropeNo(sensor.ropeNo())
                .metric(sensor.ropeNo() == 1 ? "WINCH_TENSION" : "TRACTION_ROPE_TENSION")
                .position(null).pressure(pressure).unit("kg")
                .status(displayStatus).statusText(displayText).statusValid(displayStatus != null)
                .quality(quality).missingReason(missingReason).observedAt(rope != null && (current || retained || rope.confirmedInvalid()) ? rope.observedAt() : null)
                .alarmThreshold(null).safetyValue(null).build();
    }

    /** 组装单台动力的状态和工程量，合计只使用本机传感器列表。 */
    private Winch buildWinchView(HomeContext context, SystemView systemView, PageSystemBo.Winch configured,
                                 TelemetrySample.WinchSample reading, List<Sensor> sensors) {
        var sample = context.sample();
        String operatingStatus = context.disconnectPending() ? "CONNECTING" : context.offline() ? "OFFLINE"
                : configuredWinchFault(context.state(), configured) && !"MAINTENANCE".equals(systemView.status()) ? "FAULT"
                : reading == null ? null : systemView.statusValid() ? pageStatus(reading.status()) : null;
        String direction = reading == null || context.offline() ? null : direction(reading.direction());
        boolean retainedHeight = reading != null
                && sample.retainedRealtimeValues().contains(reading.winchId() + "/HEIGHT");
        BigDecimal height = reading != null && (context.offline() || reading.heightValid() || retainedHeight)
                ? usableHeight(reading.heightMeters(), context.offline(), reading.heightValid() || retainedHeight) : null;
        var speedDisplay = sample != null && sample.speedDisplay() != null
                ? sample.speedDisplay().devices().get(configured.winchId()) : null;
        if (sample != null && sample.speedDisplay() == null && context.online() && reading != null
                && reading.speedValid() && reading.speed() != null && reading.speed().signum() >= 0) {
            var speed = reading.running() && reading.heightValid()
                    ? steadyDisplaySpeed(reading.speed(),height,context.minimum(),context.maximum(),sample.groupSpeedMetersPerMinute())
                    : reading.speed();
            speedDisplay=new TelemetrySample.DisplaySpeed(speed,sample.sampledAt(),true);
        }
        BigDecimal initialHeight = height == null ? systemView.initialMinimum() : null;
        return Winch.builder().winchCode(configured.winchCode()).winchName(configured.winchName())
                .groupNo(configured.groupNo()).operatingStatus(operatingStatus).statusText(statusText(operatingStatus))
                .statusValid(!context.disconnectPending() && operatingStatus != null).direction(direction).directionText(directionText(direction))
                .speed(speedDisplay == null ? null : speedDisplay.value())
                .speedObservedAt(speedDisplay == null ? null : speedDisplay.observedAt())
                .speedSource(speedDisplay == null ? sample != null && sample.speedDisplay()!=null ? "UNAVAILABLE" : "UNCONFIRMED" : speedDisplay.source())
                .speedQuality(speedDisplay == null ? "NO_MEASUREMENT" : speedDisplay.quality())
                .speedMissingReason(sample==null || sample.speedDisplay()==null ? null
                        : sample.speedDisplay().missingReasons().get(configured.winchId()))
                .sensorCodes(configured.sensors().stream().map(PageSystemBo.Sensor::sensorCode).toList())
                .currentHeight(height).initialHeight(initialHeight)
                .heightQuality(height == null ? "NO_MEASUREMENT" : retainedHeight || context.offline() ? "LAST_KNOWN" : "GOOD")
                .heightPositionText(com.company.project.domain.bo.plc.PlcEngineering.position(
                        height == null ? initialHeight : height, context.minimum(), context.maximum()))
                .torqueForce(context.offline() ? BigDecimal.ZERO : reading == null ? null : reading.displayTorqueKg())
                .totalTension(sumTension(sensors)).build();
    }

    /** 合计保留零值，只排除 null；没有可用值时返回 null。 */
    private BigDecimal sumTension(List<Sensor> sensors) {
        boolean hasCurrent = sensors.stream().anyMatch(s -> "GOOD".equals(s.quality()) || "INVALID".equals(s.quality()));
        if (hasCurrent && sensors.stream().anyMatch(s -> !"GOOD".equals(s.quality()) && !"INVALID".equals(s.quality()))) return null;
        if (hasCurrent && sensors.stream().map(Sensor::observedAt).distinct().count()>1) return null;
        var values = sensors.stream().filter(s -> hasCurrent ? "GOOD".equals(s.quality()) : "LAST_KNOWN".equals(s.quality()))
                .map(Sensor::pressure).filter(Objects::nonNull).toList();
        return values.isEmpty() ? null : values.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** 汇总最终展示值，沿用页面原有的合计和平均口径。 */
    private HomeSummary calculateSummary(HomeContext context, DevicesView devices) {
        var readings=devices.winches().stream().filter(w -> "AXIS".equals(w.speedSource())).toList();
        var sample=context.sample();
        var system=sample==null || sample.speedDisplay()==null ? null : sample.speedDisplay().system();
        if (system==null && !readings.isEmpty()) {
            BigDecimal mean=readings.stream().map(Winch::speed).reduce(BigDecimal.ZERO,BigDecimal::add)
                    .divide(BigDecimal.valueOf(readings.size()),MathContext.DECIMAL128);
            system=new TelemetrySample.DisplaySpeed(mean,sample.sampledAt(),true);
        }
        BigDecimal total = sumTension(devices.sensors());
        long count = devices.sensors().stream().filter(s -> s.pressure()!=null && "GOOD".equals(s.quality())).count();
        if (count==0 && total!=null) count=devices.sensors().stream().filter(s -> s.pressure()!=null && "LAST_KNOWN".equals(s.quality())).count();
        BigDecimal average = count == 0 || total == null ? null : total.divide(BigDecimal.valueOf(count), MathContext.DECIMAL128);
        return new HomeSummary(total, average, system==null?null:system.value(),
                system==null?sample!=null && sample.speedDisplay()!=null?"UNAVAILABLE":"UNCONFIRMED":system.source(),system==null?null:system.observedAt(),
                system==null?"NO_MEASUREMENT":system.quality());
    }

    /** 将设备故障和系统故障汇集，采集诊断只写日志。 */
    private HomeFeedback buildFeedback(HomeContext context, SystemView systemView, DevicesView devices) {
        var state = context.state();
        var system = context.system();
        List<FaultSource> faults = new ArrayList<>(devices.faults());
        if (context.online() && usesConfiguredAlarmRules(state)) {
            for (var alarm : state.activeAlarmObjects()) {
                faults.add(FaultSource.builder().objectType(alarm.objectType()).objectCode(alarm.objectCode())
                        .objectName(alarm.objectName()).faultCode(Integer.toString(alarm.faultCode()))
                        .reasonCode(Integer.toString(alarm.faultCode())).message(alarm.title()).build());
            }
        }
        if (context.online() && state != null && (state.emergencyActive()
                || !usesConfiguredAlarmRules(state) && reportedFault(state.faultCode()))) {
            faults.add(FaultSource.builder().objectType("SYSTEM").objectCode(system.systemCode())
                    .objectName(system.systemName()).faultCode(blank(state.faultCode()) ? null : state.faultCode())
                    .reasonCode(state.emergencyActive() ? "SYSTEM_EMERGENCY" : "PLC_FAULT")
                    .message(state.emergencyActive() ? "已采集急停状态，不代表四台电机本体均故障" : "已采集系统故障状态").build());
        }
        logDiagnostics(context, systemView, devices);
        return new HomeFeedback(List.copyOf(faults));
    }

    /** 高频查询的诊断仅在开启 DEBUG 时记录，不作为页面提示返回。 */
    private void logDiagnostics(HomeContext context, SystemView systemView, DevicesView devices) {
        if (!log.isDebugEnabled()) return;
        var state = context.state();
        var sample = context.sample();
        String systemCode = context.system().systemCode();
        if (state != null && "WINCH_FEEDBACK".equals(state.source()))
            log.debug("systemCode={} PLC_STATE_FALLBACK: 系统状态寄存器未提供有效枚举，当前工况根据方向位和总故障反馈确认", systemCode);
        else if (state == null || !"D201".equals(state.source()))
            log.debug("systemCode={} PLC_STATE_MAPPING_PENDING: 当前使用兼容状态字段，请核对D201和总故障反馈", systemCode);
        if (context.online() && devices.sensors().stream().anyMatch(sensor -> !sensor.statusValid() && !"NO_MEASUREMENT".equals(sensor.quality())))
            log.debug("systemCode={} SENSOR_STATE_UNCONFIRMED: 部分测点状态未取得有效现场反馈，请检查对应采集点", systemCode);
        if (!systemView.movementKnown())
            log.debug("systemCode={} MOVEMENT_NOT_CONFIRMED: 尚无可用于判断运动的方向位", systemCode);
        if (sample == null || sample.captureId() == null)
            log.debug("systemCode={} CAPTURE_ID_UNAVAILABLE: 当前采集快照尚未提供采集实例编号", systemCode);
        if (sample == null)
            log.debug("systemCode={} NO_SNAPSHOT: 尚未取得该系统的实时采集快照", systemCode);
        if (context.offline()) {
            boolean retained = systemView.currentHeight() != null || devices.winches().stream().anyMatch(winch -> winch.currentHeight() != null);
            boolean maintenance = "MAINTENANCE".equals(systemView.status());
            String message = maintenance ? "设备检修中，显示检修前最后一次采集数据。"
                    : retained ? "与现场控制系统连接断开，当前显示最后一次采集数据，请检查现场网络连接。"
                    : "尚未连接现场控制系统，请检查现场网络连接。";
            log.debug("systemCode={} {}: {}", systemCode,
                    maintenance ? "MAINTENANCE_LAST_DATA" : retained ? "LAST_KNOWN_DATA" : "PLC_NOT_CONNECTED", message);
        }
    }

    /** 仅填充响应字段，业务取值与展示判断已由前面的步骤完成。 */
    private HomeSnapshot assembleHome(HomeContext context, SystemView systemView, DevicesView devices,
                                      HomeSummary summary, HomeFeedback feedback) {
        var sample = context.sample();
        var state = context.state();
        var height = systemView.currentHeight();
        var initialHeight = systemView.initialHeight();
        var automaticStage = state == null || !context.online() ? null
                : com.company.project.domain.bo.plc.AutomaticRunStage.decode(state.plcValues().get("automaticRunState"));
        return HomeSnapshot.builder().systemCode(context.system().systemCode()).systemName(context.system().systemName())
                .available(sample != null).operationMode(operationMode(sample))
                .operationModeConfirmed(context.online() && sample.operationModeSampledAt() != null
                        && (sample.operationMode() != null || sample.lastObservedOperationMode() != null))
                .automaticRunStage(automaticStage == null ? null : automaticStage.name())
                .systemStatus(systemView.status()).systemStatusText(statusText(systemView.status()))
                .statusValid(systemView.statusValid() && systemView.status() != null).online(context.online())
                .systemHeight(context.tankHeight())
                .heightLimits(new HeightLimits(context.minimum(), context.maximum(), "CONFIGURATION", null))
                .heightPositionText(com.company.project.domain.bo.plc.PlcEngineering.position(
                        height == null ? initialHeight : height, context.minimum(), context.maximum()))
                .systemCurrentHeight(height).initialHeight(initialHeight)
                .isMoving(systemView.movementKnown() ? sample.winches().stream().anyMatch(TelemetrySample.WinchSample::running) : null)
                .movementDirection(state == null || context.offline() ? null : direction(state.direction()))
                .averageTension(summary.averageTension()).averageSpeed(summary.averageSpeed())
                .averageSpeedSource(summary.speedSource()).averageSpeedObservedAt(summary.speedAt()).averageSpeedQuality(summary.speedQuality())
                .sourceCode(sample == null ? null : sample.deviceId())
                .acquisitionSessionId(sample == null || !context.online() ? null : sample.acquisitionSessionId())
                .captureId(sample == null ? null : sample.captureId()).sequence(sample == null ? null : Long.toString(sample.sequence()))
                .updatedAt(sample == null || !context.online() && sample.ropes().isEmpty() && sample.winches().isEmpty() ? null : sample.sampledAt()).asOf(Instant.now()).pushedAt(null)
                .winches(devices.winches()).sensors(devices.sensors()).faultSources(feedback.faults())
                .notices(List.of()).totalTension(summary.totalTension()).build();
    }

    /** 行程两端保留原速度，中段低于设定且差值在 0.5 m/min 内时显示设定值。 */
    static BigDecimal steadyDisplaySpeed(BigDecimal speed,BigDecimal height,BigDecimal min,BigDecimal max,BigDecimal setting) {
        return com.company.project.domain.bo.plc.PlcEngineering.steadyDisplaySpeed(speed,height,min,max,setting);
    }
    /** 旧快照可能保留启动时的负高度或零占位；配置最低位只作为页面初始示意。 */
    private static BigDecimal usableHeight(BigDecimal height, boolean offline, boolean confirmed) {
        if (offline && height != null && (height.signum() < 0 || !confirmed && height.signum() == 0)) return null;
        return height;
    }

    private static boolean reportedFault(String value) {
        if(blank(value))return false;
        try{return com.company.project.domain.bo.plc.PlcFaultDefinition.of(new BigDecimal(value).intValueExact()).mapped();}
        catch(NumberFormatException legacy){return true;}
        catch(ArithmeticException invalid){return false;}
    }
    private static boolean blank(String value) { return value == null || value.isBlank(); }
    /** 首次初始化为手动，后续只使用 M10 有效反馈和最近已知模式。 */
    public static String operationMode(TelemetrySample sample) {
        return sample == null ? "MANUAL" : sample.effectiveOperationMode().name();
    }

    private static boolean usesConfiguredAlarmRules(SystemRealtimeStatusBo state) {
        return state != null && state.configuredAlarmRules();
    }

    private static boolean configuredWinchFault(SystemRealtimeStatusBo state, PageSystemBo.Winch winch) {
        return usesConfiguredAlarmRules(state) && state.activeAlarmObjects().stream().anyMatch(alarm ->
                "SERIOUS".equals(alarm.severity()) && Objects.equals(alarm.deviceCode(), winch.winchCode())
                        && Set.of("POWER_DEVICE","HEIGHT_ENCODER","DRIVE_MOTOR").contains(alarm.objectType()));
    }

    private static String sensorState(SystemRealtimeStatusBo state,boolean measurement,int group,PageSystemBo.Sensor sensor) {
        if(state==null||!state.online())return null;
        if (usesConfiguredAlarmRules(state)) {
            var related = state.activeAlarmObjects().stream()
                    .filter(alarm -> Objects.equals(alarm.sensorCode(), sensor.sensorCode())).toList();
            if (related.stream().anyMatch(alarm -> !alarm.tensionAlarm() && "SERIOUS".equals(alarm.severity()))) return "FAULT";
            return !related.isEmpty() ? "ALARM" : measurement ? "NORMAL" : null;
        }
        var active=state.plcValues().get("fault");
        int rope = sensor.ropeNo();
        if (group > 4 || rope > 2) return measurement ? "NORMAL" : null;
        int index=(group-1)*2+rope-1;
        if(state.activePlcFaultCodes().contains(28+index))return "FAULT";
        if(state.activePlcFaultCodes().contains(20+index))return "ALARM";
        // 缺少总故障有效位时，不将“未取得反馈”说成无故障。
        if(active==null)return null;
        if(active.signum()!=0) {
            var raw=state.plcValues().get("faultCode");
            if(raw==null)return null;
            final int code;
            try { code=raw.intValueExact(); }catch(ArithmeticException invalid){return null;}
            if(code==28+index)return "FAULT";
            if(code==20+index)return "ALARM";
            if(!com.company.project.domain.bo.plc.PlcFaultDefinition.of(code).mapped())return null;
        }
        return measurement ? "NORMAL" : null;
    }
    private static String sensorStateText(String status) {
        if(status==null)return "采集异常";
        return switch(status) {
            case "FAULT"->"传感器故障";case "ALARM"->"拉力异常";default->"正常";
        };
    }
    private static String pageStatus(String value) {
        value = CleaningWebConverter.displayStatusCode(value);
        if (value == null) return null;
        return switch (value) {
            case "STANDBY", "IDLE" -> "IDLE";
            case "RUNNING", "MAINTENANCE", "FAULT", "OFFLINE" -> value;
            default -> null;
        };
    }
    private static String statusText(String value) {
        if (value == null) return "状态未确认";
        return switch (value) {
            case "IDLE" -> "待机"; case "RUNNING" -> "运行"; case "MAINTENANCE" -> "检修";
            case "FAULT" -> "故障"; case "OFFLINE" -> "离线"; case "CONNECTING" -> "正在连接"; default -> "状态未确认";
        };
    }
    private static String direction(String value) {
        return "UP".equals(value) || "DOWN".equals(value) || "STOP".equals(value) ? value : null;
    }
    private static String directionText(String value) {
        if (value == null) return "方向未确认";
        return switch (value) { case "UP" -> "上行"; case "DOWN" -> "下行"; case "STOP" -> "停止"; default -> "方向未确认"; };
    }
}
