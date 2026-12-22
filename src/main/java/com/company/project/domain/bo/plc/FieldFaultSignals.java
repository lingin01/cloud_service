package com.company.project.domain.bo.plc;

import java.util.*;
import static com.company.project.domain.bo.plc.FieldPointLog.*;

/** Only interprets stored observations. No control output or use of previous batches to identify a motor. */
public final class FieldFaultSignals {
    private FieldFaultSignals() {}
    private static final List<String> DRIVES=List.of("D126","D146","D166","D186");
    public static boolean motor(String s){return s!=null && ("M3".equals(s)||DRIVES.contains(s));}
    public static boolean monitored(String s){
        return motor(s)||"M302".equals(s)||"M303".equals(s)||"X7".equals(s);
    }
    public static boolean active(String s,String raw){return ("X7".equals(s)?"0":"1").equals(raw);}
    public static String label(String s){
        return switch(s){
            case "M3" -> "电机总故障";
            case "M302" -> "拉力过大停止";
            case "M303" -> "拉力过小停止";
            case "X7" -> "现场急停";
            default -> "动力"+(DRIVES.indexOf(s)+1)+"号驱动器报码";
        };
    }
    public static String state(String s,String value,String previous){
        if(!"0".equals(value)&&!"1".equals(value))return "其他报码，保留原值";
        if(active(s,value))return previous==null?"首次观测有效":"信号触发";
        return previous!=null && active(s,previous)?"信号解除":"信号未触发";
    }
    public record Observation(String symbol,String name,String previous,String raw,String state,
                              Long observedMillis,boolean gap){}
    public record Report(List<Observation> changes,String motorStatus){
        public String text(){
            var parts=new StringJoiner("，");
            changes.forEach(c->parts.add(c.name()+"（"+c.symbol()+"="+c.raw()+"）"+c.state()
                    +(c.gap()?"，观测有缺口，无法确认持续时长":c.observedMillis()==null?""
                    :"，"+c.symbol()+"="+c.previous()+" 持续 "+durationText(c.observedMillis())+"（"+c.observedMillis()+" 毫秒）")));
            if(motorStatus!=null)parts.add(motorStatus);
            return parts.toString();
        }
    }
    public static Report report(FieldPointLog event){
        var symbols=new HashMap<String,String>();
        var frame=new HashMap<String,String>();
        for(var g:event.groups().values()){
            for(var p:g.points()){
                if(!monitored(p.symbol()))continue;
                symbols.put(p.pointId(),p.symbol());
                if(g.sequence()==event.sequence() && Objects.equals(g.session(),event.session())
                        && "GOOD".equals(p.quality()) && p.rawValue()!=null)
                    frame.put(p.symbol(),p.rawValue().stripTrailingZeros().toPlainString());
            }
        }
        var changes=new ArrayList<Observation>();
        boolean motorChanged=false;
        for(var item:new TreeMap<>(event.afterState()).entrySet()){
            String id=item.getKey(),s=symbols.getOrDefault(id,id);
            if(!monitored(s))continue;
            var old=event.beforeState().get(id);
            var now=item.getValue();
            String raw=now.rawValue(),prior=old==null?null:old.rawValue();
            if(raw==null||raw.equals(prior))continue;
            boolean gap=now.interrupted()||old!=null && old.interrupted();
            Long duration=null;
            if(!gap && old!=null && active(s,prior) && old.since()!=null && now.observedAt()!=null && !now.observedAt().isBefore(old.since()))
                duration=java.time.Duration.between(old.since(),now.observedAt()).toMillis();
            changes.add(new Observation(s,label(s),prior,raw,state(s,raw,prior),duration,gap));
            frame.put(s,raw);
            motorChanged|=motor(s);
        }
        return new Report(List.copyOf(changes),motorChanged?motorStatus(frame):null);
    }
    private static String motorStatus(Map<String,String> frame){
        var codes=new StringJoiner("，");
        var drives=new StringJoiner("、");
        for(String s:DRIVES){
            codes.add(s+"="+frame.getOrDefault(s,"缺测"));
            if(active(s,frame.get(s)))drives.add("动力"+(DRIVES.indexOf(s)+1)+"号");
        }
        String summary=active("M3",frame.get("M3"))
                ?drives.length()==0?"电机故障，具体设备待核对":drives+"电机故障"
                :"0".equals(frame.get("M3"))?"总故障信号未触发":"总故障信号缺测，保留驱动器报码";
        return summary+"（M3="+frame.getOrDefault("M3","缺测")+"，"+codes+"）";
    }
}
