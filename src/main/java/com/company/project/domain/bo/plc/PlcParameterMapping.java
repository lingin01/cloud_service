package com.company.project.domain.bo.plc;

import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.config.PlcAccessProperties.DataType;
import com.company.project.config.PlcAccessProperties.Point;
import com.company.project.domain.bo.CleaningSettingsBo;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalTime;
import java.util.*;

/** 新版现场柜整数分量、写入清单和可序列化的整组读回证据。 */
public final class PlcParameterMapping {
    private PlcParameterMapping() {}

    private enum Part {
        START_HOUR("startHour", "settingsStartHour", 100, 105, "h", "启动小时", 23),
        START_MINUTE("startMinute", "settingsStartMinute", 101, 106, "min", "启动分钟", 59),
        INTERVAL_HOUR("intervalHour", "settingsIntervalHour", 102, 108, "h", "间隔小时", 168),
        INTERVAL_MINUTE("intervalMinute", "settingsIntervalMinute", 103, 109, "min", "间隔分钟", 59),
        SPEED("settingSpeed", "settingsSpeed", 104, 110, "m/min", "上行速度", 10),
        DOWN_SPEED("settingDownSpeed", "settingsDownSpeed", 90, 91, "m/min", "下行速度", 10),
        DWELL_HOUR("topDwellHour", "settingsTopDwellHour", 113, 111, "h", "顶部停留小时", 546),
        DWELL_MINUTE("topDwellMinute", "settingsTopDwellMinute", 114, 112, "min", "顶部停留分钟", 59);

        final String writeField, readField, unit, label;
        final int write, read, max;
        Part(String writeField,String readField,int write,int read,String unit,String label,int max) {
            this.writeField=writeField;this.readField=readField;this.write=write;this.read=read;
            this.unit=unit;this.label=label;this.max=max;
        }
        boolean valid(int value) { return value>= (this==SPEED || this==DOWN_SPEED ? 1 : 0) && value<=max; }
    }

    public static boolean requiresIntegerLayout(Device device) { return "plc-001".equals(device.getId()); }
    public static boolean isInteger(Device device) {
        return device.getParameters().stream().anyMatch(p -> isWriteField(p.getField()))
                || device.getPoints().stream().anyMatch(p -> !"settingsSpeed".equals(p.getField()) && isReadField(p.getField()));
    }
    public static boolean isReadField(String field) {
        return Arrays.stream(Part.values()).anyMatch(part -> part.readField.equals(field));
    }
    public static boolean isPreviousOrCurrentReadField(String field) {
        return isReadField(field) || field!=null && Set.of("settingsStartTimeRaw", "settingsIntervalRaw",
                "settingsTopDwellRaw", "settingsStartSecond").contains(field);
    }
    public static boolean isWriteField(String field) {
        return field!=null && Arrays.stream(Part.values()).anyMatch(part -> field.equals(part.writeField));
    }
    public static boolean hasFullReadGroup(Set<String> fields) {
        return Arrays.stream(Part.values()).allMatch(part -> fields.contains(part.readField));
    }
    public static BigDecimal validReadValue(String field,BigDecimal value) {
        if (value==null) return null;
        for (var part:Part.values()) if (part.readField.equals(field)) {
            try { return part.valid(value.intValueExact())?value:null; }
            catch (ArithmeticException invalid) { return null; }
        }
        return value;
    }
    public static boolean readable(Device device) {
        var fields=new HashSet<String>();
        device.getPoints().stream().filter(Point::isEnabled).forEach(p->fields.add(p.getField()));
        return hasFullReadGroup(fields);
    }
    public static boolean writable(Device device) {
        return readable(device) && Arrays.stream(Part.values()).allMatch(part -> writeEnabled(device, part))
                && device.getPoints().stream().filter(Point::isEnabled).map(Point::getField).filter(Objects::nonNull)
                        .collect(java.util.stream.Collectors.toSet()).containsAll(SCHEDULE_FIELDS)
                && validCommitPoint(device.getParameterCommit()) && device.getParameterCommit().isEnabled();
    }

    public static boolean baseWritable(Device device) {
        return writable(device);
    }

    public static final Set<String> SCHEDULE_FIELDS = Set.of("nextStartHour", "nextStartMinute");

    public static boolean scheduleReadable(Device device) {
        var mapped = device.getPoints().stream()
                .filter(p -> p.isEnabled() && p.getReadGroupKey() == PlcReadGroup.RUN_STATE
                        && p.getIndex() == 1 && p.getFunctionCode() == 3 && p.getDataType() == DataType.INT16
                        && ("nextStartHour".equals(p.getField()) && Objects.equals(p.getAddress(), 20)
                        || "nextStartMinute".equals(p.getField()) && Objects.equals(p.getAddress(), 21)))
                .map(Point::getField).collect(java.util.stream.Collectors.toSet());
        return mapped.containsAll(SCHEDULE_FIELDS);
    }

    /** 旧正式版本可用于读数和升级，不能据此构造整组下发。 */
    public static boolean legacyInteger(Device device) {
        return device.getParameterCommit() == null
                && device.getPoints().stream().anyMatch(p -> "settingsStartSecond".equals(p.getField()))
                && device.getPoints().stream().noneMatch(p -> Part.DOWN_SPEED.readField.equals(p.getField()))
                && device.getParameters().stream().noneMatch(p -> Part.DOWN_SPEED.writeField.equals(p.getField()));
    }

    private static boolean validCommitPoint(Point p) {
        return p!=null && Objects.equals(p.getAddress(),20) && "M20".equalsIgnoreCase(p.getSymbol())
                && p.getFunctionCode()==5 && p.getDataType()==DataType.BOOLEAN && p.getByteOrder()!=null && p.getValue()!=null
                && p.getValue().compareTo(BigDecimal.ONE)==0 && p.getScale()!=null
                && p.getScale().compareTo(BigDecimal.ONE)==0 && p.getOffset()!=null && p.getOffset().signum()==0;
    }

    public static PlcOperationBo.Write commitWrite(Device device) {
        if (!writable(device)) throw new IllegalArgumentException("参数写点或 M20 提交点尚未就绪");
        return new PlcOperationBo.Write(5, device.getParameterCommit().getAddress(), List.of(), true);
    }

    private static boolean writeEnabled(Device device, Part part) {
        return device.getParameters().stream().anyMatch(point -> point.isEnabled() && part.writeField.equals(point.getField())
                && Objects.equals(point.getAddress(), part.write));
    }

    public static void validate(Device device) {
        if (!isInteger(device)) return;
        boolean legacy = legacyInteger(device);
        var reads=device.getPoints().stream().filter(p -> isReadField(p.getField())).toList();
        var writes=device.getParameters();
        if (reads.size()!=(legacy ? 7 : 8) || writes.stream().anyMatch(point -> !isWriteField(point.getField()))
                || device.getMaxReadRegisters()<2 || device.getPoints().stream().anyMatch(p ->
                Set.of("settingsStartTimeRaw","settingsIntervalRaw","settingsTopDwellRaw").contains(Objects.toString(p.getField(),""))))
            throw new IllegalArgumentException("整数运行参数须配置八个读分量和已定义的写分量");
        for (var part:Part.values()) {
            if (legacy && part==Part.DOWN_SPEED) continue;
            checkPoint(reads,part.readField,part.read,3,part.unit,PlcReadGroup.RUN_PARAMETERS);
            if (!legacy || part.write<=104 || writes.stream().anyMatch(p -> part.writeField.equals(p.getField())))
                checkPoint(writes,part.writeField,part.write,6,part.unit,null);
        }
        if (legacy) {
            checkPoint(device.getPoints(),"settingsStartSecond",107,3,"s",PlcReadGroup.RUN_PARAMETERS);
            return;
        }
        if (device.getPoints().stream().anyMatch(p -> "settingsStartSecond".equals(p.getField())))
            throw new IllegalArgumentException("新版运行参数点表须移除 D107 启动秒");
        for (var point : device.getPoints()) {
            if (isReadField(point.getField()) || point.getField()!=null && SCHEDULE_FIELDS.contains(point.getField())) continue;
            if (overlapsParameterRegisters(point) && !readOnlyParameterEvent(point))
                throw new IllegalArgumentException("点位 "+point.getId()+" 与排程或运行参数专用寄存器重叠");
        }
        checkPoint(device.getPoints(),"nextStartHour",20,3,"h",PlcReadGroup.RUN_STATE);
        checkPoint(device.getPoints(),"nextStartMinute",21,3,"min",PlcReadGroup.RUN_STATE);
        if (!validCommitPoint(device.getParameterCommit()))
            throw new IllegalArgumentException("服务器参数提交点须为 M20、功能码 05、布尔值 1");
        if (device.getEmergencyStop()!=null && device.getEmergencyStop().isEnabled()
                && Objects.equals(device.getEmergencyStop().getAddress(),20))
            throw new IllegalArgumentException("参数提交点不能与急停写点重叠");
        if (reads.stream().anyMatch(Point::isEnabled) && !readable(device)
                || (writes.stream().anyMatch(Point::isEnabled) || device.getParameterCommit().isEnabled()) && !writable(device))
            throw new IllegalArgumentException("运行参数读点与写点须按整组启用");
    }

    // 只允许独立日志组原样读取单个参数写寄存器。整组参数读回和下发仍使用原映射。
    private static boolean readOnlyParameterEvent(Point p) {
        String symbol="D"+p.getAddress();
        return p.getFunctionCode()==3 && p.getDataType()==DataType.INT16 && p.getIndex()==1
                && symbol.equals(p.getSymbol()) && ("fieldEvent_"+symbol).equals(p.getField())
                && p.getReadGroupKey()==PlcReadGroup.FAULT_STATUS && p.getLogMode()==PlcPointEvidence.LogMode.CHANGE
                && p.getScale()!=null && p.getScale().compareTo(BigDecimal.ONE)==0
                && p.getOffset()!=null && p.getOffset().signum()==0 && p.getInvalidValue()==null
                && Arrays.stream(Part.values()).anyMatch(part -> Objects.equals(p.getAddress(),part.write));
    }

    private static boolean overlapsParameterRegisters(Point point) {
        if (point.getFunctionCode()!=3 || point.getAddress()==null || point.getDataType()==null) return false;
        int start=point.getAddress(), end=start+point.getDataType().words()-1;
        return start<=21 && end>=20 || Arrays.stream(Part.values()).anyMatch(part ->
                start<=part.read && part.read<=end || start<=part.write && part.write<=end);
    }

    private static void checkPoint(List<Point> points,String field,int address,int function,String unit,PlcReadGroup group) {
        var matches=points.stream().filter(p -> field.equals(p.getField())).toList();
        if (matches.size()!=1) throw new IllegalArgumentException("缺少或重复配置 D"+address+" 分量 "+field);
        var p=matches.get(0);
        if (!Objects.equals(p.getAddress(),address) || !("D"+address).equalsIgnoreCase(p.getSymbol())
                || p.getFunctionCode()!=function || p.getIndex()!=1
                || p.getDataType()!=com.company.project.config.PlcAccessProperties.DataType.INT16
                || p.getScale()==null || p.getScale().compareTo(BigDecimal.ONE)!=0 || p.getOffset()==null || p.getOffset().signum()!=0
                || !"IDENTITY".equals(p.getEncoding()) || !unit.equals(p.getUnit()) || p.getInvalidValue()!=null
                || group!=null && p.getReadGroupKey()!=group)
            throw new IllegalArgumentException("运行参数 D"+address+" 的地址、类型、功能码、倍率或单位不符合整数映射");
    }

    public static List<PlcOperationBo.Write> writes(CleaningSettingsBo settings) {
        long interval=settings.intervalSeconds();
        Integer dwell=settings.topDwellSeconds();
        if (interval<60 || interval%60!=0 || interval>CleaningSettingsBo.MAX_INTERVAL_MINUTES*60L
                || dwell==null || dwell<60 || dwell%60!=0 || dwell/60>32767
                || settings.startTime().getSecond()!=0 || settings.startTime().getNano()!=0)
            throw new IllegalArgumentException("运行参数时间须使用有效的整数分钟");
        if (settings.groupSpeedMetersPerMinute()==null || settings.downSpeedMetersPerMinute()==null)
            throw new IllegalArgumentException("上行和下行设定速度均须明确");
        var minutes=interval/60;
        var values=new LinkedHashMap<Part,Integer>();
        values.put(Part.START_HOUR,settings.startTime().getHour());
        values.put(Part.START_MINUTE,settings.startTime().getMinute());
        values.put(Part.INTERVAL_HOUR,(int)(minutes/60));
        values.put(Part.INTERVAL_MINUTE,(int)(minutes%60));
        values.put(Part.SPEED,settings.groupSpeedMetersPerMinute().intValueExact());
        values.put(Part.DOWN_SPEED,settings.downSpeedMetersPerMinute().intValueExact());
        values.put(Part.DWELL_HOUR,dwell/3600);
        values.put(Part.DWELL_MINUTE,dwell/60%60);
        return values.entrySet().stream().map(e->{
            if (!e.getKey().valid(e.getValue())) throw new IllegalArgumentException("运行参数分量超出范围");
            return new PlcOperationBo.Write(6,e.getKey().write,List.of(e.getValue()),null);
        }).toList();
    }

    public record WriteEvidence(Long mappingVersion,Long policyVersion,String session,List<PlcOperationBo.Write> writes) {
        public WriteEvidence { writes=List.copyOf(writes); }
        private boolean includesDownSpeed() {
            return writes.stream().anyMatch(write -> write.address()==Part.DOWN_SPEED.write);
        }
    }
    public record Reading(int address,String field,BigDecimal rawValue,Integer value,Instant observedAt,String quality) {}
    public record Feedback(String source,String requestId,Long mappingVersion,Long policyVersion,String session,
                           Instant sampledAt,List<Reading> readings,String quality) {
        public Feedback { readings=List.copyOf(readings); }
        public boolean belongsTo(String sourceId,String request,WriteEvidence expected,Instant completedAt,Instant expiresAt) {
            if (expected.includesDownSpeed() && (requestId==null || !requestId.equals(request)
                    || session==null || session.isBlank() || !session.equals(expected.session()))) return false;
            return sourceId.equals(source) && session!=null && expected.mappingVersion()!=null
                    && Objects.equals(mappingVersion,expected.mappingVersion()) && Objects.equals(policyVersion,expected.policyVersion())
                    && (requestId==null || request.equals(requestId) && Objects.equals(session,expected.session()))
                    && sampledAt.isAfter(completedAt) && sampledAt.isBefore(expiresAt);
        }
        public List<String> differences(WriteEvidence expected,Instant completedAt) {
            var values=new ArrayList<String>();
            boolean fullSettings = expected.includesDownSpeed();
            if (fullSettings && quality!=null) values.add("整组采集质量异常（"+quality+"）");
            for (var part:Part.values()) for (var write:expected.writes()) if (write.address()==part.write) {
                var matching=readings.stream().filter(p->p.address()==part.read).toList();
                var result=matching.size()==1 ? matching.get(0) : null;
                int wanted=write.registers().get(0);
                if (result!=null && result.value()!=null && fullSettings
                        && (!part.readField.equals(result.field()) || !"GOOD".equals(result.quality()))) {
                    values.add(part.label+"（D"+part.read+"）读回字段或质量无效");
                    continue;
                }
                if (result==null || result.value()==null || result.observedAt()==null || !result.observedAt().isAfter(completedAt)
                        || result.observedAt().isAfter(sampledAt) || result.value()!=wanted)
                    values.add(part.label+"（D"+part.read+"）期望 "+wanted+"，现场读回 "+
                            (result==null || result.rawValue()==null?"无有效值":result.rawValue().toPlainString()+
                                    (result.value()==null?"（"+result.quality()+"）":""))+("m/min".equals(part.unit)?" 米/分":""));
            }
            return values;
        }
    }

    public static Feedback feedback(PlcDeviceSnapshotBo snapshot) {
        var points=new HashMap<String,PlcDeviceSnapshotBo.Point>();
        snapshot.points().stream().filter(p->p.index()==1).forEach(p->points.put(p.field(),p));
        var readings=Arrays.stream(Part.values()).map(part->{
            var p=points.get(part.readField);
            if (p==null) return new Reading(part.read,part.readField,null,null,null,"MISSING");
            BigDecimal raw=p.rawValue()==null?p.value():p.rawValue();
            Integer value=null;
            if (snapshot.online() && p.valid() && validReadValue(part.readField,raw)!=null) value=raw.intValueExact();
            return new Reading(part.read,part.readField,raw,value,p.observedAt(),value==null?"INVALID":"GOOD");
        }).toList();
        var acq=snapshot.acquisition();
        return new Feedback(snapshot.deviceId(),acq.requestId(),acq.mappingVersion(),acq.policyVersion(),acq.sessionId(),
                snapshot.sampledAt(),readings,acq.qualityReason());
    }

    private static Integer value(Feedback feedback,Part part) {
        return feedback.readings().stream().filter(r->r.address()==part.read && r.value()!=null)
                .map(Reading::value).findFirst().orElse(null);
    }
    public static Integer dwell(Feedback feedback) {
        var hour=value(feedback,Part.DWELL_HOUR);var minute=value(feedback,Part.DWELL_MINUTE);
        if (hour==null || minute==null || hour*60+minute>32767) return null;
        return (hour*60+minute)*60;
    }
    public static Optional<CleaningSettingsBo> decode(Feedback feedback) {
        return observation(feedback).filter(CleaningSettingsBo::hasCoreValues);
    }

    public static Optional<CleaningSettingsBo> observation(Feedback feedback) {
        var hour=value(feedback,Part.START_HOUR);var minute=value(feedback,Part.START_MINUTE);
        var speed=value(feedback,Part.SPEED);var downSpeed=value(feedback,Part.DOWN_SPEED);
        var intervalHour=value(feedback,Part.INTERVAL_HOUR);var intervalMinute=value(feedback,Part.INTERVAL_MINUTE);
        var start = hour == null || minute == null ? null : LocalTime.of(hour, minute);
        Long interval = intervalHour == null || intervalMinute == null ? null : intervalHour * 3600L + intervalMinute * 60L;
        if (interval != null && (interval < 60 || interval > CleaningSettingsBo.MAX_INTERVAL_MINUTES * 60L)) interval = null;
        var dwell = dwell(feedback);
        if (start == null && interval == null && speed == null && dwell == null && downSpeed == null) return Optional.empty();
        return Optional.of(new CleaningSettingsBo(start, interval, speed == null ? null : BigDecimal.valueOf(speed), dwell,
                downSpeed == null ? null : BigDecimal.valueOf(downSpeed)));
    }
}
