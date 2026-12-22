package com.company.project.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import java.math.BigDecimal;
import java.util.*;

/** 本地通信配置。未知点位默认禁用；只在设备层解释地址，页面不能任意指定地址。 */
@Data
@Component
@ConfigurationProperties(prefix = "cleaning.plc")
public class PlcAccessProperties {
    private static final Set<String> WINCH_FIELDS = Set.of(
            "winchHeight", "winchSpeed", "winchTorque", "winchRunning", "winchFault", "encoderFault",
            "winchState", "winchUp", "winchDown", "encoderCount", "axisRunSeconds",
            "motorEnableFaultCode", "motorRunningFaultCode");
    private boolean enabled;
    private long workerIntervalMs = 50;
    private int queueCapacity = 256;
    private String evidenceDirectory;
    private boolean databaseConfiguration;
    private volatile Map<String, Device> appliedDatabaseDevices = Map.of();
    private record AppliedMapping(String source, long version) {}
    @lombok.Getter(lombok.AccessLevel.NONE)
    private final java.util.concurrent.ConcurrentMap<AppliedMapping, Device> captureMappings = new java.util.concurrent.ConcurrentHashMap<>();
    private List<Device> devices = new ArrayList<>();

    /** 总开关和设备开关同时开启时，才提供连接配置。 */
    public Optional<Device> activeDevice(String deviceId) {
        if (!enabled) return Optional.empty();
        if (databaseConfiguration) return Optional.ofNullable(appliedDatabaseDevices.get(deviceId));
        return devices.stream().filter(d -> d.enabled && Objects.equals(d.id, deviceId)).findFirst();
    }

    public void setAppliedDatabaseDevices(Map<String, Device> devices) {
        devices.forEach(this::retainCaptureMapping);
        appliedDatabaseDevices=Map.copyOf(devices);
    }

    /** 保存历史换算定义，不改变网络采集正在使用的点表。 */
    public void retainCaptureMapping(String source, Device device) {
        if (device.getConfigurationVersion() != null)
            captureMappings.putIfAbsent(new AppliedMapping(source, device.getConfigurationVersion()), device);
    }

    /** 已入队的批次使用采集时的已采用定义。 */
    public Optional<Device> captureMapping(String source, Long version) {
        if (version==null) return activeDevice(source);
        if (databaseConfiguration) return Optional.ofNullable(captureMappings.get(new AppliedMapping(source,version)));
        return activeDevice(source).filter(device->version.equals(device.getConfigurationVersion()));
    }

    /** 启动前校验连接范围、标定值、读点归属和可写参数映射。 */
    public void validate() {
        if(enabled&&devices.isEmpty())throw new IllegalArgumentException("已启用PLC但devices为空，请核对项目工作目录及field-config/plc.yml导入配置");
        if (workerIntervalMs < 10 || queueCapacity < 1 || queueCapacity > 4096 || devices.size() > 64)
            throw new IllegalArgumentException("PLC 工作周期、队列容量或设备数量无效");
        Set<String> ids = new HashSet<>();
        for (Device d : devices) {
            if (!d.enabled) continue;
            d.collectionPolicy();
            if (d.confirmEmergencyStopped) {
                var feedback = d.points.stream().filter(p -> p.enabled && "emergency".equals(p.field)).findFirst();
                if (feedback.isEmpty() || d.emergencyStopSlots == null || d.emergencyStopSlots.isEmpty()
                        || d.emergencyStopSlots.stream().anyMatch(slot -> slot == null || slot < 1 || slot > 4)
                        || d.emergencyStop != null && feedback.get().functionCode == 1
                            && Objects.equals(feedback.get().address, d.emergencyStop.address)
                        || d.emergencyStopSlots.stream().anyMatch(slot ->
                            List.of("winchUp", "winchDown").stream().anyMatch(field -> d.points.stream()
                                .noneMatch(p -> p.enabled && p.index == slot && field.equals(p.field))))) {
                    throw new IllegalArgumentException("急停确认需要独立反馈点和已确认的停止槽位，不能复用急停写位");
                }
            }

            if(d.encoderReferenceHeight==null||d.verifiedLowestHeight==null||d.motorForceDivisor==null||d.motorForceDivisor.signum()<=0)
                throw new IllegalArgumentException("编码器标定高度不能为空，转矩力除数必须大于0");
            if(d.historyJumpAbsoluteKg==null||d.historyJumpAbsoluteKg.signum()<0||d.historyJumpRelative==null
                    ||d.historyJumpRelative.signum()<0||d.historyJumpRelative.compareTo(BigDecimal.ONE)>0)
                throw new IllegalArgumentException("历史区间波动阈值须为非负公斤数和0至1之间的比例");
            if (blank(d.id) || !ids.add(d.id)
                    || blank(d.host) || d.port < 1 || d.port > 65535 || d.unitId < 0 || d.unitId > 255
                    || d.pollIntervalMs < 50 || d.timeoutMs < 50 || d.timeoutMs > 10000
                    || d.maxReadRegisters < 1 || d.maxReadRegisters > 125
                    || d.maxWriteRegisters < 1 || d.maxWriteRegisters > 123)
                throw new IllegalArgumentException("PLC 连接或归属配置无效");
            Set<String> points = new HashSet<>(), fields = new HashSet<>();
            if(d.heightMin!=null&&d.heightMax!=null&&d.heightMin.compareTo(d.heightMax)>=0)
                throw new IllegalArgumentException("统一最低高度须小于最高高度");
            if(d.tankHeight==null||d.tankHeight.signum()<=0||d.heightMax!=null&&d.heightMax.compareTo(d.tankHeight)>0)
                throw new IllegalArgumentException("罐体高度须大于0且不低于部件运行最高高度");
            // 上下标定按 1 至 4 号设备保存，原值必须能由 DINT 表示。
            if(d.encoderBottomCounts==null||d.encoderBottomCounts.entrySet().stream().anyMatch(e->e.getKey()==null||e.getKey()<1||e.getKey()>4||e.getValue()==null
                    ||e.getValue().scale()>0&&e.getValue().stripTrailingZeros().scale()>0||e.getValue().compareTo(BigDecimal.valueOf(Integer.MIN_VALUE))<0||e.getValue().compareTo(BigDecimal.valueOf(Integer.MAX_VALUE))>0))
                throw new IllegalArgumentException("底部编码器值须对应1至4号动力设备的DINT计数");
            if(d.encoderTopCounts==null||d.encoderTopCounts.entrySet().stream().anyMatch(e->e.getKey()==null||e.getKey()<1||e.getKey()>4||e.getValue()==null
                    ||e.getValue().stripTrailingZeros().scale()>0||e.getValue().compareTo(BigDecimal.valueOf(Integer.MIN_VALUE))<0||e.getValue().compareTo(BigDecimal.valueOf(Integer.MAX_VALUE))>0))
                throw new IllegalArgumentException("顶部编码器值须对应1至4号动力设备的DINT计数");
            if (d.verifiedLowestEncoderCounts == null || d.verifiedLowestEncoderCounts.entrySet().stream().anyMatch(e ->
                    e.getKey() == null || e.getKey() < 1 || e.getKey() > 4 || e.getValue() == null
                            || e.getValue().signum() == 0 || e.getValue().stripTrailingZeros().scale() > 0
                            || e.getValue().compareTo(BigDecimal.valueOf(Integer.MIN_VALUE)) < 0
                            || e.getValue().compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0))
                throw new IllegalArgumentException("已验证最低位计数须对应动力设备实际非零DINT读数");
            Map<Integer, String> winches = new HashMap<>();
            Set<String> ropes = new HashSet<>(), sensors = new HashSet<>();
            // 同一设备内点位标识与业务字段槽位均需唯一。
            for (Point p : d.points) {
                if (!p.enabled) continue;
                validatePoint(p, false);
                if (p.functionCode >= 3 && p.dataType.words() > d.maxReadRegisters)
                    throw new IllegalArgumentException("PLC 单个测点超过设备读取寄存器上限");
                if (blank(p.id) || !points.add(p.id) || (!blank(p.field) && !fields.add(p.field + "/" + p.index)))
                    throw new IllegalArgumentException("PLC 测点或业务字段重复");
                // 系统字段单槽位，绞机字段四槽位，拉力字段八槽位。
                int count = switch (p.field == null ? "" : p.field) {
                    case "ropeTension" -> 8;
                    default -> WINCH_FIELDS.contains(p.field == null ? "" : p.field) ? 4 : 1;
                };
                if (p.index < 1 || p.index > count) throw new IllegalArgumentException("PLC 业务测点槽位无效");
                String unit = switch (p.field == null ? "" : p.field) {
                    case "ropeTension", "winchTorque" -> "kg";
                    case "winchSpeed", "groupSpeed" -> "m/min";
                    case "winchHeight", "ringHeight" -> "m";
                    default -> "";
                };
                if (!unit.isEmpty() && !unit.equals(p.unit)) throw new IllegalArgumentException("测点业务单位未确认");
                if ("operationMode".equals(p.field) && (p.scale.compareTo(BigDecimal.ONE) != 0 || p.offset.signum() != 0
                        || p.invalidValue != null && (p.invalidValue.signum() == 0 || p.invalidValue.compareTo(BigDecimal.ONE) == 0)))
                    throw new IllegalArgumentException("现场模式必须保留本批原始0/1反馈");
                if (isWinchField(p.field)
                        && blank(p.winchId)) throw new IllegalArgumentException("本机测点缺少统一业务编号");
                if ("ropeTension".equals(p.field) && blank(p.ropeId) && !blank(p.sensorId)) p.ropeId = p.sensorId;
                if ("ropeTension".equals(p.field) && (blank(p.sensorId) || blank(p.winchId)))
                    throw new IllegalArgumentException("索测点缺少统一业务编号");
                if ("ropeTension".equals(p.field) && (!ropes.add(p.ropeId) || !sensors.add(p.sensorId)))
                    throw new IllegalArgumentException("不同索槽位不能复用同一索或传感器编号");
                // 同一绞机槽位的方向、转矩及两根绳索必须指向同一绞机编号。
                if ("ropeTension".equals(p.field) || isWinchField(p.field)) {
                    int slot = "ropeTension".equals(p.field) ? (p.index - 1) / 2 + 1 : p.index;
                    String previous = winches.putIfAbsent(slot, p.winchId);
                    if (previous != null && !previous.equals(p.winchId))
                        throw new IllegalArgumentException("同一绞机槽位的测点归属不一致");
                }
            }
            if (d.points.stream().anyMatch(p -> p.enabled && "settingsTopDwellRaw".equals(p.field)
                    && !com.company.project.domain.bo.plc.PlcSettingsCodec.durationEncoding(p.encoding)))
                throw new IllegalArgumentException("顶部停留读点需要明确时间单位");
            if (d.operationModeCoversForceBatch && !fields.contains("operationMode/1"))
                throw new IllegalArgumentException("确认模式覆盖拉力批次前须配置有效模式读点");
            if (new HashSet<>(winches.values()).size() != winches.size())
                throw new IllegalArgumentException("不同绞机槽位不能复用同一业务编号");
            if (d.emergencyStop != null && d.emergencyStop.enabled) validatePoint(d.emergencyStop, true);
            if (d.parameterCommit != null && d.parameterCommit.enabled) validatePoint(d.parameterCommit, true);
            // 业务参数的每个分量均须配置唯一写点和明确的值编码。
            Set<String> parameters = new HashSet<>();
            for (Point p : d.parameters) if (p.enabled) {
                validatePoint(p, true);
                if (p.functionCode == 16 && p.dataType.words() > d.maxWriteRegisters)
                    throw new IllegalArgumentException("PLC 单个参数超过设备写入寄存器上限");
                if ((!Set.of("startTime", "intervalSeconds", "groupSpeedMetersPerMinute", "topDwellSeconds").contains(p.field)
                        && !com.company.project.domain.bo.plc.PlcParameterMapping.isWriteField(p.field))
                        || !parameters.add(p.field) || blank(p.encoding)
                        || "topDwellSeconds".equals(p.field)
                           && !com.company.project.domain.bo.plc.PlcSettingsCodec.durationEncoding(p.encoding))
                    throw new IllegalArgumentException("运行参数映射或编码无效");
            }
            com.company.project.domain.bo.plc.PlcParameterMapping.validate(d);
        }
    }

    /** 核对零基地址、字宽、字序、倍率及读写功能码与数据类型的组合。 */
    public static void validatePoint(Point p, boolean write) {
        if (p.address == null || p.address < 0 || p.address > 65535 || p.dataType == null
                || p.byteOrder == null || p.scale == null || p.scale.signum() <= 0 || p.offset == null
                || p.address + p.dataType.words() > 65536)
            throw new IllegalArgumentException("PLC 点位地址、类型、字序或倍率未确认："+(blank(p.symbol)?p.id:p.symbol));
        // Y 区采用八进制编号，仅核对读取映射，不能把 Y10 当成十进制偏移 10。
        if (!write && p.symbol!=null && p.symbol.strip().matches("(?i)Y[0-9]+")) {
            String suffix=p.symbol.strip().substring(1);
            if (!suffix.matches("[01]?[0-7]{1,3}") || p.address!=0xFC00+Integer.parseInt(suffix,8)
                    || p.functionCode!=1 || p.dataType!=DataType.BOOLEAN)
                throw new IllegalArgumentException("Y 输出点应为八进制 Y0～Y1777，起址 64512，功能码 01："+p.symbol);
        }
        if (write) {
            if (p.functionCode != 5 && p.functionCode != 6 && p.functionCode != 16)
                throw new IllegalArgumentException("不支持的 PLC 写功能码");
            if ((p.functionCode == 5 && p.dataType != DataType.BOOLEAN)
                    || (p.functionCode == 6 && p.dataType.words() != 1)
                    || (p.functionCode != 5 && p.dataType == DataType.BOOLEAN))
                throw new IllegalArgumentException("PLC 写功能码与类型不一致");
        } else if (p.functionCode < 1 || p.functionCode > 4
                || ((p.functionCode <= 2) && p.dataType != DataType.BOOLEAN)) {
            throw new IllegalArgumentException("不支持的 PLC 读点配置");
        }
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }
    private static boolean isWinchField(String field) {
        return field != null && (field.startsWith("winch") || WINCH_FIELDS.contains(field));
    }

    @Data
    public static class Device {
        /** 每路每上行区间只选一笔；偏离参考值同时达到绝对值和比例时取变化最大点，否则取最接近区间终点的有效样本。 */
        private BigDecimal historyJumpAbsoluteKg=new BigDecimal("5");
        private BigDecimal historyJumpRelative=new BigDecimal("0.05");
        private String id;
        private boolean enabled;
        private boolean writesEnabled;
        /** 仅明确配置后，才以急停位有效且八路方向位为0确认已停止。 */
        private boolean confirmEmergencyStopped;
        private List<Integer> emergencyStopSlots = List.of();
        private String host;
        private int port = 502;

        public boolean targetsLabSimulator() {
            String target = host == null ? "" : host.trim();
            return "plc-simulator".equalsIgnoreCase(target)
                    || port == 1502 && ("localhost".equalsIgnoreCase(target) || "127.0.0.1".equals(target));
        }
        private int unitId = 1;
        private long pollIntervalMs = 500;
        private int timeoutMs = 1000;
        private Long runtimeIntervalMs;
        private long alarmIntervalMs = 100;
        private long controlIdleIntervalMs = 5000;
        private long controlVerifyIntervalMs = 100;
        private Integer requestTimeoutMs;
        public com.company.project.domain.bo.plc.PlcCollectionPolicy collectionPolicy() {
            return new com.company.project.domain.bo.plc.PlcCollectionPolicy(
                    runtimeIntervalMs == null ? pollIntervalMs : runtimeIntervalMs,
                    alarmIntervalMs, controlIdleIntervalMs, controlVerifyIntervalMs,
                    requestTimeoutMs == null ? timeoutMs : requestTimeoutMs);
        }
        /** 信捷文档规定单次寄存器读写最多120个；其他设备可按实际能力分别配置。 */
        private int maxReadRegisters = 120;
        private int maxWriteRegisters = 120;
        /** 必须人工核对，不能根据进程重启时间生成配置版本。 */
        private Long configurationVersion;
        /** 每台独立实测底部计数；未填写时不把首次读数或零冒充标定值。 */
        private Map<Integer, BigDecimal> encoderBottomCounts = new HashMap<>();
        /** 现场确认的标定位置计数，与卷筒分层起算位置可不同。 */
        private Map<Integer, BigDecimal> verifiedLowestEncoderCounts = new HashMap<>();
        /** 上述原码对应的高度（米）。旧点表按当时的 1 米标定回放。 */
        private BigDecimal verifiedLowestHeight = BigDecimal.ONE;
        /** 仅在现场确认读取组对应关系后启用；缺读仍不能当作本批模式。 */
        private boolean operationModeCoversForceBatch;
        /** 底部标定计数对应的实际高度，单位m；现场当前标定位置为1m。 */
        private BigDecimal encoderReferenceHeight = BigDecimal.ZERO;
        /** 伺服电机等效拉力在原公式结果上再除以此数；现场已确认为100。 */
        private BigDecimal motorForceDivisor = BigDecimal.ONE;
        /** 每台独立实测最高位置计数，仅作标定事实，不替代PLC限位或自动截断高度。 */
        private Map<Integer, BigDecimal> encoderTopCounts = new HashMap<>();
        private BigDecimal heightMin;
        private BigDecimal heightMax;
        /** 罐体物理高度，与清理部件允许移动的heightMin/heightMax分开。 */
        private BigDecimal tankHeight = new BigDecimal("30");
        private List<Point> points = new ArrayList<>();
        private Point emergencyStop;
        /** 参数寄存器全部写入并再次核对现场状态后，单独触发的提交点。 */
        private Point parameterCommit;
        private List<Point> parameters = new ArrayList<>();
    }

    @Data
    public static class Point {
        private boolean enabled;
        private String id;
        private String symbol;
        /** Modbus报文零基地址。按用户给定D/M映射填写标签编号，不包含40001或1的引用地址偏移。 */
        private Integer address;
        private int functionCode = 3;
        private DataType dataType;
        private ByteOrder byteOrder = ByteOrder.ABCD;
        private BigDecimal scale = BigDecimal.ONE;
        private BigDecimal offset = BigDecimal.ZERO;
        private BigDecimal invalidValue;
        private String field;
        private int index = 1;
        private String unit;
        private String rawUnit;
        private String ropeId;
        private String sensorId;
        private String winchId;
        private BigDecimal activeValue = BigDecimal.ONE;
        private BigDecimal value;
        private String encoding;
        private com.company.project.domain.bo.plc.PlcAcquisition.Group readGroup;
        private com.company.project.domain.bo.plc.PlcReadGroup readGroupKey;
        private com.company.project.domain.bo.plc.PlcPointEvidence.LogMode logMode;
    }

    public enum DataType {
        BOOLEAN, INT16, UINT16, INT32, UINT32, FLOAT32, FLOAT64;
        public int words() { return switch (this) { case INT32, UINT32, FLOAT32 -> 2; case FLOAT64 -> 4; default -> 1; }; }
    }
    public enum ByteOrder { ABCD, BADC, CDAB, DCBA }
}
