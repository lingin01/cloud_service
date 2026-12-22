package com.company.project.service.cleaning;

import com.company.project.repository.cleaning.EvidenceCommitCheck.Period;
import java.nio.file.Path;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static com.company.project.service.cleaning.EvidenceDay.*;

/** 一份已核对的人工删除回执，只能说明同一批次、同一轮开轮日的原件为什么缺失。 */
record RemovedPrefix(String source, String recordKey, String runCode, UUID batch,
                     Instant start, Instant end, int components, int totals, int representatives) {
    private static final DateTimeFormatter FILE = DateTimeFormatter.ofPattern("uuuu.M.d.HH.mm", Locale.ROOT);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS' 北京时间'", Locale.ROOT)
            .withResolverStyle(java.time.format.ResolverStyle.STRICT);

    RemovedPrefix {
        check(source!=null && !source.isBlank() && recordKey!=null && RUN.matcher(recordKey).matches()
                && runCode!=null && !runCode.isBlank() && batch!=null && start!=null && end!=null
                && LocalDate.ofInstant(start,ZONE).plusDays(1).equals(LocalDate.ofInstant(end,ZONE))
                && components>0 && totals>0 && representatives>0, "人工删除回执不完整或非相邻跨日轮");
    }

    LocalDate firstDay() { return LocalDate.ofInstant(start,ZONE); }
    LocalDate lastDay() { return LocalDate.ofInstant(end,ZONE); }
    Instant midnight() { return lastDay().atStartOfDay(ZONE).toInstant(); }
    Path csv(Path folder) {
        return folder.resolve(firstDay().toString()).resolve(FILE.format(start.atZone(ZONE))+".csv");
    }
    Instant csvTime(String stamp) {
        var time=LocalDateTime.parse(stamp,TIME);
        check(firstDay().equals(time.toLocalDate()) || lastDay().equals(time.toLocalDate()),"跨日 CSV 日期不符");
        return time.atZone(ZONE).toInstant();
    }
    boolean tail(Path path) {
        String name=path.getFileName().toString();
        String expected="travel-"+lastDay()+"-"+batch+".jsonl";
        return name.equals(expected) || name.equals(expected+".gz");
    }
    boolean applies(SortedSet<LocalDate> dates, List<Path> paths, EvidenceSettlement plan) {
        if(plan==null || !dates.contains(lastDay()) || dates.contains(firstDay()))return false;
        long count=paths.stream().filter(this::tail).filter(p->!plan.active(p)).count();
        if(count==0)return false;
        check(count==1
                && new Period(start,end).equals(plan.periods().get(recordKey)), "跨日回执与行程或正式轮次不符");
        return true;
    }
    void checkAbsent(List<Path> paths) {
        String owner="owned-"+ForceDetailSpool.key(recordKey)+"-";
        for(Path path:paths) {
            String name=path.getFileName().toString();
            check(!name.startsWith(owner) && !name.startsWith("travel-"+firstDay()+"-")
                    && !name.startsWith("detail-"+firstDay()+"-"),"跨日开轮日原件仍在或有保护标记");
        }
    }
}
