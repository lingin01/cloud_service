package com.company.project.infrastructure.logging;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import static com.company.project.infrastructure.logging.MaintenanceLog.*;

/** 仅记录本轮内已观察到的变化。每个通道只保留次数、最后一段和最长连续段。 */
final class RunImpact {
    public Map<String,Period> periods=new LinkedHashMap<>();
    public static final class Period {
        public String title,effect;
        public int count;
        public long begin,last,longest;
        public boolean open,gap,uncertain;
    }
    RunImpact copy(){
        var result=new RunImpact();
        periods.forEach((key,old)->{
            var p=new Period();
            p.title=old.title;p.effect=old.effect;p.count=old.count;p.begin=old.begin;
            p.last=old.last;p.longest=old.longest;p.open=old.open;p.gap=old.gap;p.uncertain=old.uncertain;
            result.periods.put(key,p);
        });
        return result;
    }
    boolean update(String key,String title,Instant at,boolean present,String effect){
        var p=periods.get(key);
        long now=at.toEpochMilli();
        if(p==null){
            if(!present)return false;
            p=new Period();
            periods.put(key,p);
        }else if(now<p.last || p.open==present)return false;
        p.last=now;
        p.open=present;
        if(present){
            p.count++;
            p.begin=now;
            p.title=title;
            p.effect=effect;
            p.gap=false;
            if("link".equals(key)||"sample".equals(key))interrupt(false);
        }else if(!p.gap){
            p.longest=Math.max(p.longest,now-p.begin);
        }
        return true;
    }
    void interrupt(){
        interrupt(true);
    }
    private void interrupt(boolean all){
        for(var e:periods.entrySet()){
            var p=e.getValue();
            if(p.open&&(all||!e.getKey().equals("link")&&!e.getKey().equals("sample"))){
                p.gap=true;
                p.uncertain=true;
            }
        }
    }
    String summary(){
        var out=new StringBuilder();
        for(var e:periods.entrySet()){
            var p=e.getValue();
            boolean gap=e.getKey().equals("link")||e.getKey().equals("sample");
            out.append(p.title).append(" ").append(p.count).append(" 段，");
            if(p.count>1)out.append("最近一段 ");
            out.append(time(Instant.ofEpochMilli(p.begin)));
            if(p.open)out.append(" 起，结束时未确认恢复");
            else out.append(" 至 ").append(time(Instant.ofEpochMilli(p.last))).append("，已恢复");
            if(p.longest>0)out.append(p.count>1?"，已知最长 ":"，历时 ").append(seconds(p.longest));
            if(p.uncertain)out.append("，观测中断，缺口不计入异常时长");
            if(!gap&&p.effect!=null&&!p.effect.isBlank())out.append("，发生时").append(p.effect);
            if(gap)out.append("，期间高度和拉力数据需核对");
            out.append("。");
        }
        return out.toString();
    }
}
