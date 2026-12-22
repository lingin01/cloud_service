package com.company.project.presentation.web;
import com.company.project.infrastructure.logging.DetailProgress;
import com.company.project.infrastructure.logging.MaintenanceLog;

import com.company.project.info.buffer.plc.PlcMessageBuffer;
import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import com.company.project.domain.bo.plc.PlcReadGroup;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 每五分钟对照采集与首页最近一次成功发送。仅表示服务端发送返回，不推断浏览器已经绘制。 */
@Component
@ConditionalOnProperty(prefix="cleaning.history",name="runtime-enabled",havingValue="true")
final class FieldProgressReporter {
    private static final String NAME="field-progress-report";
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(FieldProgressReporter.class);
    private final BackgroundWorkerRegistrar workers;
    private final PlcMessageBuffer plc;
    private final HomeStreamPresentation home;
    FieldProgressReporter(BackgroundWorkerRegistrar workers,PlcMessageBuffer plc,HomeStreamPresentation home) {
        this.workers=workers;this.plc=plc;this.home=home;
    }
    @PostConstruct void start(){workers.registerPeriodic(NAME,this::report,Duration.ofMinutes(5));}
    @PreDestroy void stop(){workers.unregister(NAME);}
    private record Progress(String session, Long mapping, Long height, Long force) {}
    private final Map<String,Progress> previous=new HashMap<>();
    private final Map<String,String> issues=new HashMap<>();
    private void condition(String source,String issue){
        String previous=issues.put(source,issue);
        if(Objects.equals(previous,issue))return;
        if(!issue.isEmpty())MaintenanceLog.SYSTEM.warn("{} {}，请核对采集和归档进度",source,issue);
        else if(previous!=null&&!previous.isEmpty())
            MaintenanceLog.SYSTEM.info("{} 当前采集恢复，历史缺口仍须核对",source);
    }
    void report() {
        DetailProgress.report();

        var intake=plc.takeIntake();
        var snapshots=plc.diagnosticProgress();
        var pushed=home.pushProgress();
        // 帧计数和快照分别取出，切换会话或来源时不能丢掉只有一侧的记录。
        var sources=new LinkedHashSet<>(snapshots.keySet());
        sources.addAll(intake.keySet());
        previous.keySet().retainAll(snapshots.keySet());
        String homeSummary="首页有成功发送记录的当前连接共 "+pushed.size()+" 个";
        condition("采集",sources.isEmpty()?"暂无采集快照":"");
        for(String source:sources) {
            var diag=snapshots.get(source);
            var counts=intake.get(source);
            condition(source,diag==null?"暂无快照":!diag.latest().online()?"设备离线":counts==null?"本段未收到采集帧":
                    counts.rejected()>0?"历史接收异常":"");
            var line=new StringBuilder(MaintenanceLog.clean(source)).append(' ');
            if(diag==null) line.append("暂无采集快照");
            else appendSnapshot(line,source,diag);
            if(counts==null) line.append("，本段未收到采集帧");
            else {
                line.append("，本段在线 ").append(counts.online()).append(" 帧");
                if(counts.offline()>0) line.append("，离线 ").append(counts.offline()).append(" 帧");
                if(counts.invalid()>0) line.append("，含无效点 ").append(counts.missing())
                        .append(" 帧，无效读数 ").append(counts.invalid()).append(" 个");
                if(counts.rejected()>0) line.append("，历史未接收 ").append(counts.rejected()).append(" 帧");
            }
            MaintenanceLog.PIPE.info("{}，{}",line,homeSummary);
        }
        if(LOG.isDebugEnabled()) LOG.debug("首页发送 有成功发送记录的当前连接数={} 最近发送样本={}",
                pushed.size(),pushed.stream().limit(8).toList());
    }

    private void appendSnapshot(StringBuilder line,String source,PlcMessageBuffer.DiagnosticSnapshot diag) {
        var last=diag.latest();
        var height=diag.groups().get(PlcReadGroup.HEIGHT_SPEED);
        var force=diag.groups().get(PlcReadGroup.SENSOR_FORCE);
        var current=new Progress(last.acquisition().sessionId(),last.acquisition().mappingVersion(),
                height==null?null:height.sequence(),force==null?null:force.sequence());
        var prior=previous.put(source,current);
        line.append(last.online()?"在线":"离线").append("，快照 ").append(MaintenanceLog.time(last.sampledAt()));
        if(prior!=null && (!Objects.equals(prior.session(),current.session())
                || !Objects.equals(prior.mapping(),current.mapping()))) {
            line.append("，采集会话或点表已切换");
            prior=null;
        }
        appendGroup(line,"高度",current.height(),prior==null?null:prior.height());
        appendGroup(line,"拉力",current.force(),prior==null?null:prior.force());
        LOG.debug("采集进度 来源={} 会话={} 在线={} 最近序号={} 采样时间={} 高度序号={} 拉力序号={}",
                source,current.session(),last.online(),last.sequence(),last.sampledAt(),current.height(),current.force());
    }

    private static void appendGroup(StringBuilder line,String group,Long sequence,Long prior) {
        if(sequence==null) line.append("，尚未收到").append(group).append("数据");
        else if(sequence.equals(prior)) line.append("，").append(group).append("序号与上次监测相同");
    }
}
