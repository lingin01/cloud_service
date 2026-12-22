package com.company.project.service.cleaning;

import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Event;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

/** 每个来源、每条消费通道独立判断。只修正展示和留点输入，原始帧及控制判断保持原样。 */
final class EncoderHealth {
    private static final Duration HOLD=Duration.ofSeconds(3), MAX_GAP=Duration.ofSeconds(5);
    // 仅用原始点的观测时刻计时。disconnected 表示两次观测之间缺乏连续证据。
    record Episode(String id, String cause, BigDecimal frozenCount, Instant start, long firstSequence,
                   Instant confirmed, long knownMillis, boolean gap, int reference) {}
    record Track(BigDecimal count, Instant at, Instant movingSince, long firstSequence,
                 Episode episode, boolean disconnected, Instant zeroSince) {}
    record Recovery(Instant at, BigDecimal height) {}
    record State(String session, Long mapping, Instant last, long sequence, Map<String,Track> tracks,
                 Long policy, Map<Integer,Recovery> recovery, Set<String> excluded) {}
    private final Map<Integer,Recovery> recovery=new HashMap<>();
    private Long policy;
    private record Change(int slot,String reason,Episode episode,BigDecimal count,Instant at) {}
    private final Map<String,Track> tracks=new HashMap<>();
    private final Set<String> unavailable=new HashSet<>();
    private final List<Change> changes=new ArrayList<>();
    private String session;
    private Long mapping;
    private Instant last;
    private long sequence;

    State checkpoint() { return new State(session,mapping,last,sequence,Map.copyOf(tracks),policy,Map.copyOf(recovery),Set.copyOf(unavailable)); }
    void restore(State state) {
        if (state==null) return;
        session=state.session();mapping=state.mapping();last=state.last();sequence=state.sequence();
        tracks.clear();tracks.putAll(state.tracks());
        policy=state.policy();
        unavailable.clear();
        if (state.excluded()!=null) unavailable.addAll(state.excluded());
        recovery.clear();
        if (state.recovery()!=null) recovery.putAll(state.recovery());
    }

    synchronized void observe(PlcDeviceSnapshotBo raw,TelemetrySample sample) {
        observe(raw,sample,false);
    }

    synchronized void observe(PlcDeviceSnapshotBo raw,TelemetrySample sample,boolean requireStable) {
        var acq=raw.acquisition();
        boolean sameSession=Objects.equals(policy,acq.policyVersion()) && Objects.equals(session,acq.sessionId()) && Objects.equals(mapping,acq.mappingVersion());
        if (last!=null && (raw.sampledAt().isBefore(last) || sameSession && raw.sequence()<=sequence)) return;
        changes.clear();
        if (!sameSession || !raw.online() || last!=null && Duration.between(last,raw.sampledAt()).compareTo(MAX_GAP)>0)
        {
            tracks.replaceAll((id,t)->interrupt(t));
            recovery.clear();
        }
        policy=acq.policyVersion();
        session=acq.sessionId();mapping=acq.mappingVersion();last=raw.sampledAt();sequence=raw.sequence();
        unavailable.clear();
        if (!raw.online()) return;
        var points=new HashMap<String,PlcDeviceSnapshotBo.Point>();
        for (var p:raw.points()) {
            if ("encoderCount".equals(p.field())) points.put(p.winchId(),p);
            else if ("winchHeight".equals(p.field())) points.putIfAbsent(p.winchId(),p);
        }
        int slot=0,donor=0;
        for (var w:sample.winches()) {
            slot++;
            String id=w.winchId();
            var p=points.get(id);
            boolean usable=usable(raw,sample,w,p);
            var old=tracks.get(id);
            if (p!=null && "encoderCount".equals(p.field()) && fresh(p,last)) {
                var at=p.observedAt()==null?last:p.observedAt();
                boolean moving=w.online() && !"STOP".equals(w.direction())
                        && (w.running() || "UP".equals(w.direction()) || "DOWN".equals(w.direction()));
                if (old==null || at.isAfter(old.at())) {
                    tracks.put(id,advance(raw.deviceId(),slot,old,count(p),at,moving,usable,requireStable,w));
                } else if (!moving && old.movingSince()!=null) {
                    // 状态组可先收到停机反馈，即使仍携带上一帧计数，也要取消未确认的停滞计时。
                    tracks.put(id,new Track(old.count(),old.at(),null,0,old.episode(),old.disconnected(),old.zeroSince()));
                }
            } else if (old!=null && !old.disconnected()) {
                recovery.remove(slot);
                tracks.put(id,interrupt(old));
            }
            if (requireStable && p!=null && p.observedAt()!=null && old!=null && !p.observedAt().isAfter(old.at()))
                usable=false;
            var track=tracks.get(id);
            if (!usable || track!=null && track.episode()!=null) unavailable.add(id);
            else if (donor==0) donor=slot;
        }
        // 先完成所有轴的判定，再选择同批参考，避免相互借用。
        for (int i=0;i<sample.winches().size();i++) {
            String id=sample.winches().get(i).winchId();
            var t=tracks.get(id);
            if (t==null || t.episode()==null || t.disconnected()) continue;
            var e=t.episode();
            if (e.reference()==donor) continue;
            var updated=new Episode(e.id(),e.cause(),e.frozenCount(),e.start(),e.firstSequence(),e.confirmed(),e.knownMillis(),e.gap(),donor);
            tracks.put(id,new Track(t.count(),t.at(),t.movingSince(),t.firstSequence(),updated,false,t.zeroSince()));
            if (e.reference()>=0 && changes.stream().noneMatch(c->c.episode().id().equals(e.id())))
                changes.add(new Change(i+1,"REFERENCE",updated,t.count(),t.at()));
        }
    }

    private static Track interrupt(Track t) {
        return new Track(t.count(),t.at(),null,0,t.episode(),true,null);
    }

    private Track advance(String device,int slot,Track old,BigDecimal value,Instant at,boolean moving,boolean valid,boolean requireStable,TelemetrySample.WinchSample axis) {
        boolean continuous=old!=null && !old.disconnected() && Duration.between(old.at(),at).compareTo(MAX_GAP)<=0;
        boolean zero=value.signum()==0;
        boolean same=continuous && old.count().compareTo(value)==0;
        // 重现后又读零时仍跟踪同一异常，但连续读零的三秒须重新计算。
        Instant zeroSince=!zero ? null : same && old.zeroSince()!=null ? old.zeroSince() : at;
        boolean carry=moving && same && old.movingSince()!=null && !zero;
        Instant since=moving && !zero?(carry?old.movingSince():at):null;
        long first=carry?old.firstSequence():sequence;
        Episode e=old==null?null:old.episode();
        if (e!=null && e.confirmed()==null && !continuous) {
            changes.add(new Change(slot,"INTERRUPTED",e,old.count(),at));
            e=null;
        }
        if (e!=null) {
            long elapsed=e.knownMillis()+(continuous?at.toEpochMilli()-old.at().toEpochMilli():0);
            Instant confirmed=e.confirmed();
            boolean recovered=valid && !zero && (e.frozenCount()==null || value.compareTo(e.frozenCount())!=0);
            if (requireStable && recovered) {
                var prior=recovery.put(slot,new Recovery(at,axis.heightMeters()));
                boolean stable=continuous && prior!=null && prior.at().equals(old.at())
                        && ForceDetailRetention.plausible(prior.height(),prior.at(),axis.heightMeters(),at);
                if (stable) {
                    var delta=axis.heightMeters().subtract(prior.height());
                    int sign=delta.abs().compareTo(new BigDecimal("0.005"))<=0?0:delta.signum();
                    stable=sign==0 && "STOP".equals(axis.direction()) || sign>0 && "UP".equals(axis.direction())
                            || sign<0 && "DOWN".equals(axis.direction());
                }
                if (!stable) {
                    if (prior==null) changes.add(new Change(slot,"REAPPEARED",e,value,at));
                    return new Track(value,at,since,first,new Episode(e.id(),e.cause(),e.frozenCount(),e.start(),
                            e.firstSequence(),confirmed,elapsed,e.gap()||!continuous,e.reference()),false,null);
                }
                changes.add(new Change(slot,"STABLE",e,value,at));
            }
            recovery.remove(slot);
            boolean confirm=confirmed==null && zero && Duration.between(zeroSince,at).compareTo(HOLD)>=0;
            if (confirm) confirmed=at;
            e=new Episode(e.id(),e.cause(),e.frozenCount(),e.start(),e.firstSequence(),confirmed,elapsed,e.gap()||!continuous,e.reference());
            if (recovered || confirmed==null && !zero) {
                changes.add(new Change(slot,recovered?"RECOVERED":"INTERRUPTED",e,value,at));
                e=null;
            } else if (confirm) changes.add(new Change(slot,"ZERO_OFFLINE",e,value,at));
            else if (!continuous) changes.add(new Change(slot,"RESUMED",e,value,at));
            else if (zero!=(old.count().signum()==0)) changes.add(new Change(slot,"CAUSE_CHANGE",e,value,at));
        }
        boolean frozen=since!=null && Duration.between(since,at).compareTo(HOLD)>=0;
        if (e==null && (zero || frozen)) {
            Instant start=zero?at:since;
            String identity=device+"/"+session+"/"+mapping+"/"+slot+"/"+first+"/"+start;
            String id=UUID.nameUUIDFromBytes(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
            e=new Episode(id,zero?"ZERO":"FROZEN",zero?null:value,start,first,zero?null:at,
                    at.toEpochMilli()-start.toEpochMilli(),false,-1);
            changes.add(new Change(slot,e.cause(),e,value,at));
        }
        return new Track(value,at,since,first,e,false,zeroSince);
    }

    static boolean usable(PlcDeviceSnapshotBo raw,TelemetrySample sample,TelemetrySample.WinchSample w,
                          PlcDeviceSnapshotBo.Point point) {
        return raw.online() && w.online() && w.heightValid() && w.heightMeters()!=null
                && !sample.retainedRealtimeValues().contains(w.winchId()+"/HEIGHT")
                && fresh(point,raw.sampledAt()) && (point.observedAt()!=null || raw.acquisition().mappingVersion()==null) && point.value()!=null
                && (!"encoderCount".equals(point.field()) || count(point).signum()!=0);
    }

    private static BigDecimal count(PlcDeviceSnapshotBo.Point p) {
        return p.rawValue()!=null?p.rawValue():p.value();
    }
    private static boolean fresh(PlcDeviceSnapshotBo.Point p,Instant now) {
        return p!=null && p.valid() && count(p)!=null && (p.observedAt()==null ||
                !p.observedAt().isAfter(now) && Duration.between(p.observedAt(),now).compareTo(MAX_GAP)<=0);
    }

    TelemetrySample forDisplayOrDetail(TelemetrySample sample) { return project(sample,false); }

    // 保留换算前后的证据。历史筛选只看有效标记，不能用异常轴的原值充当实测。
    TelemetrySample forHistory(TelemetrySample sample) { return project(sample,true); }

    private synchronized TelemetrySample project(TelemetrySample sample,boolean keepOriginal) {
        if (sample.sequence()!=sequence || !Objects.equals(last,sample.sampledAt())) return sample;
        var axes=new ArrayList<>(sample.winches());
        boolean changed=false;
        for (int i=0;i<axes.size();i++) {
            var w=axes.get(i);
            var t=tracks.get(w.winchId());
            if (!unavailable.contains(w.winchId()) && (t==null || t.episode()==null)) continue;
            boolean retained=sample.retainedRealtimeValues().contains(w.winchId()+"/HEIGHT");
            var original=keepOriginal || retained?w.heightMeters():null;
            axes.set(i,new TelemetrySample.WinchSample(w.winchId(),original,w.speed(),w.tensionAverage(),w.online(),w.running(),
                    w.faultCode(),w.torqueKg(),w.torqueValid(),false,w.speedValid(),w.status(),w.direction(),
                    w.validTensionCount(),w.displayTorqueKg(),w.signedTorqueKg()));
            changed=true;
        }
        return changed?sample.withWinches(List.copyOf(axes)):sample;
    }

    synchronized List<Event> transitions(String run,TelemetrySample sample) {
        if (sample.sequence()!=sequence || !Objects.equals(last,sample.sampledAt()) || changes.isEmpty()) return List.of();
        var events=new ArrayList<Event>();
        for (var c:changes) {
            var track=tracks.get(sample.winches().get(c.slot()-1).winchId());
            var e=track!=null && track.episode()!=null && track.episode().id().equals(c.episode().id())?track.episode():c.episode();
            String stage=switch(c.reason()) {
                case "ZERO" -> "读零异常，开始观察";
                case "ZERO_OFFLINE" -> "连续读零满3秒，确认离线";
                case "FROZEN" -> "运动中非零计数不变满3秒，确认离线";
                case "RESUMED" -> "恢复采样，编码器仍离线";
                case "CAUSE_CHANGE" -> "原码异常类型变化，继续计时";
                case "REFERENCE" -> "参考设备变化";
                case "REAPPEARED" -> "重新取得非零计数，稳定恢复待确认";
                case "STABLE" -> "连续两次本机读数与方向一致，确认稳定";
                case "INTERRUPTED" -> "读零观察中断，未确认离线";
                default -> e.confirmed()==null?"短时读零恢复，未离线":"编码器恢复，切回本机";
            };
            String key="ENCODER/"+c.slot()+"/"+c.reason();
            String identity=e.id()+"/"+session+"/"+sequence+"/"+key;
            String code="ENC-"+e.id()+"/"+UUID.nameUUIDFromBytes(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var facts=new LinkedHashMap<String,BigDecimal>();
            facts.put("encoderCount",c.count());facts.put("referenceSlot",BigDecimal.valueOf(e.reference()));
            facts.put("startEpochMs",BigDecimal.valueOf(e.start().toEpochMilli()));
            facts.put("firstSequence",BigDecimal.valueOf(e.firstSequence()));
            facts.put("sequence",BigDecimal.valueOf(sequence));
            facts.put("hasUnknownGap",e.gap()?BigDecimal.ONE:BigDecimal.ZERO);
            if(e.confirmed()!=null) {
                facts.put("confirmedEpochMs",BigDecimal.valueOf(e.confirmed().toEpochMilli()));
                facts.put("knownOfflineMs",BigDecimal.valueOf(e.knownMillis()));
            }
            String text="动力"+c.slot()+"号 "+stage+" 事件="+e.id()+" 会话="+session+" 原因="+e.cause()
                    +" 开始="+local(e.start())+" 当前="+local(c.at())+" 原码="+c.count()
                    +("RECOVERED".equals(c.reason())?" 恢复前参考=":" 参考=")+(e.reference()>0?e.reference()+"号":"无")
                    +(e.confirmed()==null?"":" 确认="+local(e.confirmed())+" 已知掉线="+BigDecimal.valueOf(e.knownMillis(),3)+"秒")
                    +(e.gap()?" 含未观测时段，已排除":"");
            events.add(new Event(code,sample.deviceId(),run,key,"ENCODER",null,c.slot(),"编码器",
                    text,false,null,c.at(),c.at(),1,sample,null,facts,c.at()));
        }
        changes.clear();
        return events;
    }
    private static java.time.LocalDateTime local(Instant at) {
        return LocalDateTime.ofInstant(at,ZoneId.of("Asia/Shanghai"));
    }
}
