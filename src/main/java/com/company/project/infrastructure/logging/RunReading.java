package com.company.project.infrastructure.logging;

import com.company.project.domain.bo.telemetry.RunHistoryBo.Event;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;
import com.company.project.domain.bo.telemetry.RunHistoryBo;
import com.company.project.domain.bo.plc.FieldPointLog;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import static com.company.project.infrastructure.logging.MaintenanceLog.*;

/** 只消费跟踪器、现场点位和事务回调已经确认的事实，不访问 PLC 或业务表。 */
final class RunReading {
    static final RunReading LIVE=new RunReading(null);
    private final Consumer<String> output;
    RunReading(Consumer<String> output){this.output=output;}
    static final class State {
        public Map<String,Round> rounds=new LinkedHashMap<>();
        public Map<String,String> current=new HashMap<>();
        public Map<String,Map<Integer,String>> offline=new HashMap<>();
        public Set<String> recovered=new LinkedHashSet<>();
        public Set<String> stages=new LinkedHashSet<>();
        public Map<String,String> done=new LinkedHashMap<>();
    }
    static final class Round {
        public String started,day,hour,confirmed,min,max,phase;
        public int groups,waves;
        public long longest;
        public boolean incomplete,ascent;
        public RunImpact impact=new RunImpact();

        Round copy(){
            var result=new Round();
            result.started=started;result.day=day;result.hour=hour;result.confirmed=confirmed;
            result.min=min;result.max=max;result.phase=phase;result.groups=groups;result.waves=waves;
            result.longest=longest;result.incomplete=incomplete;result.ascent=ascent;
            result.counts.putAll(counts);result.brief.putAll(brief);result.peak.putAll(peak);
            result.carried.addAll(carried);result.impact=impact.copy();
            return result;
        }
        public Map<Integer,Integer> counts=new TreeMap<>(),brief=new TreeMap<>();
        public Map<Integer,Long> peak=new TreeMap<>();
        public Set<Integer> carried=new TreeSet<>();
    }
    State state=new State();
    long revision;
    long urgent;
    private final Set<String> resumed=new HashSet<>();
    synchronized void restore(State restored){
        // 小结文件不能代替业务跟踪器开轮。等原运行身份得到确认后再关联新事件。
        restored.current.clear();
        for(var round:restored.rounds.values()){
            round.incomplete=true;
            round.impact.interrupt();
        }
        state=restored;
    }
    private static String id(String device,String code){return device+"|"+code;}
    private static <T> void bound(Collection<T> values,int max){
        if(values.size()>max){var it=values.iterator();it.next();it.remove();}
    }
    private Map<Integer,String> active(String source){
        return state.offline.computeIfAbsent(source,s->new TreeMap<>());
    }
    // 启动时间和正文一起进入异步队列，切卷时不访问可能已切到下一轮的状态。
    private void emit(Round r,String line){
        if(output!=null)output.accept(line);
        else if(r!=null&&r.started!=null)FIELD.atInfo().addKeyValue("runStart",r.started).log("{}",line);
        else FIELD.info("{}",line);
    }
    private void write(String source,Round r,Instant at,String msg){
        var stamp=time(at);
        if(r!=null&&r.started!=null&&at!=null){
            String day=stamp.substring(0,10);
            if(r.day==null||day.compareTo(r.day)>0){
                emit(r,stamp+" 【续记】"+r.started+" 启动，"+open(source));
                r.day=day;
            }
        }
        String body=(r==null?"【未归组】":"")+msg;
        if(state.current.size()>1)body+="（设备 "+clean(source)+"）";
        emit(r,stamp+" "+body);
    }
    private String open(String source){
        var a=active(source);
        return a.isEmpty()?"无已记录的未恢复项。":axes(a.keySet())+"编码器未确认恢复。";
    }
    private String axes(Collection<Integer> list){
        return "动力"+String.join("、",list.stream().map(i->i+"号").toList());
    }
    synchronized void start(String device,String code,Instant at,boolean resume){
        if(at==null||code==null)return;
        String key=id(device,code);
        if(state.done.containsKey(key))return;
        var r=state.rounds.computeIfAbsent(key,k->new Round());
        if(!resume && r.started!=null)return;
        if(resume && resumed.contains(key) && Objects.equals(r.started,time(at)))return;
        if(r.started!=null&&!r.started.equals(time(at))){
            write(device,null,at,"运行身份与原启动时间不一致，待核对。");return;
        }
        state.current.put(device,key);
        r.started=time(at);
        r.day=r.started.substring(0,10);
        r.carried.addAll(active(device).keySet());
        if(resume){
            resumed.add(key);
            r.incomplete=true;
            r.impact.interrupt();
            var now=Instant.now();
            r.day=time(now).substring(0,10);
            write(device,r,now,"【续记】"+r.started+" 启动，重启期间记录不完整。"+open(device));
        }else write(device,r,at,"【启动】已确认设备开始运行。"+(r.carried.isEmpty()?"":axes(r.carried)+"编码器异常从上次延续。"));
        urgent=++revision;
    }
    private static String episode(Event event){
        return Objects.toString(event.eventCode(),"").split("/",2)[0];
    }
    private String recoveryId(Event e){
        return e.deviceId()+"|"+e.winchSlot()+"|"+episode(e);
    }
    private boolean recover(Event e){
        if(episode(e).isEmpty())return false;
        if(!state.recovered.add(recoveryId(e)))return false;
        bound(state.recovered,4096);
        // 迟到的恢复只能解除同一异常，不能清除该轴后续的新离线。
        if(active(e.deviceId()).remove(e.winchSlot(),episode(e)))urgent=revision;
        return true;
    }
    private void supplement(Event e,String started){
        String msg="收到较晚提交的"+(e.winchSlot()>0?"动力"+e.winchSlot()+"号":"")+"事件，详情见技术资料。";
        var facts=e.faultDetails();
        if("ENCODER".equals(e.sourceKind()) && Objects.toString(e.sourceKey(),"").endsWith("/RECOVERED")
                && facts!=null && facts.containsKey("confirmedEpochMs")){
            if(!recover(e))return;
            var duration=facts.get("knownOfflineMs");
            msg="动力"+e.winchSlot()+"号编码器已确认恢复，切回本机高度"
                    +(duration==null?"":"，已观测异常 "+seconds(duration.longValue()))
                    +(facts.getOrDefault("hasUnknownGap",BigDecimal.ZERO).signum()==0?"":"，观测有缺口")+"。";
        }
        write(e.deviceId(),newRoundForNote(e.firstObservedAt()),e.firstObservedAt(),"【补记】"+started+" 启动，"+msg);
    }

    private record Group(String device,String run,Instant at,String frame,String reason,String reference,
                         boolean gap,String start,String duration,String text){}
    synchronized void events(List<Event> events){
        Map<Group,SortedSet<Integer>> batch=new LinkedHashMap<>();
        for(Event e:events){
            if(e==null||e.firstObservedAt()==null)continue;
            String device=e.deviceId(),key=id(device,e.recordCode());
            if(e.eventCode()!=null){
                if(!state.stages.add(id(device,e.eventCode())+"|"+e.revision()))continue;
                bound(state.stages,4096);
            }
            revision++;
            var r=state.rounds.get(key);
            if(state.done.containsKey(key)){
                supplement(e,state.done.get(key));
                continue;
            }
            if(!"ENCODER".equals(e.sourceKind())){
                if("PLC".equals(e.sourceKind())&&r!=null){
                    if(Objects.equals(r.phase,e.sourceKey()))continue;
                    r.phase=e.sourceKey();
                }
                write(device,r,e.firstObservedAt(),"【状态】"+MaintenanceLine.safe(e.content()));continue;
            }
            String code=Objects.toString(e.eventCode(),""),source=Objects.toString(e.sourceKey(),"");
            String episode=episode(e),reason=source.substring(source.lastIndexOf('/')+1);
            var f=e.faultDetails()==null?Map.<String,BigDecimal>of():e.faultDetails();
            String frame=Objects.toString(f.get("sequence"),code);
            var ref=f.get("referenceSlot");
            boolean gap=f.getOrDefault("hasUnknownGap",BigDecimal.ZERO).signum()!=0;
            boolean confirmed=f.containsKey("confirmedEpochMs");
            var start=f.get("startEpochMs");var ms=f.get("knownOfflineMs");
            String reference=ref!=null&&ref.signum()>0?"暂用动力"+ref.intValue()+"号同期高度":"无可用参考，本机高度不可用";
            int slot=e.winchSlot();
            var active=active(device);
            String text;
            switch(reason){
                case "ZERO" -> {
                    if(encoderObservation(e))continue;
                    text="首次读零，"+reference;
                }
                case "ZERO_OFFLINE","FROZEN" -> {
                    if(state.recovered.contains(recoveryId(e))||episode.equals(active.put(slot,episode)))continue;
                    urgent=revision;
                    if(r!=null)r.counts.merge(slot,1,Integer::sum);
                    text=(reason.equals("FROZEN")?"运动中计数持续不变":"连续读零")+"，确认离线，"+reference;
                }
                case "RECOVERED" -> {
                    if(!confirmed&&encoderObservation(e)&&start!=null){
                        if(r==null){
                            String hour=time(e.firstObservedAt()).substring(0,13);
                            r=state.rounds.computeIfAbsent(id(device,"idle-"+hour),k->new Round());
                            r.hour=hour;
                        }
                        long length=e.firstObservedAt().toEpochMilli()-start.longValue();
                        if(length>=0){
                            r.brief.merge(slot,1,Integer::sum);
                            r.peak.merge(slot,length,Math::max);continue;
                        }
                    }
                    if(confirmed){
                        if(!recover(e))continue;
                        if(r!=null&&ms!=null)r.longest=Math.max(r.longest,ms.longValue());
                    }
                    text=(confirmed?"恢复，切回本机高度":"读数已恢复，未确认离线")
                            +(ms==null?"":"，已观测异常 "+seconds(ms.longValue()))
                            +(gap?"，观测有缺口，实际时长待核对":"");
                }
                case "REFERENCE" -> text="参考变化，"+reference;
                case "INTERRUPTED" -> {text="观察中断，恢复情况待核对";if(r!=null)r.incomplete=true;}
                case "RESUMED" -> text="恢复观测，仍离线，"+reference;
                case "CAUSE_CHANGE","REAPPEARED","STABLE" -> {continue;}
                default -> text="状态待核对，请查现场行为明细";
            }
            boolean recovery=reason.equals("RECOVERED");
            var group=new Group(device,key,e.firstObservedAt(),frame,reason,recovery?"":reference,gap,
                    recovery?Objects.toString(start,code):"",recovery?Objects.toString(ms,code):"",text);
            batch.computeIfAbsent(group,g->new TreeSet<>()).add(slot);
        }
        batch.forEach((g,slots)->{
            var r=state.rounds.get(g.run);
            if(r!=null&&(g.reason.equals("ZERO_OFFLINE")||g.reason.equals("FROZEN")))r.groups++;
            write(g.device,r,g.at,(g.reason.equals("RECOVERED")?"【恢复】":"【异常】")+axes(slots)+"编码器"+g.text+"。");
        });
    }
    private static Round newRoundForNote(Instant at){
        Round r=new Round();r.day=time(at).substring(0,10);return r;
    }
    private static String brief(Round r){
        var text=new StringBuilder();
        for(var e:r.brief.entrySet())text.append("动力").append(e.getKey()).append("号短时读零 ").append(e.getValue())
                .append(" 次，最长 ").append(seconds(r.peak.get(e.getKey()))).append("，未确认离线。");
        return text.toString();
    }
    private static String waves(Round r){
        return r.waves==0?"":"排程波动 "+r.waves+" 段，范围 "+r.min+" 至 "+r.max+"，最后稳定值 "+Objects.toString(r.confirmed,"待核对")+"。";
    }
    synchronized void flushHours(Instant now){
        String current=time(now).substring(0,13);
        for(var entry:new ArrayList<>(state.rounds.entrySet())){
            var r=entry.getValue();
            if(r.hour==null||r.hour.compareTo(current)>=0)continue;
            write(entry.getKey().split("\\|",2)[0],null,now,r.hour+" 时段，"+brief(r)+waves(r));
            state.rounds.remove(entry.getKey());revision++;
        }
    }
    synchronized void schedule(String device,Instant at,FieldPointLog.ScheduleSummary s){
        String hour=time(at).substring(0,13);
        var r=state.rounds.get(state.current.get(device));
        if(r==null){
            r=state.rounds.computeIfAbsent(id(device,"idle-"+hour),k->new Round());
            r.hour=hour;
        }
        r.waves++;r.confirmed=s.confirmed();
        if(r.min==null||s.minimum().compareTo(r.min)<0)r.min=s.minimum();
        if(r.max==null||s.maximum().compareTo(r.max)>0)r.max=s.maximum();
        revision++;
        if(s.confirmed()==null)write(device,r.started==null?null:r,at,"【异常】排程尚未确认，最后读数 "+s.last()+"。");
    }
    synchronized void issue(String source,String code,Instant at,String key,String title,boolean present,String effect){
        if(code==null||at==null)return;
        var r=state.rounds.get(id(source,code));
        if(r==null || r.started==null || time(at).compareTo(r.started)<0)return;
        if(r.impact.update(key,title,at,present,effect))urgent=++revision;
    }
    synchronized void point(String source,Instant at,String text){
        var r=state.rounds.get(state.current.get(source));
        if(r==null||r.started==null||time(at).compareTo(r.started)<0)emit(null,time(at)+" "+text);
        else write(source,r,at,text);
    }
    synchronized void rope(String source,String code,Instant at,String text){
        write(source,state.rounds.get(id(source,code)),at,text);
    }
    synchronized void complete(Run run){
        String source=run.deviceId(),key=id(source,run.recordCode());
        if(state.done.containsKey(key)||run.startedAt()==null)return;
        var r=state.rounds.get(key);
        if(r==null){
            r=new Round();r.started=time(run.startedAt());r.day=r.started.substring(0,10);r.incomplete=true;
            state.rounds.put(key,r);
        }
        Instant at=Objects.requireNonNullElse(run.endedAt(),Objects.requireNonNullElse(run.observedThrough(),run.startedAt()));
        if(RunHistoryBo.ASCENT_ARCHIVED.equals(run.endReason())){
            if(!r.ascent)write(source,r,at,"【状态】上行已归档，本轮仍在运行。");
            r.ascent=true;revision++;return;
        }
        if(!Set.of("ENDED","INTERRUPTED").contains(run.state()))return;
        String result="INTERRUPTED".equals(run.state())?"运行中断":switch(Objects.toString(run.result(),"")){
            case "NORMAL_COMPLETED"->"清洗已完成";
            case "ABNORMAL_ENDED"->"异常结束";
            default->"结果待核对";
        };
        StringBuilder msg=new StringBuilder("【小结】").append(r.started).append(" 启动，").append(result).append("。");
        if(r.incomplete)msg.append("记录不完整。");
        if(!active(source).isEmpty())msg.append(open(source)).append("最后观测 ").append(time(run.observedThrough())).append("。");
        if(r.groups>0){
            msg.append("编码器离线共 ").append(r.groups).append(" 组，");
            r.counts.forEach((slot,count)->msg.append("动力").append(slot).append("号 ").append(count).append(" 次，"));
            if(r.longest>0)msg.append("已观测最长 ").append(seconds(r.longest)).append("，");
            msg.append(active(source).isEmpty()&&!r.incomplete?"均已恢复。":"请核对异常记录。");
        }
        write(source,r,at,msg.append(brief(r)).append(waves(r)).append(r.impact.summary()).toString());
        resumed.remove(key);
        state.current.remove(source,key);
        state.rounds.remove(key);
        state.done.put(key,r.started);
        bound(state.done.keySet(),1024);
        urgent=++revision;
    }
}
