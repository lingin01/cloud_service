package com.company.project.service.cleaning;

import com.company.project.domain.bo.plc.FieldPointLog;
import com.company.project.domain.bo.plc.FieldFaultSignals;
import com.company.project.domain.bo.plc.FieldPointLog.PointObservation;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import static com.company.project.infrastructure.logging.MaintenanceLog.*;
import java.time.*;
import java.util.*;

/** 只解释实际读到的变化。断线或时间倒退时清除跨事件计时。由单个历史写入线程使用。 */
public final class FieldReading {
    private static final class State {
        Instant disconnected,last;
        String session,phase;
        boolean reconnected;
        final Map<String,Instant> released=new HashMap<>();
    }
    private final Map<String,State> sources=new HashMap<>();
    private static String label(String s){
        if(FieldFaultSignals.monitored(s))return FieldFaultSignals.label(s);
        return switch(s){
            case "D200","M60","M61" -> "点位";
            default -> FieldEventNames.label(s).isBlank()?"点位":FieldEventNames.label(s);
        };
    }
    private static String value(String s,PointObservation p){
        String v=p.rawValue();
        if(v==null || v.isBlank())return "未读到";
        String name=switch(s){
            case "D201" -> switch(v){case "1"->"运行";case "2"->"待机";case "3"->"检修";case "4"->"故障";case "7"->"顶部停留";default->"";};
            case "M10" -> switch(v){case "1"->"自动";case "0"->"手动";default->"";};
            default -> "";
        };
        if(!name.isEmpty())return v+"（"+name+"）";
        if(p.value()!=null && p.unit()!=null && !p.unit().isBlank() && s.startsWith("D"))
            return v+"（换算 "+p.value().stripTrailingZeros().toPlainString()+" "+p.unit()+"）";
        return v;
    }
    private static String group(String s){
        if(s.matches("M(412|40[2468])"))return "上行反馈";
        if(s.matches("M(401|40[3579])"))return "下行反馈";
        if(Set.of("D201","D20","D21","M204","M106").contains(s))return "运行状态与排程";
        if(s.matches("D(9[012]|10[0-9]|11[0-4])"))return "运行参数";
        if(Set.of("M100","M201","M202","M203").contains(s))return "行程触发与同步";
        return label(s);
    }
    /** 用首次有效读数到本次变化的点位时间差，不能把批次落盘时间当作设备动作时间。 */
    static String previousState(String symbol,PointObservation old,PointObservation current,boolean rawLog) {
        if (old==null) return "";
        if (old.interrupted() || current.interrupted()) return "（观测有缺口，无法确认持续时长）";
        boolean show=FieldFaultSignals.monitored(symbol) ? FieldFaultSignals.active(symbol,old.rawValue())
                : ("1".equals(old.rawValue()) && (symbol.startsWith("M") || symbol.startsWith("X") || symbol.startsWith("Y")))
                || ("D201".equals(symbol) && "7".equals(old.rawValue()));
        var end=current.observedAt();
        if (!show || old.since()==null || end==null || end.isBefore(old.since())) return "";
        long millis=Duration.between(old.since(),end).toMillis();
        return "（从 "+time(old.since())+" 起连续读到 "+symbol+"="+old.rawValue()
                +"，持续 "+FieldPointLog.durationText(millis)+(rawLog?"，"+millis+" 毫秒":"")+"）";
    }

    public List<String> lines(FieldPointLog e,String run){
        if (e.schedule()!=null) return List.of(clean(time(e.observedAt())+" "+e.sourceCode()
                +(run==null?"":" 第"+run+"轮")+" "+e.schedule().description()+"。"));
        var st=sources.computeIfAbsent(e.sourceCode(),k->new State());
        if(st.last!=null && e.observedAt().isBefore(st.last)){st=new State();sources.put(e.sourceCode(),st);}
        if(!Objects.equals(e.session(),st.session)){st.released.clear();st.phase=null;st.reconnected=false;}
        st.session=e.session();st.last=e.observedAt();
        String prefix=clean(e.sourceCode())+(run==null?" 轮号未关联":" 第"+clean(run)+"轮")+" ";
        if("LINK".equals(e.kind())){
            var now=e.afterState().get("通信");if(now==null)return List.of();
            String msg="通信"+now.rawValue();
            var old=e.beforeState().get("通信");
            if(old!=null)msg+="，上次有效观测 "+time(old.observedAt());
            if("恢复".equals(now.rawValue())){
                if(st.disconnected!=null)msg+="，距断开记录 "+FieldPointLog.durationText(Duration.between(st.disconnected,e.observedAt()).toMillis());
                st.disconnected=null;st.reconnected=true;
            }else{st.disconnected=e.observedAt();st.reconnected=false;}
            st.phase=null;st.released.clear();
            return List.of(time(e.observedAt())+" "+prefix+msg+"。");
        }
        var symbols=new HashMap<String,String>();
        e.groups().values().forEach(g->g.points().forEach(p->symbols.put(p.pointId(),p.symbol())));
        record Group(Instant at,String topic,boolean first){}
        var groups=new LinkedHashMap<Group,List<String>>();
        var notes=new LinkedHashMap<Group,Set<String>>();
        for(var item:new TreeMap<>(e.afterState()).entrySet()){
            String id=item.getKey(),s=Objects.requireNonNullElse(symbols.get(id),id);
            var p=item.getValue();var old=e.beforeState().get(id);
            if(old!=null && Objects.equals(old.rawValue(),p.rawValue()) && e.requestId()==null)continue;
            var at=Objects.requireNonNullElse(p.observedAt(),e.observedAt());
            boolean readback=e.parameterPoint(id);
            var g=new Group(at,readback?"参数回读":group(s),old==null);
            var note=notes.computeIfAbsent(g,k->new LinkedHashSet<>());
            String v=p.rawValue(),title=label(s)+"（"+s+"）";
            String detail=title+(old==null?"="+value(s,p):"："+value(s,old)+"→"+value(s,p));
            if (("D20".equals(s)||"D21".equals(s)) && old!=null && p.since()!=null && p.since().isBefore(at))
                detail+="（"+time(p.since())+" 首次读到，现已稳定）";
            if("D201".equals(s))st.phase=v;
            if(s.matches("Y[0-7]+"))note.add("输出反馈，机械动作待核实");
            if(old!=null){
                if("D201".equals(s))note.add("系统转为"+value(s,p));
                else if("M204".equals(s)&&"1".equals(v))note.add("PLC 本轮完成反馈置位");
                else if(s.equals("M330")||s.equals("M331")){
                    if("0".equals(v)){
                        note.add(("7".equals(st.phase)?"顶部停留期间，":"")+label(s)+"信号撤销");
                        if(!p.interrupted())st.released.put(s,at);else st.released.remove(s);
                    }else if("1".equals(v)){
                        Instant since=st.released.remove(s);
                        note.add(label(s)+"信号置位"+(since!=null&&!p.interrupted()&&!at.isBefore(since)?"，距撤销 "+FieldPointLog.durationText(Duration.between(since,at).toMillis()):""));
                    }
                }else if(g.topic().endsWith("行反馈"))note.add(g.topic()+("1".equals(v)?"置位":"0".equals(v)?"撤销":"变化"));

                if (FieldFaultSignals.monitored(s)) {
                    detail+="，"+FieldFaultSignals.state(s,v,old.rawValue());
                    if ("M3".equals(s) && "1".equals(v)) detail+="，设备停机";
                } else if (PlcReadSnapshotDto.fastInput(s)) {
                    if ("1".equals(v)) detail+="，信号接通";
                    if ("0".equals(v)) detail+="，信号断开";
                }
                detail+=previousState(s,old,p,false);
            } else if (FieldFaultSignals.monitored(s)) {
                detail+="，"+FieldFaultSignals.state(s,v,null);
            }
            groups.computeIfAbsent(g,k->new ArrayList<>()).add(detail);
        }
        var result=new ArrayList<String>();
        for(var entry:groups.entrySet()){
            var g=entry.getKey();String summary=String.join("，",notes.get(g));
            if("参数回读".equals(g.topic()))summary="参数回读";
            else if(g.first())summary=st.reconnected?"恢复后首次读取":"首次读取";
            result.add(clean(time(g.at())+" "+prefix+(summary.isEmpty()?"":summary+"，")+String.join("，",entry.getValue())+"。"));
        }
        // 触发、解除和时长已写在各点的实际读取时刻。仅补充同批驱动器明细。
        String motorStatus=FieldFaultSignals.report(e).motorStatus();
        if(motorStatus!=null)result.add(clean(time(e.observedAt())+" "+prefix+motorStatus+"。"));
        return result;
    }
}
