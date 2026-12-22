package com.company.project.infrastructure.logging;

import java.util.concurrent.ConcurrentHashMap;
import java.time.*;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static com.company.project.infrastructure.logging.MaintenanceLog.*;

/** 按事务最终结果累计。帧数与数据库新增行数分开，重放命中检查点单独计数。 */
public final class DetailProgress {
    private static final ConcurrentHashMap<String,DetailProgress> ALL=new ConcurrentHashMap<>();
    private long batches,frames,skipped,failed;
    private final java.util.Set<String> unresolved=new java.util.LinkedHashSet<>();
    private String hour;
    private long slow,maximum,slowFrames;
    private Instant peak;
    private boolean overflow;
    synchronized String flushSlow(Instant now) {
        String current=time(now).substring(0,13);
        if(current.equals(hour))return null;
        var previous=hour;
        hour=current;
        if(slow==0)return null;
        String line=previous+" 时段明细慢写 "+slow+" 次，最慢 "+seconds(maximum)+"，发生于 "+time(peak)+"，最慢批次输入 "+slowFrames+" 帧";
        slow=maximum=slowFrames=0;
        return line;
    }
    synchronized void slow(String source,Instant now,long ms,int count) {
        var summary=flushSlow(now);
        if(summary!=null)SYSTEM.info("{} {}",source,summary);
        if(ms<3000)return;
        slow++;
        if(ms>maximum){maximum=ms;peak=now;slowFrames=count;}
    }
    synchronized boolean pending(String task){return unresolved.contains(task);}

    /** 仅统计已执行的点写入。按通道分开，不能据此推算净新增行数。 */
    public static final class Points {
        private final java.util.Map<String,Long> counts=new java.util.TreeMap<>();
        public void add(int slot,String channel,boolean usable){
            counts.merge("动力"+slot+"号/"+clean(channel)+(usable?"有效":"缺值或无效"),1L,Long::sum);
        }
    }
    private final Points committed=new Points();
    public static Points observe(String source,String task,long sequence,int count,boolean replay){
        if(source==null || !TransactionSynchronizationManager.isSynchronizationActive())return null;
        var points=new Points();
        long start=System.nanoTime();
        var p=ALL.computeIfAbsent(source,k->new DetailProgress());
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
            @Override public void afterCompletion(int status){
                p.complete(source,task,sequence,count,replay,status,(System.nanoTime()-start)/1000000,points);
            }
        });
        return points;
    }
    synchronized void complete(String source,long seq,int count,boolean replay,int status,long ms,Points points){
        complete(source,Long.toString(seq),seq,count,replay,status,ms,points);
    }
    synchronized void complete(String source,String task,long seq,int count,boolean replay,int status,long ms,Points points){
        finish(source,task,seq,count,replay,status,ms);
        if(!replay && status==TransactionSynchronization.STATUS_COMMITTED)
            points.counts.forEach((k,v)->committed.counts.merge(k,v,Long::sum));
    }
    synchronized void finish(String source,long seq,int count,boolean replay,int status,long ms){
        finish(source,Long.toString(seq),seq,count,replay,status,ms);
    }
    synchronized void finish(String source,String task,long seq,int count,boolean replay,int status,long ms){
        SYSTEM_DETAIL.info("{} 明细事务 批次={} 序号={} 输入帧={} 检查点重放={} 提交状态={} 耗时={} 毫秒",source,task,seq,count,replay,status,ms);
        if(status!=TransactionSynchronization.STATUS_COMMITTED){
            failed++;
            String result=status==TransactionSynchronization.STATUS_ROLLED_BACK?"已回滚":"提交结果待核对";
            if(unresolved.size()<4096){
                if(unresolved.add(task))SYSTEM.warn("{} 明细事务{}，序号 {}，输入 {} 帧，原批待核对",source,result,seq,count);
            }else if(!overflow){
                overflow=true;
                SYSTEM.warn("{} 未确认批次过多，后续逐批状态请核对技术明细",source);
            }
            return;
        }
        if(unresolved.remove(task))SYSTEM.info("{} 序号 {} 的原批{}，其他未核实批次仍待核对",source,seq,
                replay?"已核实提交检查点":"已重新提交");
        if(replay){skipped++;return;}
        batches++;frames+=count;
        slow(source,Instant.now(),ms,count);
    }
    synchronized String take(){
        if(batches+skipped+failed==0)return null;
        String s="明细事务提交 "+batches+" 批，提交批次含 "+frames+" 个输入帧，检查点重复跳过 "+skipped+" 批，未确认成功 "+failed+" 批";
        if(!committed.counts.isEmpty()){
            s+="，已提交点写入次数（含更新） "+committed.counts;
            committed.counts.clear();
        }
        batches=frames=skipped=failed=0;
        return s;
    }
    private final java.util.Map<String,Long> decisions=new java.util.TreeMap<>();
    public static void selection(String source,int slot,String reason){
        if(source==null)return;
        var p=ALL.computeIfAbsent(source,k->new DetailProgress());
        synchronized(p){p.decisions.merge("动力"+slot+"号"+reason,1L,Long::sum);}
    }
    private synchronized String takeDecisions(){
        String s=decisions.toString();decisions.clear();return s;
    }
    public static void report(){
        ALL.forEach((source,p)->{
            String summary=p.flushSlow(Instant.now());
            if(summary!=null)SYSTEM.info("{} {}",source,summary);
            String s=p.take();if(s!=null)PIPE.info("{} {}",source,s);
            String d=p.takeDecisions();if(!"{}".equals(d))PIPE.info("{} 本段选点分类次数（同帧可涉及多轴） {}",source,d);
        });
    }
}
