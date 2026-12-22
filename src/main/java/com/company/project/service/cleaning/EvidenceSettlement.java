package com.company.project.service.cleaning;

import com.company.project.repository.cleaning.EvidenceCommitCheck.Period;
import com.company.project.repository.cleaning.EvidenceCommitCheck.Run;
import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

import static com.company.project.service.cleaning.EvidenceDay.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 同一个原始文件可覆盖多轮，跨日轮还会连接多个自然日。只合并仍有归轮文件的区间。 */
record EvidenceSettlement(Map<String,Period> periods,Path logs,Instant now,String activeBatch) {
    private static LocalDate day(Instant time) {return LocalDate.ofInstant(time,ZONE);}

    boolean active(Path path) {
        return path.getFileName().toString().endsWith("-"+activeBatch+".jsonl")
                || path.getFileName().toString().endsWith("-"+activeBatch+".jsonl.gz");
    }

    List<SortedSet<LocalDate>> groups(SortedSet<LocalDate> dates,List<Path> paths) {
        return groups(dates,paths,day(now));
    }
    List<SortedSet<LocalDate>> groups(SortedSet<LocalDate> dates,List<Path> paths,LocalDate firstKept) {
        Set<String> owners=new HashSet<>();
        for(var path:paths) {
            var owner=OWNED.matcher(path.getFileName().toString());
            if(owner.matches() && !active(path))owners.add(owner.group(1));
        }
        // 合并重叠区间。已清掉的跨日轮不会再牵连次日新生成的独立批次。
        var boundaries=new TreeMap<LocalDate,LocalDate>();
        periods.forEach((key,period)->{
            var start=day(period.start());
            var end=day(period.end());
            if(start.isBefore(end) && owners.contains(ForceDetailSpool.key(key).toString()))
                boundaries.merge(start,end,(a,b)->a.isAfter(b)?a:b);
        });
        var result=new ArrayList<SortedSet<LocalDate>>();
        LocalDate through=LocalDate.MIN;
        var spans=boundaries.entrySet().iterator();
        var span=spans.hasNext()?spans.next():null;
        for(var date:dates) {
            if(date.isAfter(through))result.add(new TreeSet<>());
            result.get(result.size()-1).add(date);
            while(span!=null && !span.getKey().isAfter(date)) {
                if(span.getValue().isAfter(through))through=span.getValue();
                span=spans.hasNext()?spans.next():null;
            }
        }
        // 最后一组跨入保留期时整组顺延，避免扫描或移除前半段。
        if(!result.isEmpty() && !through.isBefore(firstKept))result.get(result.size()-1).add(through);
        return result;
    }

    void checkCoverage(String key,Set<LocalDate> travelDates) {
        checkCoverage(key,travelDates,null);
    }

    void checkCoverage(String key,Set<LocalDate> travelDates,RemovedPrefix removed) {
        var period=periods.get(key);
        check(period!=null && !period.start().isAfter(period.end()) && !period.end().isAfter(now),
                "未查到已结束的轮次区间 "+key);
        var start=day(period.start());
        var end=day(period.end());
        check(end.isBefore(day(now)),"轮次于当日结束，留至下一次每日核验 "+key);
        if(removed!=null && removed.recordKey().equals(key)) {
            check(new Period(removed.start(),removed.end()).equals(period) && Set.of(end).equals(travelDates),
                    "人工删除后的跨日行程不完整 "+key);
            return;
        }
        check(travelDates!=null && travelDates.contains(start) && travelDates.contains(end)
                && start.datesUntil(end).allMatch(travelDates::contains),"跨日轮次行程不完整 "+key);
    }

    private static final Pattern COMMITTED=Pattern.compile(
            "运行记录已提交 来源=(\\S+) 轮号=(\\S+) 轮次键=(\\S+) 阶段=TRAVEL_COMPLETED 状态=ENDED(?: |$)");

    /** 只承认 RunCommitStore 在事务成功回调中写出的整轮日志。补写可能晚于结束日。 */
    void verifyLogs(Map<String,Run> runs,RemovedPrefix removed) throws IOException {
        Path root=logs.resolve("运行资料");
        var missing=new HashSet<>(runs.keySet());
        LocalDate earliest=runs.keySet().stream().map(periods::get).map(p->day(p.end()))
                .min(LocalDate::compareTo).orElseThrow();
        var days=list(root);
        for(int i=days.size()-1;i>=0;i--) {
            var folder=days.get(i);
            String date=folder.getFileName().toString();
            if(!date.matches("\\d{4}-\\d{2}-\\d{2}") || date.compareTo(earliest.toString())<0
                    || date.compareTo(day(now).toString())>0 || !Files.isDirectory(folder,NOFOLLOW_LINKS))continue;
            var file=folder.resolve(date.replace('-','.')+"_采集队列与入库.log");
            if(Files.notExists(file,NOFOLLOW_LINKS))continue;
            EvidenceArchive.stat(file);
            try(var in=Files.newBufferedReader(file)) {
                String line;
                while((line=in.readLine())!=null) {
                    if(!line.contains("RunCommitStore - 运行记录已提交 "))continue;
                    var m=COMMITTED.matcher(line);
                    if(!m.find())continue;
                    String key=m.group(3);
                    if(missing.contains(key) && runs.get(key).source().equals(m.group(1))
                            && (removed==null || !removed.recordKey().equals(key) || removed.runCode().equals(m.group(2)))
                            && !LocalDate.parse(date).isBefore(day(periods.get(key).end())))
                        missing.remove(key);
                    if(missing.isEmpty())return;
                }
            }
        }
        throw new IllegalStateException("整轮提交日志未确认 "+missing);
    }
}
