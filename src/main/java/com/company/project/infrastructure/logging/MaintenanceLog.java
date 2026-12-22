package com.company.project.infrastructure.logging;

import com.company.project.domain.bo.telemetry.RunHistoryBo.Event;
import java.math.BigDecimal;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 运维文件日志。技术明细保留事件身份，日常副本按轮次和帧归并。 */
public final class MaintenanceLog {
    private MaintenanceLog() {}
    public static final Logger FIELD=LoggerFactory.getLogger("smartwash.read.field");
    public static final Logger BUSINESS=LoggerFactory.getLogger("smartwash.read.business");
    public static final Logger PAGE=LoggerFactory.getLogger("smartwash.read.page");
    public static final Logger PIPE=LoggerFactory.getLogger("smartwash.read.pipe");
    public static final Logger SYSTEM=LoggerFactory.getLogger("smartwash.read.system");
    private static final DateTimeFormatter BJ=DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS")
            .withZone(ZoneId.of("Asia/Shanghai"));
    public static String time(Instant at){return at==null?"未记录":BJ.format(at);}
    public static String seconds(long ms){return BigDecimal.valueOf(ms,3).stripTrailingZeros().toPlainString()+"秒";}
    public static String clean(String s){return Objects.toString(s,"").replaceAll("[\\p{Cntrl}\\p{Zl}\\p{Zp}]"," ");}
    public static String reference(String key){
        if(key==null||key.isBlank())return "";
        return "，轮次追踪 "+java.util.UUID.nameUUIDFromBytes(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString().substring(0,8);
    }
    public static final Logger FIELD_DETAIL=LoggerFactory.getLogger("smartwash.detail.field");
    public static final Logger PAGE_DETAIL=LoggerFactory.getLogger("smartwash.detail.page");
    public static final Logger SYSTEM_DETAIL=LoggerFactory.getLogger("smartwash.detail.system");
    /** 日志异常不能中断采集回调。 */
    public static void reading(Runnable action){
        try{action.run();}catch(RuntimeException failure){
            SYSTEM.warn("阅读副本未完成，记录不完整，请核对技术资料。原因 {}",failure.getClass().getSimpleName());
        }
    }
    public static void started(String device,String code,Instant at,boolean resume){
        FIELD_DETAIL.info("{} 设备={} 轮次键={} 启动={} 恢复跟踪={}",time(resume?Instant.now():at),device,code,time(at),resume);
        reading(()->RunReading.LIVE.start(device,code,at,resume));
    }
    public static void completed(com.company.project.domain.bo.telemetry.RunHistoryBo.Run run){
        FIELD_DETAIL.info("{} 设备={} 轮次键={} 阶段={} 状态={} 结果={} 原因={} 末帧={}",
                time(run.endedAt()==null?run.observedThrough():run.endedAt()),run.deviceId(),run.recordCode(),
                run.lastSequence(),run.state(),run.result(),run.endReason(),time(run.observedThrough()));
        reading(()->RunReading.LIVE.complete(run));
    }
    public static void issue(String source,String code,Instant at,String key,String title,boolean present,String effect){
        if(code!=null)reading(()->RunReading.LIVE.issue(source,code,at,key,title,present,effect));
    }
    public static void rope(String source,String code,Instant at,String line){
        reading(()->RunReading.LIVE.rope(source,code,at,(line.contains("恢复")?"【恢复】":"【异常】")+clean(line)));
    }
    public static void point(String source,String line){
        reading(()->{
            Instant at=Instant.from(BJ.parse(line.substring(0,23)));
            RunReading.LIVE.point(source,at,"【状态】"+line.substring(24));
        });
    }
    public static void schedule(String source,Instant at,com.company.project.domain.bo.plc.FieldPointLog.ScheduleSummary s){
        reading(()->RunReading.LIVE.schedule(source,at,s));
    }
    /** 有参考的首次读零与短时恢复已有现场记录和周期汇总。确认离线、无参考或证据不全仍立即告警。 */
    public static boolean encoderObservation(Event event) {
        var facts=event.faultDetails();
        var key=event.sourceKey();
        if (facts==null || key==null || facts.containsKey("confirmedEpochMs")) return false;
        var reference=facts.get("referenceSlot");
        var gap=facts.get("hasUnknownGap");
        return (key.endsWith("/ZERO") || key.endsWith("/RECOVERED"))
                && reference!=null && reference.signum()>0 && gap!=null && gap.signum()==0;
    }

    public static void fieldEvent(Event event){fieldEvents(java.util.List.of(event));}
    public static void fieldEvents(java.util.List<Event> events){
        for(var event:events) {
            if("ENCODER".equals(event.sourceKind())){
                FIELD_DETAIL.info("{} 事件键={} 轮次键={} 点位={} 修订={} 详情={}",encoder(event,null),
                        event.eventCode(),event.recordCode(),event.sourceKey(),event.revision(),event.faultDetails());
            }else FIELD_DETAIL.info("{} {} {} {} {}，事件键 {}，轮次键 {}，修订 {}，结束 {}",
                    time(event.firstObservedAt()),clean(event.deviceId()),clean(event.sourceKind()),
                    clean(event.sourceKey()),clean(event.content()),clean(event.eventCode()),
                    clean(event.recordCode()),event.revision(),time(event.endedAt()));
        }
        reading(()->RunReading.LIVE.events(events));
    }

    public static String encoder(Event e,String run){
        try {
            return describeEncoder(e,run);
        } catch (RuntimeException invalid) {
            return "编码器说明生成失败 "+(e==null?"":clean(e.eventCode())+" "+clean(e.content()));
        }
    }
    private static String describeEncoder(Event e,String run){
        var facts=e.faultDetails()==null?java.util.Map.<String,BigDecimal>of():e.faultDetails();
        String key=Objects.toString(e.sourceKey(),"");
        String reason=key.substring(key.lastIndexOf('/')+1);
        BigDecimal known=facts.get("knownOfflineMs"), start=facts.get("startEpochMs"), ref=facts.get("referenceSlot");
        boolean gap=BigDecimal.ONE.compareTo(facts.getOrDefault("hasUnknownGap",BigDecimal.ZERO))==0;
        String action=switch(reason){
            case "ZERO" -> "首次读零，停用本机高度，开始观察";
            case "ZERO_OFFLINE" -> "连续读零满3秒，确认离线";
            case "FROZEN" -> "运动中非零计数连续不变满3秒，确认离线";
            case "RESUMED" -> "恢复观测，编码器仍离线";
            case "CAUSE_CHANGE" -> "异常读数类型变化，继续计时";
            case "REFERENCE" -> "参考高度来源变化";
            case "INTERRUPTED" -> "观察中断，未确认离线";
            case "REAPPEARED" -> "重新取得非零计数，稳定恢复待确认";
            case "STABLE" -> "连续两次本机读数与方向一致，确认稳定";
            case "RECOVERED" -> (known==null?"短时读零恢复，未达到离线条件":"编码器恢复")+"，切回本机高度";
            default -> "编码器状态变化";
        };
        var text=new StringBuilder(time(e.firstObservedAt())).append(" ").append(clean(e.deviceId()));
        if(run!=null) text.append(" 第").append(clean(run)).append("轮");
        else if (e.recordCode()!=null) text.append(reference(e.recordCode()));
        else text.append(" 轮号未关联");
        text.append(" 动力").append(e.winchSlot()).append("号编码器，").append(action);
        if(facts.get("encoderCount")!=null)text.append("，原始计数 ").append(facts.get("encoderCount").stripTrailingZeros().toPlainString());
        boolean ended="RECOVERED".equals(reason)||"INTERRUPTED".equals(reason);
        if(ref!=null && ref.intValue()>0)text.append(ended?"，此前参考动力":"，采用动力").append(ref.intValue()).append("号同期高度");
        else if(!ended)text.append("，无同期正常高度，历史不把保持值记为实测");
        if(start!=null)text.append("，开始于 ").append(time(Instant.ofEpochMilli(start.longValue())));
        if(known!=null)text.append("，已观测掉线 ").append(seconds(known.longValue()));
        else if(ended && start!=null && !gap && e.firstObservedAt()!=null)
            text.append("，观察跨度 ").append(seconds(e.firstObservedAt().toEpochMilli()-start.longValue()));
        if(gap)text.append("，存在观测缺口，缺口不计入掉线时长");
        return text.append("。").toString();
    }
}
