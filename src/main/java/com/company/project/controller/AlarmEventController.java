package com.company.project.controller;

import com.company.project.domain.Result;
import com.company.project.domain.AccountRoles;
import com.company.project.domain.exception.PageApiException;
import com.company.project.presentation.web.SuperBehaviorLogQueryService;
import com.company.project.security.CurrentAccountRole;
import com.company.project.dto.page.PageRequests.*;
import com.company.project.presentation.web.AlarmEventPresentation;
import com.company.project.vo.page.PageResponses.*;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** 告警及独立异常的只读入口；不在 HTTP 层判定 PLC 告警或执行恢复。 */
@RestController
public class AlarmEventController {
    private final AlarmEventPresentation presentation;

    private final SuperBehaviorLogQueryService behavior;

    public AlarmEventController(AlarmEventPresentation presentation, SuperBehaviorLogQueryService behavior) {
        this.presentation = presentation;
        this.behavior = behavior;
    }

    /**
     * 查询当前未解除的告警及与活动集合一致的增量游标。
     * <p>请求：GET /api/command-center/alarms/latest。</p>
     *
     * @param query 系统编号、可选动力设备编号；设备筛选不改变系统整体提醒状态
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 当前活动集合、系统提醒标志及后续增量游标
     */
    @GetMapping({"/api/normal/alarms/latest", "/api/advanced/alarms/latest", "/api/super/alarms/latest", "/api/command-center/alarms/latest"})
    public Result<LatestAlarmResponse> latest(@Valid @ModelAttribute LatestAlarmQuery query, Authentication auth) {
        return Result.success(presentation.latest(query, auth));
    }

    @GetMapping({"/api/normal/alarms/changes", "/api/advanced/alarms/changes", "/api/super/alarms/changes", "/api/command-center/alarms/changes"})
    public Result<AlarmChangesResponse> changes(@Valid @ModelAttribute AlarmChangesQuery query, Authentication auth) {
        return Result.success(presentation.changes(query, auth));
    }

    /**
     * 按日期、动力设备和告警级别分页查询已保存的PLC告警。
     * <p>请求：GET /api/command-center/alarms/history。</p>
     *
     * @param query 系统编号、日期范围、设备、告警级别及分页条件
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 告警列表、总条数、分页信息和实际查询范围
     */
    @GetMapping({"/api/normal/alarms/history", "/api/advanced/alarms/history", "/api/super/alarms/history", "/api/command-center/alarms/history"})
    public Result<AlarmHistoryResponse> history(@Valid @ModelAttribute AlarmHistoryQuery query, Authentication auth) {
        return Result.success(presentation.history(query, auth));
    }

    /**
     * 分页查询PLC告警和通信中断等非告警事件，可关联具体运行记录。
     * <p>请求：GET /api/command-center/events/history。</p>
     *
     * @param query 系统编号、起止时间、事件类别、设备、方向、运行编号及分页条件
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 事件列表、总条数、分页信息及实际筛选条件
     */
    @GetMapping({"/api/normal/events/history", "/api/advanced/events/history", "/api/super/events/history"})
    public Result<EventHistoryResponse> events(@Valid @ModelAttribute EventHistoryQuery query, Authentication auth) {
        return Result.success(presentation.events(query, auth));
    }

    /**
     * 查询单个异常事件的故障原因、所属设备以及触发和结束时的设备快照。
     * <p>请求：GET /api/command-center/events/{eventCode}。</p>
     *
     * @param eventCode 需要查看的异常事件编号
     * @param query 事件所属系统编号
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 事件基本信息、对应告警及触发和结束快照
     */
    @GetMapping({"/api/normal/events/{eventCode}", "/api/advanced/events/{eventCode}", "/api/super/events/{eventCode}"})
    public Result<EventDetailResponse> event(@PathVariable String eventCode,
            @Valid @ModelAttribute SystemQuery query, Authentication auth) {
        return Result.success(presentation.event(query.getSystemCode(), eventCode, auth));
    }
    @GetMapping("/api/super/behavior-events")
    public Result<EventHistoryResponse> behaviorEvents(@Valid @ModelAttribute EventHistoryQuery query, Authentication auth) {
        return Result.success(behavior.pageEvents(query, auth));
    }

    @GetMapping("/api/super/behavior-events/{eventCode}")
    public Result<EventDetailResponse> behaviorEvent(@PathVariable String eventCode,
            @Valid @ModelAttribute SystemQuery query, Authentication auth) {
        return Result.success(behavior.event(query.getSystemCode(), eventCode, auth));
    }

    @GetMapping("/api/command-center/events/history")
    public Result<EventHistoryResponse> legacyEvents(@Valid @ModelAttribute EventHistoryQuery query, Authentication auth) {
        if ("NON_ALARM".equals(query.getRecordKind())) return behaviorEvents(query, auth);
        return events(query, auth);
    }

    @GetMapping("/api/command-center/events/{eventCode}")
    public Result<EventDetailResponse> legacyEvent(@PathVariable String eventCode,
            @Valid @ModelAttribute SystemQuery query, Authentication auth) {
        try {
            return event(eventCode, query, auth);
        } catch (PageApiException missing) {
            if (!"EVENT_NOT_FOUND".equals(missing.errorCode())
                    || !AccountRoles.SUPER.equals(CurrentAccountRole.require(auth))) throw missing;
            return behaviorEvent(eventCode, query, auth);
        }
    }
}
