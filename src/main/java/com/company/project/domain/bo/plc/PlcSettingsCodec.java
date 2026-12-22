package com.company.project.domain.bo.plc;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.CleaningSettingsBo;
import java.math.BigDecimal;
import java.time.LocalTime;
import java.util.*;

/** 页面参数与PLC单位换算；写入和读回的编码分别配置，共用转换实现。 */
public final class PlcSettingsCodec {
    private static final String TOP_DWELL_READ_FIELD = "settingsTopDwellRaw";
    private static final String MINUTE_TOP_DWELL_SOURCE = "plc-001";

    private PlcSettingsCodec() { }
    /** 读取点位要求的编码。当天秒数、间隔分钟等转换在下发时按配置执行。 */
    public static BigDecimal encode(String field,String encoding,CleaningSettingsBo value) {
        return switch(field) {
            case "startTime" -> switch(encoding) {
                case "SECONDS_OF_DAY" -> BigDecimal.valueOf(value.startTime().toSecondOfDay());
                case "MINUTES_OF_DAY" -> BigDecimal.valueOf(value.startTime().getHour()*60L+value.startTime().getMinute());
                case "HHMM" -> BigDecimal.valueOf(value.startTime().getHour()*100L+value.startTime().getMinute());
                default -> throw new IllegalArgumentException("PLC启动时间编码未配置");
            };
            case "intervalSeconds" -> switch(encoding) {
                case "MINUTES" -> BigDecimal.valueOf(value.intervalSeconds()).divide(BigDecimal.valueOf(60));
                case "SECONDS" -> BigDecimal.valueOf(value.intervalSeconds());
                case "MILLISECONDS" -> BigDecimal.valueOf(value.intervalSeconds()).multiply(BigDecimal.valueOf(1000));
                default -> throw new IllegalArgumentException("PLC间隔编码未配置");
            };
            case "topDwellSeconds" -> switch (encoding) {
                case "SECONDS" -> BigDecimal.valueOf(value.topDwellSeconds());
                case "MINUTES" -> {
                    int seconds = value.topDwellSeconds();
                    if (seconds % 60 != 0) throw new IllegalArgumentException("顶部停留须为整数分钟");
                    yield BigDecimal.valueOf(seconds / 60);
                }
                case "MILLISECONDS" -> BigDecimal.valueOf(value.topDwellSeconds()).multiply(BigDecimal.valueOf(1000));
                default -> throw new IllegalArgumentException("PLC顶部停留编码未配置");
            };
            case "groupSpeedMetersPerMinute" -> {
                if(!"IDENTITY".equals(encoding))throw new IllegalArgumentException("PLC速度编码未配置");
                yield value.groupSpeedMetersPerMinute();
            }
            default -> throw new IllegalArgumentException("PLC参数字段不支持");
        };
    }
    /** 从同批在线快照读取三项现场参数，统一还原为业务时间、间隔秒数和速度。 */
    public static Optional<CleaningSettingsBo> decode(PlcAccessProperties.Device device,PlcDeviceSnapshotBo snapshot) {
        if(!snapshot.online())return Optional.empty();
        if (PlcParameterMapping.isInteger(device)) return PlcParameterMapping.decode(PlcParameterMapping.feedback(snapshot));
        BigDecimal time=value(snapshot,"settingsStartTimeRaw"),interval=value(snapshot,"settingsIntervalRaw"),speed=value(snapshot,"settingsSpeed");
        if(time==null||interval==null||speed==null)return Optional.empty();
        try {
            String timeEncoding=encoding(device,"startTime","settingsStartTimeRaw"),intervalEncoding=encoding(device,"intervalSeconds","settingsIntervalRaw");
            long t=time.longValueExact();
            LocalTime start=switch(timeEncoding) {
                case "SECONDS_OF_DAY" -> LocalTime.ofSecondOfDay(t);
                case "MINUTES_OF_DAY" -> LocalTime.ofSecondOfDay(Math.multiplyExact(t,60));
                case "HHMM" -> LocalTime.of(Math.toIntExact(t/100),Math.toIntExact(t%100));
                default -> throw new IllegalArgumentException("未知时间编码");
            };
            long seconds=switch(intervalEncoding) {
                case "MINUTES" -> interval.multiply(BigDecimal.valueOf(60)).longValueExact();
                case "SECONDS" -> interval.longValueExact();
                case "MILLISECONDS" -> interval.divide(BigDecimal.valueOf(1000)).longValueExact();
                default -> throw new IllegalArgumentException("未知间隔编码");
            };
            if(seconds<=0||speed.signum()<=0)return Optional.empty();
            return Optional.of(new CleaningSettingsBo(start,seconds,speed,decodeTopDwell(device,snapshot)));
        }catch(IllegalArgumentException|ArithmeticException|java.time.DateTimeException invalid){return Optional.empty();}
    }

    /** 此柜的现场协议固定使用 D109 的整分钟原码。只在点表正式发布时校验。 */
    public static void validateFixedTopDwellReadback(PlcAccessProperties.Device device) {
        if (PlcParameterMapping.isInteger(device) || !MINUTE_TOP_DWELL_SOURCE.equals(device.getId())) return;
        for (var point : device.getPoints()) {
            if (!point.isEnabled() || !(TOP_DWELL_READ_FIELD.equals(point.getField())
                    || "D109".equalsIgnoreCase(point.getSymbol())
                    || Objects.equals(point.getAddress(), 109) && point.getFunctionCode() == 3)) continue;
            if (!fixedTopDwellPoint(point))
                throw new IllegalArgumentException("D109 顶部停留读点须绑定 settingsTopDwellRaw 的第 1 槽位，使用地址 109、功能码 03、INT16 和运行参数读取组");
            if (!"MINUTES".equals(point.getEncoding()))
                throw new IllegalArgumentException("D109 顶部停留读点的时间编码须为 MINUTES（分钟）");
        }
    }

    private static boolean fixedTopDwellPoint(PlcAccessProperties.Point point) {
        return TOP_DWELL_READ_FIELD.equals(point.getField()) && "D109".equalsIgnoreCase(point.getSymbol())
                && Objects.equals(point.getAddress(), 109) && point.getFunctionCode() == 3 && point.getIndex() == 1
                && point.getDataType() == PlcAccessProperties.DataType.INT16
                && point.getReadGroupKey() == PlcReadGroup.RUN_PARAMETERS;
    }

    public static boolean topDwellReadable(PlcAccessProperties.Device device) {
        if (PlcParameterMapping.legacyInteger(device)) {
            var fields = new HashSet<String>();
            device.getPoints().stream().filter(PlcAccessProperties.Point::isEnabled).forEach(p -> fields.add(p.getField()));
            return fields.containsAll(Set.of("settingsTopDwellHour", "settingsTopDwellMinute"));
        }
        if (PlcParameterMapping.isInteger(device)) return PlcParameterMapping.readable(device);
        if (MINUTE_TOP_DWELL_SOURCE.equals(device.getId())) return "MINUTES".equals(fixedTopDwellEncoding(device));
        return device.getPoints().stream().anyMatch(p -> p.isEnabled()
                && TOP_DWELL_READ_FIELD.equals(p.getField()) && durationEncoding(p.getEncoding()));
    }

    public static boolean topDwellMapped(PlcAccessProperties.Device device) {
        if (PlcParameterMapping.isInteger(device)) return PlcParameterMapping.writable(device);
        if (PlcParameterMapping.requiresIntegerLayout(device)) return false;
        return topDwellReadable(device)
                && device.getParameters().stream().anyMatch(p -> p.isEnabled() && "topDwellSeconds".equals(p.getField())
                && durationEncoding(p.getEncoding()));
    }

    public static boolean durationEncoding(String value) {
        return "SECONDS".equals(value) || "MINUTES".equals(value) || "MILLISECONDS".equals(value);
    }

    public static Integer decodeTopDwell(PlcAccessProperties.Device device, PlcDeviceSnapshotBo snapshot) {
        if (PlcParameterMapping.isInteger(device)) return PlcParameterMapping.dwell(PlcParameterMapping.feedback(snapshot));
        boolean fixed = MINUTE_TOP_DWELL_SOURCE.equals(device.getId());
        var raw = fixed ? topDwellRaw(snapshot) : value(snapshot, TOP_DWELL_READ_FIELD);
        if (raw == null) return null;
        String readEncoding = fixed ? fixedTopDwellEncoding(device)
                : encoding(device, "topDwellSeconds", TOP_DWELL_READ_FIELD);
        try {
            int seconds = switch (readEncoding) {
                case "SECONDS" -> raw.intValueExact();
                case "MINUTES" -> fixed ? Math.multiplyExact(raw.intValueExact(), 60)
                        : raw.multiply(BigDecimal.valueOf(60)).intValueExact();
                case "MILLISECONDS" -> raw.divide(BigDecimal.valueOf(1000)).intValueExact();
                default -> -1;
            };
            return seconds < 0 ? null : seconds;
        } catch (ArithmeticException invalid) {
            return null;
        }
    }

    private static String fixedTopDwellEncoding(PlcAccessProperties.Device device) {
        return device.getPoints().stream().filter(p -> p.isEnabled() && fixedTopDwellPoint(p))
                .map(PlcAccessProperties.Point::getEncoding).filter("MINUTES"::equals).findFirst().orElse("");
    }

    private static BigDecimal topDwellRaw(PlcDeviceSnapshotBo snapshot) {
        return snapshot.points().stream().filter(p -> p.valid() && p.index() == 1 && TOP_DWELL_READ_FIELD.equals(p.field()))
                .map(p -> p.rawValue() == null ? p.value() : p.rawValue()).filter(Objects::nonNull).findFirst().orElse(null);
    }

    /** 优先使用读回点自己的编码，兼容缺少读回编码的旧点表。 */
    private static String encoding(PlcAccessProperties.Device device,String field,String readField) {
        var readEncoding=device.getPoints().stream().filter(p->p.isEnabled()&&readField.equals(p.getField()))
                .map(PlcAccessProperties.Point::getEncoding).filter(e->e!=null&&!e.isBlank()).findFirst();
        if(readEncoding.isPresent())return readEncoding.get();
        // 兼容旧配置；正式现场在D105读点显式配置MINUTES_OF_DAY。
        return device.getParameters().stream().filter(p->field.equals(p.getField())).map(PlcAccessProperties.Point::getEncoding).filter(Objects::nonNull).findFirst().orElse("");
    }
    private static BigDecimal value(PlcDeviceSnapshotBo raw,String field) {
        return raw.points().stream().filter(p->p.valid()&&p.index()==1&&field.equals(p.field())&&p.value()!=null).map(PlcDeviceSnapshotBo.Point::value).findFirst().orElse(null);
    }
}
