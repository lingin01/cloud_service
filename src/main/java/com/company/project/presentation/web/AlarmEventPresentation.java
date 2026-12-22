package com.company.project.presentation.web;

import com.company.project.domain.exception.PageApiException;
import com.company.project.domain.bo.plc.PlcFaultDefinition;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Event;
import com.company.project.dto.page.PageRequests.*;
import com.company.project.repository.cleaning.AlarmPopupStore;
import com.company.project.repository.cleaning.AlarmPopupStore.Popup;
import com.company.project.vo.page.PageResponses.*;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

/** 告警列表使用已保存事实，系统提醒不受当前设备筛选影响。 */
@Component
public class AlarmEventPresentation {
    private static final ZoneId BUSINESS_ZONE=ZoneId.of("Asia/Shanghai");
    private static final int CHANGE_PAGE_SIZE = 100;
    private static final int GUIDANCE_BATCH_SIZE = 500;
    private final PageAccess access;
    private final AlarmPopupStore popups;
    public AlarmEventPresentation(PageAccess access) { this(access,null); }
    @org.springframework.beans.factory.annotation.Autowired
    public AlarmEventPresentation(PageAccess access, AlarmPopupStore popups) {
        this.access = access;
        this.popups = popups;
    }

    /** 查询活动集合及其变更水位，设备筛选只影响列表。 */
    public LatestAlarmResponse latest(LatestAlarmQuery query, Authentication auth) {
        var resolved = verify(query.getSystemCode(), query.getDeviceCode(), auth);
        Integer slot = slot(resolved, query.getDeviceCode());
        var snapshot = reader(resolved).alarmSnapshot();
        var active = snapshot.active().stream()
                .filter(event -> event.alarm() && (slot == null || event.winchSlot() == slot))
                .sorted(Comparator.comparing(Event::firstObservedAt).reversed()).toList();
        var guidance = legacyGuidance(resolved, active);
        return LatestAlarmResponse.builder().systemCode(query.getSystemCode()).asOf(Instant.now())
                .recent(active.stream().map(event -> alarm(resolved.system(), event, guidance.get(event.eventCode()))).toList())
                .hasAttention(snapshot.active().stream().anyMatch(Event::alarm)).attentionScope("SYSTEM_ALL")
                .nextCursor(new AlarmCursor(snapshot.highWater(), null).encode(cursorScope(resolved, slot)))
                .complete(true).demo(false).build();
    }

    /** 每次翻页沿用首批的上界，清空该批后再读取新的提交。 */
    public AlarmChangesResponse changes(AlarmChangesQuery query, Authentication auth) {
        var resolved = verify(query.getSystemCode(), query.getDeviceCode(), auth);
        Integer slot = slot(resolved, query.getDeviceCode());
        String scope = cursorScope(resolved, slot);
        var cursor = AlarmCursor.decode(query.getCursor(), scope);
        var page = reader(resolved).alarmChanges(cursor.after(), cursor.upperBound(), CHANGE_PAGE_SIZE + 1);
        boolean hasMore = page.changes().size() > CHANGE_PAGE_SIZE;
        var visible = page.changes().stream().limit(CHANGE_PAGE_SIZE)
                .filter(change -> change.event().alarm() && (slot == null || change.event().winchSlot() == slot)).toList();
        var guidance = legacyGuidance(resolved, visible.stream().map(change -> change.event()).toList());
        var changes = visible.stream().map(change -> new AlarmChangeItem(change.kind(),
                alarm(resolved.system(), change.event(), guidance.get(change.event().eventCode())))).toList();
        var next = hasMore ? new AlarmCursor(page.changes().get(CHANGE_PAGE_SIZE - 1).sequence(), page.highWater())
                : new AlarmCursor(page.highWater(), null);
        return new AlarmChangesResponse(changes, next.encode(scope), hasMore);
    }

    /** 将页面日期范围换成北京时间左闭右开的查询区间，再按告警级别分页。 */
    public AlarmHistoryResponse history(AlarmHistoryQuery query, Authentication auth) {
        var resolved=verify(query.getSystemCode(),query.getDeviceCode(),auth);var reader=reader(resolved);
        LocalDate today=LocalDate.now(BUSINESS_ZONE);
        LocalDate start=switch(query.getRange()) {
            case "TODAY"->today;case "7D"->today.minusDays(6);case "CUSTOM"->query.getStartDate();default->today.minusDays(29);
        };
        LocalDate end="CUSTOM".equals(query.getRange())?query.getEndDate():today;
        boolean timeWindow=query.getStartTime()!=null;
        Instant from=timeWindow?query.getStartTime().toInstant():start.atStartOfDay(BUSINESS_ZONE).toInstant();
        Instant to=timeWindow?query.getEndTime().toInstant():end.plusDays(1).atStartOfDay(BUSINESS_ZONE).toInstant();
        if (timeWindow) {
            start=from.atZone(BUSINESS_ZONE).toLocalDate();
            end=to.minusNanos(1).atZone(BUSINESS_ZONE).toLocalDate();
        }
        Set<String> levels=query.getLevels()==null||query.getLevels().isBlank()?Set.of():new HashSet<>(Arrays.asList(query.getLevels().split(",")));
        Integer slot=slot(resolved,query.getDeviceCode());
        var result=levels.isEmpty()?new com.company.project.domain.bo.telemetry.RunHistoryBo.Page<com.company.project.domain.bo.telemetry.RunHistoryBo.Event>(List.of(),0)
                :timeWindow?reader.alarmHistoryBefore(from,to,slot,levels,query.getBeforeEventCode(),query.getPageSize())
                :reader.alarmHistory(from,to,slot,levels,(query.getPage()-1)*query.getPageSize(),query.getPageSize());
        var guidance=legacyGuidance(resolved,result.entries());
        String next=timeWindow && result.total()>result.entries().size() && !result.entries().isEmpty()
                ?result.entries().get(result.entries().size()-1).eventCode():null;
        return AlarmHistoryResponse.builder().systemCode(query.getSystemCode()).asOf(Instant.now()).historyRange(new DateRange(start,end,true))
                .effectiveRange(new TimeRange(from,to,true)).list(result.entries().stream().map(e->alarm(resolved.system(),e,guidance.get(e.eventCode()))).toList())
                .total(result.total()).page(query.getPage()).pageSize(query.getPageSize()).demo(false).nextEventCode(next).build();
    }

    /** 支持按事件类型、设备、轮次和方向查询已保存事件。 */
    public EventHistoryResponse events(EventHistoryQuery query, Authentication auth) {
        var resolved=verify(query.getSystemCode(),query.getDeviceCode(),auth);var reader=reader(resolved);
        if ("NON_ALARM".equals(query.getRecordKind()))
            throw new PageApiException(400, "ALARM_EVENTS_ONLY", "请在现场行为日志查看非告警记录");
        var result=reader.events(query.getStartTime().toInstant(),query.getEndTime().toInstant(),Boolean.TRUE,
                slot(resolved,query.getDeviceCode()),query.getRecordCode(),query.getDirection(),(query.getPage()-1)*query.getPageSize(),query.getPageSize());
        return EventHistoryResponse.builder().systemCode(query.getSystemCode()).asOf(Instant.now())
                .list(result.entries().stream().map(e->HistoryPageQueries.eventSummary(resolved.system(),e)).toList())
                .total(result.total()).page(query.getPage()).pageSize(query.getPageSize())
                .filters(new EventFilters(query.getStartTime().toInstant(),query.getEndTime().toInstant(),query.getRecordKind(),query.getDeviceCode(),query.getDirection(),query.getRecordCode())).build();
    }

    /** 展示已保存的触发与解除快照，缺少的阶段不生成读数。 */
    public EventDetailResponse event(String systemCode, String eventCode, Authentication auth) {
        var resolved=verify(systemCode,null,auth);var reader=reader(resolved);
        var e=reader.event(eventCode).orElseThrow(()->HistoryPageQueries.missing("EVENT_NOT_FOUND"));
        if (!e.alarm())
            throw HistoryPageQueries.missing("EVENT_NOT_FOUND");
        List<EventSnapshot> snapshots=new ArrayList<>();
        if(e.trigger()!=null)snapshots.add(new EventSnapshot("TRIGGER",null,null,Long.toString(e.trigger().sequence()),e.firstObservedAt(),null,
                HistoryPageQueries.readings(resolved.system(),e.trigger(),null),"OBSERVED",
                e.ruleSnapshot()!=null?"现场反馈满足告警触发条件"
                        :"CONNECTION".equals(e.sourceKind())?"与现场控制系统连接断开":"首次观测到现场控制系统报码"));
        if(e.end()!=null)snapshots.add(new EventSnapshot("ENDED",null,null,Long.toString(e.end().sequence()),e.endedAt(),null,
                HistoryPageQueries.readings(resolved.system(),e.end(),null),"OBSERVED",
                e.ruleSnapshot()!=null?"现场反馈满足该事件记录的解除条件":"CONNECTION".equals(e.sourceKind())
                        ?e.end().status()!=null&&e.end().status().systemStatus()==com.company.project.domain.bo.SystemRealtimeStatusBo.Status.MAINTENANCE?"设备处于检修状态":"与现场控制系统连接恢复"
                        :"NORMAL".equals(e.severity())?"普通拉力告警解除":"PLC 严重告警解除"));
        var popup=legacyGuidance(resolved,List.of(e)).get(eventCode);
        return new EventDetailResponse(systemCode,HistoryPageQueries.eventSummary(resolved.system(),e),alarm(resolved.system(),e,popup),List.copyOf(snapshots),Instant.now());
    }

    private PageAccess.Resolved verify(String systemCode, String deviceCode, Authentication auth) {
        var resolved = access.resolve(systemCode, null, "alarm:read", auth);
        if (deviceCode != null) access.winch(resolved.system(), deviceCode);
        return resolved;
    }
    private com.company.project.domain.bo.telemetry.HistoryReader reader(PageAccess.Resolved resolved) {
        try {var reader=access.history(resolved);if(reader==null)throw notReady();return reader;}
        catch(PageApiException unavailable){if(unavailable.status()==503&&!"HISTORY_RECOVERING".equals(unavailable.errorCode()))throw notReady();throw unavailable;}
    }
    private Integer slot(PageAccess.Resolved r,String device) {
        return device==null?null:access.winch(r.system(),device).groupNo();
    }
    private Map<String,Popup> legacyGuidance(PageAccess.Resolved resolved, Collection<Event> events) {
        if (popups == null) return Map.of();
        var codes = events.stream().filter(event -> event.ruleSnapshot() == null)
                .map(Event::eventCode).distinct().toList();
        Map<String,Popup> result = new HashMap<>();
        for (int start = 0; start < codes.size(); start += GUIDANCE_BATCH_SIZE) {
            result.putAll(popups.forEvents(resolved.context().deviceId(),
                    codes.subList(start, Math.min(start + GUIDANCE_BATCH_SIZE, codes.size()))));
        }
        return result;
    }

    private AlarmItem alarm(com.company.project.domain.bo.page.PageSystemBo system, Event e, Popup popup) {
        var winch=system.winches().stream().filter(w->w.groupNo()==e.winchSlot()).findFirst().orElse(null);
        var rule=e.ruleSnapshot();
        var definition=rule!=null||e.faultCode()==null?null:PlcFaultDefinition.of(e.faultCode());
        boolean tension=definition!=null&&definition.tensionAnomaly();
        String deviceCode=winch==null?system.systemCode():winch.winchCode();
        String deviceName=winch==null?system.systemName():winch.winchName();
        var item=AlarmItem.builder().alarmCode(e.eventCode()).eventCode(e.eventCode()).systemCode(system.systemCode())
                .content(e.content())
                .source(e.sourceKind())
                .runCode(e.runCode()).level(e.severity()).levelConfirmed(e.severity()!=null)
                .occurredAt(e.firstObservedAt()).timeBasis("FIRST_OBSERVED").firstObservedAt(e.firstObservedAt())
                .updatedAt(e.updatedAt()).revision(e.revision())
                .eventState(e.endedAt()==null?"ACTIVE":"ENDED").endedAt(e.endedAt()).continuity("OBSERVED").unit("kg")
                .faultCode(e.faultCode()).direction(e.direction());
        var details = driverDetails(e);
        var driverCodes = driverCodes(e, details);
        item.faultDetails(details).driverDetails(driverCodes);
        if (driverCodes != null) {
            var preferred = driverCodes.lastNonZero();
            if (preferred == null) preferred = driverCodes.firstNonZero();
            if (preferred == null) preferred = driverCodes.current();
            item.detailLabel(preferred == null ? null : preferred.label());
        }
        if (rule!=null) {
            boolean timed="TIMED".equals(rule.displayMode());
            boolean untilClear="UNTIL_CLEAR".equals(rule.displayMode());
            return item.deviceCode(Objects.requireNonNullElse(rule.deviceCode(),rule.objectCode()))
                    .deviceName(Objects.requireNonNullElse(rule.deviceName(),rule.objectName()))
                    .objectType(rule.objectType()).objectCode(rule.objectCode()).objectName(rule.objectName())
                    .type(e.part()).ruleVersion(rule.ruleVersion())
                    .displayMode(rule.displayMode())
                    .popupType(timed?"RECOVERABLE":untilClear?"SERIOUS":null)
                    .autoDismiss(timed||untilClear?timed:null).dismissAfterMs(timed?rule.dismissAfterMs():null)
                    .handlingText(rule.steps().isEmpty()?null:String.join("\n",rule.steps()))
                    .contactName(rule.contactName()).contactPhone(rule.contactPhone()).build();
        }
        String displayMode = popup == null ? null : popup.autoDismiss() ? "TIMED"
                : "SERIOUS".equals(popup.type()) ? "UNTIL_CLEAR" : null;
        return item.deviceCode(deviceCode).deviceName("CONNECTION".equals(e.sourceKind())?"现场控制系统":deviceName)
                .type(definition==null?(winch==null?"系统告警":"动力设备故障"):definition.eventType())
                .popupType(displayMode==null?null:popup.type()).reason(popup==null?null:popup.reason())
                .handlingText(popup==null?null:popup.handlingText()).contactPhone(popup==null?null:popup.contactPhone())
                .contactName(popup==null?null:popup.contactName())
                .autoDismiss(displayMode==null?null:popup.autoDismiss()).dismissAfterMs(popup==null?null:popup.dismissAfterMs())
                .displayMode(displayMode)
                .message("CONNECTION".equals(e.sourceKind())?"与现场控制系统连接断开，请检查现场网络连接。"
                        :tension?null
                        :definition==null?"现场控制系统反馈故障，请核查现场设备情况。":definition.message()).build();
    }

    /** 工程量仍保存在取证快照中，用户告警只提供驱动器报码明细。 */
    static Map<String,BigDecimal> driverDetails(Event event) {
        var details = new LinkedHashMap<String,BigDecimal>();
        for (String key : List.of("driverErrorId", "firstNonZeroDriverErrorId", "lastNonZeroDriverErrorId")) {
            var value = event.faultDetails().get(key);
            if (value != null) details.put(key,value);
        }
        if (event.ruleSnapshot() == null && "PLC".equals(event.sourceKind()) && event.faultCode() != null) {
            var definition = PlcFaultDefinition.of(event.faultCode());
            String key = definition.driverKey();
            if (key != null && (event.faultDetails().containsKey(key) || !details.isEmpty())) {
                definition.driverDetails(event.faultDetails()).forEach(details::putIfAbsent);
                var observed = details.get(key);
                if (observed != null) details.putIfAbsent("driverErrorId", observed);
            }
        }
        return Map.copyOf(details);
    }

    static AlarmDriverDetails driverCodes(Event event, Map<String,BigDecimal> details) {
        if (details.isEmpty()) return null;
        var snapshot = event.ruleSnapshot();
        Map<String,String> labels = snapshot == null || snapshot.rule() == null ? Map.of() : snapshot.rule().detailLabels();
        return new AlarmDriverDetails(driverCode(details.get("driverErrorId"), labels),
                driverCode(details.get("firstNonZeroDriverErrorId"), labels),
                driverCode(details.get("lastNonZeroDriverErrorId"), labels));
    }

    private static AlarmDriverCode driverCode(BigDecimal code, Map<String,String> labels) {
        return code == null ? null : new AlarmDriverCode(code, labels.get(code.stripTrailingZeros().toPlainString()));
    }

    private static String cursorScope(PageAccess.Resolved resolved, Integer slot) {
        return HistoryPageQueries.fingerprint(resolved.system().systemCode() + "\n" + resolved.context().deviceId() + "\n" + slot);
    }

    private record AlarmCursor(long after, Long upperBound) {
        String encode(String scope) {
            String value = "v1:" + scope + ":" + after + ":" + (upperBound == null ? "" : upperBound);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
        }

        static AlarmCursor decode(String token, String scope) {
            try {
                if (token == null || token.length() > 160) throw new IllegalArgumentException();
                String[] values = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8).split(":", -1);
                if (values.length != 4 || !"v1".equals(values[0]) || !scope.equals(values[1]))
                    throw new IllegalArgumentException();
                long after = Long.parseLong(values[2]);
                Long upperBound = values[3].isEmpty() ? null : Long.valueOf(values[3]);
                if (after < 0 || (upperBound != null && upperBound <= after)) throw new IllegalArgumentException();
                return new AlarmCursor(after, upperBound);
            } catch (IllegalArgumentException invalid) {
                throw new PageApiException(409, "ALARM_CURSOR_INVALID", "告警游标无效，请重新获取当前活动告警");
            }
        }
    }

    private PageApiException notReady() {
        return new PageApiException(503, "EVENTS_NOT_READY", "PLC 告警和异常事件查询尚未接通，不能确认无告警");
    }
}
