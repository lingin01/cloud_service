package com.company.project.repository.cleaning;

import com.company.project.config.PlcAccessProperties.DataType;
import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.config.PlcAccessProperties.Point;
import com.company.project.domain.bo.plc.AlarmRules;
import com.company.project.domain.bo.plc.PlcFaultDefinition;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.exception.PageApiException;

import java.math.BigDecimal;
import java.util.*;

import static com.company.project.repository.cleaning.SchemaJdbc.args;

/** 将规则点位与同一来源的发布点表、设备和部件档案核对。 */
final class AlarmRuleBindings {
    private static final String MOTOR = "DRIVE_MOTOR";
    private static final String SENSOR = "TENSION_SENSOR";
    private static final String ENCODER = "HEIGHT_ENCODER";
    private static final Set<String> TARGET_TYPES = Set.of("SYSTEM", "POWER_DEVICE", MOTOR, SENSOR, ENCODER);
    private final SchemaJdbc db;

    AlarmRuleBindings(SchemaJdbc db) { this.db = db; }

    record Initial(List<AlarmRules.Rule> rules, List<AlarmRuleStore.DraftIssue> unresolved) {}
    private record Power(long id, String key, int slot, String code, String name) {}
    private record Part(long id, long powerId, String type, int slot, String key, String ropeKey,
                        String code, String name, String ropeCode, String ropeName) {}
    private record TargetBinding(AlarmRules.Target target, Power power, Part part) {}

    Initial initial(long system, long source, Device device) {
        String sourceId = Long.toString(source);
        Point codePoint = defaultCodePoint(device);
        if (codePoint == null)
            return new Initial(List.of(), List.of(new AlarmRuleStore.DraftIssue(sourceId,null,null,
                    "codePointId","未找到可用于本模板的已发布 D3 主报码点")));
        Point fault = templatePoint(device, "fault", 1, "M3", 1, DataType.BOOLEAN);
        if (fault != null && (fault.getActiveValue() == null || fault.getActiveValue().compareTo(BigDecimal.ONE) != 0))
            fault = null;
        List<AlarmRuleStore.DraftIssue> unresolved = new ArrayList<>();
        if (fault == null) unresolved.add(new AlarmRuleStore.DraftIssue(sourceId,codePoint.getId(),null,
                "faultPointId","缺少有效值为 1 的 M3 总故障点"));
        if (runPoint(device, "systemState") == null || !hasRoundEnd(device))
            unresolved.add(new AlarmRuleStore.DraftIssue(sourceId,codePoint.getId(),null,
                    "roundFeedback","缺少运行中拉力提示需要的整机状态或轮结束反馈"));
        List<Power> powers = powers(system);
        List<Part> components = parts(system);
        List<AlarmRules.Rule> rules = new ArrayList<>();
        for (int code = 10; code <= 43; code++) {
            var definition = PlcFaultDefinition.of(code);
            if (!definition.alarmEnabled()) continue;
            int winch = definition.winchSlot();
            String kind = definition.driverField() != null ? MOTOR : code >= 40 ? ENCODER : SENSOR;
            int ropeIndex = kind.equals(SENSOR) ? code - (code < 28 ? 20 : 28) + 1 : 0;
            int partSlot = ropeIndex == 0 ? 1 : (ropeIndex - 1) % 2 + 1;
            Point instrument = switch (kind) {
                case MOTOR -> templatePoint(device, definition.driverField(), winch,
                        "D" + definition.driverRegister(), 3, DataType.INT16);
                case ENCODER -> templatePoint(device, "encoderCount", winch,
                        "D" + (53 + 2 * (winch - 1)), 3, DataType.INT32);
                default -> templatePoint(device, "ropeTension", ropeIndex, "D" + (29 + ropeIndex), 3, DataType.INT16);
            };
            Point boundPoint = instrument;
            Power power = powers.stream().filter(item -> item.slot() == winch && boundPoint != null
                    && item.key().equals(boundPoint.getWinchId())).findFirst().orElse(null);
            Part part = power == null ? null : components.stream().filter(item -> item.powerId() == power.id()
                    && kind.equals(item.type()) && item.slot() == partSlot
                    && (!SENSOR.equals(kind) || matchesRope(item, boundPoint))).findFirst().orElse(null);
            if (part == null) unresolved.add(new AlarmRuleStore.DraftIssue(sourceId,codePoint.getId(),code,
                    "targetId","缺少已核实的动力"+winch+"号点位或所属部件绑定"));
            if (part != null && definition.tensionAnomaly() && (!present(part.ropeCode()) || !present(part.ropeName())))
                unresolved.add(new AlarmRuleStore.DraftIssue(sourceId,codePoint.getId(),code,"ropeBinding","缺少钢绳编号或名称"));
            if (MOTOR.equals(kind) && instrument == null)
                unresolved.add(new AlarmRuleStore.DraftIssue(sourceId,codePoint.getId(),code,"detailPointId",
                        "缺少驱动器明细点 D"+definition.driverRegister()));
            String faultPoint = fault == null ? null : fault.getId();
            List<AlarmRules.Scenario> scenarios = new ArrayList<>();
            scenarios.add(new AlarmRules.Scenario("serious", new AlarmRules.Trigger(faultPoint, 1, false),
                    new AlarmRules.ClearWhen("POINT_EQUALS", faultPoint, 0), "SERIOUS", null, null));
            if (definition.tensionAnomaly()) {
                scenarios.add(new AlarmRules.Scenario("running-tension", new AlarmRules.Trigger(faultPoint, 0, true),
                        new AlarmRules.ClearWhen("ROUND_END", faultPoint, null), "NOTICE", null, null));
            }
            String detailPoint = MOTOR.equals(kind) && instrument != null ? instrument.getId() : null;
            String measurement = definition.tensionAnomaly() && instrument != null ? instrument.getId() : null;
            rules.add(new AlarmRules.Rule(Long.toString(source), codePoint.getId(), code, true, definition.title(),
                    kind, part == null ? null : Long.toString(part.id()), detailPoint, Map.of(), scenarios, List.of(),
                    null, null, device.getConfigurationVersion(), measurement));
        }
        return new Initial(List.copyOf(rules), List.copyOf(unresolved));
    }

    static Point defaultCodePoint(Device device) {
        return templatePoint(device, "faultCode", 1, "D3", 3, DataType.INT16);
    }

    private static Point templatePoint(Device device, String field, int slot, String symbol, int function, DataType type) {
        return enabled(device).stream().filter(point -> field.equals(point.getField()) && point.getIndex() == slot
                && symbol.equalsIgnoreCase(point.getSymbol()) && point.getFunctionCode() == function
                && Objects.equals(point.getAddress(), Integer.valueOf(symbol.substring(1)))
                && point.getDataType() == type && group(point) == PlcReadGroup.legacy(field, null))
                .findFirst().orElse(null);
    }

    AlarmRules.Target validate(long system, long source, Device device, AlarmRules.Rule rule, boolean publishing) {
        if (!Long.toString(source).equals(rule.sourceId()))
            throw invalid(rule, null, "sourceId", "来源与已发布点表不一致");
        var codePoint = requiredPoint(device, rule, null, "codePointId", rule.codePointId());
        if (rule.faultCode() == null || rule.faultCode() <= 0 || rule.faultCode() == 50
                || group(codePoint) != PlcReadGroup.FAULT_STATUS || !integer(codePoint.getDataType())
                || !fits(codePoint, rule.faultCode())) {
            throw invalid(rule, null, "faultCode", "需要故障读取组内的整数报码点，0 和 50 为状态说明");
        }
        if (rule.enabled() == null) throw invalid(rule, null, "enabled", "请选择启用或停用");
        if (!rule.enabled()) return null;
        if (rule.title() == null || rule.title().isBlank() || !present(rule.objectType()) || !TARGET_TYPES.contains(rule.objectType()))
            throw invalid(rule, null, "objectType/title", "需要告警标题和已支持的对象类型");

        TargetBinding binding = resolveTarget(system, device, rule, publishing);
        validateDetail(device, rule, binding);
        if (rule.scenarios().isEmpty()) throw invalid(rule, null, "scenarios", "启用告警须有触发场景");
        var established = new ArrayList<AlarmRules.Scenario>();
        var scenarioIds = new HashSet<String>();
        for (var scenario : rule.scenarios()) {
            if (!present(scenario.id()) || !scenarioIds.add(scenario.id()))
                throw invalid(rule, scenario.id(), "id", "场景标识必须唯一");
            validateScenario(device, rule, scenario, publishing);
            for (var prior : established) {
                if (!Objects.equals(scenario.trigger().pointId(), prior.trigger().pointId())
                        || Objects.equals(scenario.trigger().equalsValue(), prior.trigger().equalsValue()))
                    throw invalid(rule, scenario.id(), "trigger", "与场景 " + prior.id() + " 的触发条件可能重叠");
            }
            established.add(scenario);
        }
        return binding == null ? null : binding.target();
    }

    private static void validateScenario(Device device, AlarmRules.Rule rule, AlarmRules.Scenario scenario, boolean publishing) {
        var trigger = scenario.trigger();
        var clear = scenario.clearWhen();
        var id = scenario.id();
        if (trigger == null || clear == null)
            throw invalid(rule, id, "trigger/clearWhen", "须明确触发和解除条件");
        var triggerPoint = requiredPoint(device, rule, id, "trigger.pointId", trigger.pointId());
        if (!alarmReadable(triggerPoint) || !fits(triggerPoint, trigger.equalsValue()))
            throw invalid(rule, id, "trigger", "须选择告警或运行状态组内的布尔/整数点，并填写合法的比较值");
        if (triggerPoint.getId().equals(rule.codePointId()) && !Objects.equals(trigger.equalsValue(), rule.faultCode()))
            throw invalid(rule, id, "trigger", "触发比较值与主报码条件不相容");

        var clearPoint = requiredPoint(device, rule, id, "clearWhen.pointId", clear.pointId());
        if (!alarmReadable(clearPoint)) throw invalid(rule, id, "clearWhen.pointId", "所选点位未供告警判定使用");
        if ("POINT_EQUALS".equals(clear.kind())) {
            if (!fits(clearPoint, clear.equalsValue()))
                throw invalid(rule, id, "clearWhen.equalsValue", "解除比较值不适用于所选点位类型");
            if (clearPoint.getId().equals(rule.codePointId()))
                throw invalid(rule, id, "clearWhen.pointId", "覆盖式主报码不能单独解除活动告警");
            if (Objects.equals(trigger.pointId(), clear.pointId()) && Objects.equals(trigger.equalsValue(), clear.equalsValue()))
                throw invalid(rule, id, "clearWhen", "相同值不能同时触发和解除");
        } else if (!"ROUND_END".equals(clear.kind()) || !isFaultFlag(clearPoint) || clear.equalsValue() != null) {
            throw invalid(rule, id, "clearWhen", "按轮结束解除须选择可读的总故障位，无需比较值");
        }
        if (Boolean.TRUE.equals(trigger.requireRunningRound()) && runPoint(device, "systemState") == null)
            throw invalid(rule, id, "trigger.requireRunningRound", "点表缺少有效整机运行状态");
        if (roundDependent(scenario) && !hasRoundEnd(device))
            throw invalid(rule, id, "clearWhen", "点表缺少有效轮结束反馈或兼容的异常结束组合");
        if (!"NOTICE".equals(scenario.severity()) && !"SERIOUS".equals(scenario.severity()))
            throw invalid(rule, id, "severity", "请选择提示或严重");
        if (scenario.displayMode() == null && !publishing && scenario.dismissAfterMs() == null) return;
        if ("TIMED".equals(scenario.displayMode()) && scenario.dismissAfterMs() != null && scenario.dismissAfterMs() > 0
                || "UNTIL_CLEAR".equals(scenario.displayMode()) && scenario.dismissAfterMs() == null) return;
        throw invalid(rule, id, "displayMode/dismissAfterMs", "须明确选择持续至解除，或设置正整数毫秒的限时提醒");
    }

    private TargetBinding resolveTarget(long system, Device device, AlarmRules.Rule rule, boolean publishing) {
        if (!present(rule.targetId()) && !publishing) return null;
        long id = targetId(rule);
        if ("SYSTEM".equals(rule.objectType())) {
            if (id != system) throw invalid(rule, null, "targetId", "所选系统不属于本规则");
            return db.jdbc.query("""
                    SELECT system_code,system_name FROM site_system WHERE id=:s AND deleted=0
                    """, args("s", system), (rs, index) -> new TargetBinding(
                    new AlarmRules.Target(rs.getString(1), rs.getString(2), null, null, 0), null, null))
                    .stream().findFirst().orElseThrow(() -> invalid(rule, null, "targetId", "找不到系统档案"));
        }
        var part = "POWER_DEVICE".equals(rule.objectType()) ? null : parts(system).stream()
                .filter(item -> item.id() == id && rule.objectType().equals(item.type())).findFirst()
                .orElseThrow(() -> invalid(rule, null, "targetId", "找不到所属系统中已启用的同类型部件"));
        long powerId = part == null ? id : part.powerId();
        var power = powers(system).stream().filter(item -> item.id() == powerId).findFirst()
                .orElseThrow(() -> invalid(rule, null, "targetId", "找不到所属系统中已启用的动力设备"));
        var points = enabled(device);
        if (points.stream().noneMatch(point -> power.key().equals(point.getWinchId())))
            throw invalid(rule, null, "targetId", "动力设备未绑定到所选现场来源");
        if (part != null && points.stream().noneMatch(point -> bindsPart(point, power, part)))
            throw invalid(rule, null, "targetId", "部件未绑定到所选现场来源");

        boolean rope = part != null && SENSOR.equals(part.type()) && present(rule.measurementPointId());
        if (rope && (!present(part.ropeCode()) || !present(part.ropeName())))
            throw invalid(rule, null, "targetId", "传感器缺少钢绳编号或名称");
        String code = part == null ? power.code() : rope ? part.ropeCode() : part.code();
        String name = part == null ? power.name() : rope ? part.ropeName() : part.name();
        String sensorCode = part != null && SENSOR.equals(part.type()) ? part.code() : null;
        return new TargetBinding(new AlarmRules.Target(code, name, power.code(), power.name(), power.slot(), sensorCode), power, part);
    }

    private static boolean bindsPart(Point point, Power power, Part part) {
        if (!power.key().equals(point.getWinchId())) return false;
        return switch (part.type()) {
            case SENSOR -> matchesRope(part, point);
            case MOTOR -> point.getField() != null
                    && Set.of("winchTorque", "motorEnableFaultCode", "motorRunningFaultCode").contains(point.getField())
                    && point.getIndex() == power.slot() && part.slot() == 1;
            case ENCODER -> "encoderCount".equals(point.getField()) && point.getIndex() == power.slot() && part.slot() == 1;
            default -> false;
        };
    }

    private static boolean matchesRope(Part part, Point point) {
        return point != null && "ropeTension".equals(point.getField())
                && present(part.key()) && part.key().equals(point.getSensorId())
                && present(part.ropeKey()) && part.ropeKey().equals(point.getRopeId());
    }

    private static void validateDetail(Device device, AlarmRules.Rule rule, TargetBinding binding) {
        if (!present(rule.detailPointId()) && !rule.detailLabels().isEmpty())
            throw invalid(rule, null, "detailLabels", "填写子码说明前须选择驱动器明细点");
        if (present(rule.detailPointId())) {
            var detail = requiredPoint(device, rule, null, "detailPointId", rule.detailPointId());
            if (!MOTOR.equals(rule.objectType()) || group(detail) != PlcReadGroup.FAULT_STATUS
                    || !integer(detail.getDataType()) || detail.getId().equals(rule.codePointId())
                    || binding != null && (!binding.power().key().equals(detail.getWinchId())
                    || detail.getIndex() != binding.power().slot()))
                throw invalid(rule, null, "detailPointId", "明细须是所选动力设备的驱动器整数子码点");
            for (var label : rule.detailLabels().keySet()) {
                try {
                    if (!label.equals(Integer.toString(Integer.parseInt(label))) || !fits(detail, Integer.valueOf(label)))
                        throw new NumberFormatException();
                } catch (NumberFormatException malformed) {
                    throw invalid(rule, null, "detailLabels", "子码说明键须为明细点支持的标准十进制原码");
                }
            }
        }
        if (present(rule.measurementPointId())) {
            var measure = requiredPoint(device, rule, null, "measurementPointId", rule.measurementPointId());
            if (!SENSOR.equals(rule.objectType()) || group(measure) != PlcReadGroup.SENSOR_FORCE
                    || !"ropeTension".equals(measure.getField())
                    || binding != null && !bindsPart(measure, binding.power(), binding.part()))
                throw invalid(rule, null, "measurementPointId", "触发拉力须来自同一根钢绳的已绑定测量点");
        }
    }

    static Set<String> references(AlarmRules.Rule rule) {
        Set<String> refs = new LinkedHashSet<>();
        add(refs, rule.codePointId());
        add(refs, rule.detailPointId());
        add(refs, rule.measurementPointId());
        for (var scenario : rule.scenarios()) {
            if (scenario.trigger() != null) add(refs, scenario.trigger().pointId());
            if (scenario.clearWhen() != null) add(refs, scenario.clearWhen().pointId());
        }
        return refs;
    }

    static Set<String> references(Device device, AlarmRules.Rule rule) {
        Set<String> refs = references(rule);
        if (rule.scenarios().stream().anyMatch(scenario -> scenario.trigger() != null
                && Boolean.TRUE.equals(scenario.trigger().requireRunningRound()))) {
            var run = runPoint(device, "systemState");
            if (run != null) add(refs, run.getId());
        }
        if (rule.scenarios().stream().anyMatch(AlarmRuleBindings::roundDependent)) {
            // 保留发布时采用的轮结束证据。没有 M204 时使用兼容的异常结束组合。
            var completion = runPoint(device, "cycleCompleted");
            if (completion != null) add(refs, completion.getId());
            else {
                var abnormal = runPoint(device, "cycleAbnormalEnd");
                var active = runPoint(device, "automaticCycleActive");
                if (abnormal != null && active != null) {
                    add(refs, abnormal.getId());
                    add(refs, active.getId());
                }
            }
        }
        return refs;
    }

    void validateSourceChange(Device previous, Device proposed, List<AlarmRules.Rule> rules) {
        for (var rule : rules) {
            if (!Boolean.TRUE.equals(rule.enabled())) continue;
            for (var id : references(previous, rule)) {
                Point old = point(previous, id);
                Point next = point(proposed, id);
                if (old == null || next == null || !mapping(old).equals(mapping(next)))
                    throw new PageApiException(409, "ALARM_RULE_MAPPING_CHANGED",
                            "故障码 " + rule.faultCode() + " 的点位 " + id + " 与拟发布点表不兼容，请先修订告警规则");
            }
        }
    }

    private static List<?> mapping(Point point) {
        return Arrays.asList(point.getAddress(), point.getFunctionCode(), point.getDataType(), point.getByteOrder(),
                point.getField(), point.getIndex(), group(point), point.getWinchId(), point.getSensorId(), point.getRopeId(),
                normalize(point.getScale()), normalize(point.getOffset()), normalize(point.getInvalidValue()),
                normalize(point.getActiveValue()), point.getEncoding(), point.getUnit(), point.getRawUnit());
    }

    private static BigDecimal normalize(BigDecimal value) { return value == null ? null : value.stripTrailingZeros(); }
    private static void add(Set<String> values, String value) { if (present(value)) values.add(value); }
    private static boolean present(String value) { return value != null && !value.isBlank(); }

    private static List<Point> enabled(Device device) {
        return device == null ? List.of() : device.getPoints().stream().filter(Point::isEnabled).toList();
    }

    private static Point point(Device device, String id) {
        if (!present(id)) return null;
        return enabled(device).stream().filter(point -> id.equals(point.getId())).findFirst().orElse(null);
    }

    private static Point requiredPoint(Device device, AlarmRules.Rule rule, String scenario, String field, String id) {
        var point = point(device, id);
        if (point == null || point.getDataType() == null || point.getAddress() == null)
            throw invalid(rule, scenario, field, "找不到已启用的发布点位 " + Objects.toString(id, "（未选择）"));
        return point;
    }

    private static Point runPoint(Device device, String field) {
        return enabled(device).stream().filter(point -> field.equals(point.getField()) && point.getIndex() == 1
                && group(point) == PlcReadGroup.RUN_STATE && fits(point, 1) && fits(point, 0)).findFirst().orElse(null);
    }

    private static boolean roundDependent(AlarmRules.Scenario scenario) {
        return scenario.trigger() != null && Boolean.TRUE.equals(scenario.trigger().requireRunningRound())
                || scenario.clearWhen() != null && "ROUND_END".equals(scenario.clearWhen().kind());
    }

    private static boolean hasRoundEnd(Device device) {
        return runPoint(device, "cycleCompleted") != null || runPoint(device, "cycleAbnormalEnd") != null
                && runPoint(device, "automaticCycleActive") != null;
    }

    private static boolean alarmReadable(Point point) {
        return group(point) == PlcReadGroup.FAULT_STATUS || group(point) == PlcReadGroup.RUN_STATE
                && !"operationMode".equals(point.getField());
    }

    private static boolean isFaultFlag(Point point) {
        return "fault".equals(point.getField()) && point.getDataType() == DataType.BOOLEAN
                && group(point) == PlcReadGroup.FAULT_STATUS;
    }

    private static PlcReadGroup group(Point point) {
        return point.getReadGroupKey() == null ? PlcReadGroup.legacy(point.getField(), point.getReadGroup()) : point.getReadGroupKey();
    }

    private static boolean integer(DataType type) {
        return type == DataType.INT16 || type == DataType.UINT16 || type == DataType.INT32 || type == DataType.UINT32;
    }

    private static boolean fits(Point point, Integer value) {
        if (value == null || point.getDataType() == null || point.getInvalidValue() != null
                && point.getInvalidValue().compareTo(BigDecimal.valueOf(value)) == 0) return false;
        return switch (point.getDataType()) {
            case BOOLEAN -> value == 0 || value == 1;
            case INT16 -> value >= Short.MIN_VALUE && value <= Short.MAX_VALUE;
            case UINT16 -> value >= 0 && value <= 65535;
            case INT32 -> true;
            case UINT32 -> value >= 0;
            default -> false;
        };
    }

    private static long targetId(AlarmRules.Rule rule) {
        try {
            long id = Long.parseLong(rule.targetId());
            if (id > 0 && Long.toString(id).equals(rule.targetId())) return id;
        } catch (NumberFormatException ignored) {
            // 同一字段使用统一错误口径。
        }
        throw invalid(rule, null, "targetId", "须选择稳定档案编号");
    }

    private List<Power> powers(long system) {
        return db.jdbc.query("""
                SELECT id,runtime_key,slot_no,device_code,device_name FROM power_device
                WHERE system_id=:s AND enabled=1 AND deleted=0 AND runtime_key IS NOT NULL
                """, args("s", system), (r, index) -> new Power(r.getLong(1), r.getString(2), r.getInt(3), r.getString(4), r.getString(5)));
    }

    private List<Part> parts(long system) {
        return db.jdbc.query("""
                SELECT c.id,c.device_id,c.component_type,c.slot_no,c.runtime_key,c.rope_key,
                       c.component_code,c.component_name,c.rope_code,c.rope_name
                FROM device_component c JOIN power_device d ON c.device_id=d.id
                WHERE d.system_id=:s AND d.enabled=1 AND d.deleted=0 AND c.enabled=1 AND c.deleted=0
                """, args("s", system), (r, index) -> new Part(r.getLong(1), r.getLong(2), r.getString(3), r.getInt(4),
                r.getString(5), r.getString(6), r.getString(7), r.getString(8), r.getString(9), r.getString(10)));
    }

    private static PageApiException invalid(AlarmRules.Rule rule, String scene, String field, String message) {
        return new PageApiException(400, "INVALID_ALARM_RULE", "来源 " + rule.sourceId() + " 故障码 " + rule.faultCode()
                + (scene == null ? "" : " 场景 " + scene) + " 字段 " + field + "：" + message);
    }
}
