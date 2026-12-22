package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.infrastructure.logging.MaintenanceLog;
import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;

/** 只观察当前批已有值。稳定帧不更新小结、不写盘，不向业务处理返回任何信号。 */
final class RunSignals {
    private String linkRun, forceRun;
    private Boolean online;
    private Instant lastLink,lastForce;
    private final Boolean[] missing=new Boolean[8],high=new Boolean[8];

    void link(PlcDeviceSnapshotBo raw,String run){
        if(run==null || raw.sampledAt()==null)return;
        if(!run.equals(linkRun)){
            linkRun=run;online=null;lastLink=null;
        }
        if(lastLink!=null && raw.sampledAt().isBefore(lastLink))return;
        lastLink=raw.sampledAt();
        if(online!=null&&online==raw.online())return;
        online=raw.online();
        MaintenanceLog.issue(raw.deviceId(),run,lastLink,"link","PLC 通信中断",!online,null);
    }

    void force(PlcDeviceSnapshotBo raw,String run,TelemetrySample sample,RopeLimitLog limits,
               PlcAccessProperties.Device mapping){
        if(run==null || !raw.online() || sample==null || raw.sampledAt()==null
                || !raw.acquisition().readGroups().contains(PlcReadGroup.SENSOR_FORCE))return;
        if(!run.equals(forceRun)){
            Arrays.fill(missing,null);Arrays.fill(high,null);
            forceRun=run;lastForce=null;
        }
        var at=raw.sampledAt();
        if(lastForce!=null&&!at.isAfter(lastForce))return;
        lastForce=at;
        // CleaningDeviceConverter 固定输出八个相邻的绳索槽位。无身份的空槽只在点表启用时计缺测。
        for(int i=0;i<Math.min(sample.ropes().size(),8);i++){
            var rope=sample.ropes().get(i);
            if((rope.sensorId()==null||rope.sensorId().isBlank())&&!configured(mapping,i+1))continue;
            boolean bad=!rope.valid()||rope.tension()==null;
            Boolean over=limits.confirmedLimit(rope,at);
            boolean changed=missing[i]==null||missing[i]!=bad;
            boolean limitChanged=over!=null&&!Objects.equals(high[i],over);
            if(!changed&&!limitChanged)continue;
            String channel="动力"+(i/2+1)+"号绳"+(i%2+1);
            if(changed){
                String impact=null;
                if(bad){
                    boolean pair=rope.winchId()!=null&&sample.winchRopeForce(rope.winchId(),false)!=null;
                    impact="双绳合力"+(pair?"按有效通道计算":"不可用")+"、总拉力"+
                            (sample.systemTotalTension()==null?"不可用":"按有效通道计算");
                }
                MaintenanceLog.issue(raw.deviceId(),run,at,"rope-"+i,channel+"拉力缺测或无效",bad,impact);
                missing[i]=bad;
            }
            if(limitChanged){
                MaintenanceLog.issue(raw.deviceId(),run,at,"limit-"+i,channel+"拉力确认越限",over,null);
                high[i]=over;
            }
        }
    }

    private static boolean configured(PlcAccessProperties.Device mapping,int slot){
        if(mapping==null||mapping.getPoints()==null)return false;
        for(var p:mapping.getPoints())
            if(p.isEnabled()&&"ropeTension".equals(p.getField())&&p.getIndex()==slot)return true;
        return false;
    }
}
