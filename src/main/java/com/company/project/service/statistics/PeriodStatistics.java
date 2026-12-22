package com.company.project.service.statistics;
import com.company.project.infrastructure.logging.MaintenanceLog;

import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Period;
import com.company.project.domain.bo.plc.WorkTiming;
import com.company.project.repository.cleaning.RuntimeHistoryDao;
import java.math.*;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.function.BooleanSupplier;

/** 日报读取已保存代表点，月报合并日报，季、半年、年报合并月报。 */
public final class PeriodStatistics {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(PeriodStatistics.class);
    private static final BigDecimal HEIGHT_STEP = new BigDecimal("0.5");
    private final RuntimeHistoryDao dao;
    PeriodStatistics(RuntimeHistoryDao dao) { this.dao=dao; }
    /** 单次检查并处理一页，自动调度由 HistoryMaintenance 控制。 */
    synchronized void cycle() { cycle(Instant.now()); }

    synchronized void cycle(Instant now) {
        inspect(now,()->true);
        calculate(now);
    }

    static Instant businessDay(Instant now) {
        ZoneId zone=ZoneId.of("Asia/Shanghai");
        return now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant();
    }

    static Instant exclusiveDayEnd(Instant through){
        var zone=ZoneId.of("Asia/Shanghai");
        return through.minusNanos(1).atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant();
    }
    boolean inspect(Instant now,BooleanSupplier available) {
        dao.repairDisplayPeriods();
        if (!available.getAsBoolean()) return false;
        dao.reopenClosedDays(businessDay(now));
        return true;
    }

    record Result(boolean failed,boolean more) {}

    Result calculate(Instant now) { return calculate(now,false,()->true); }

    // 已经发出的 SQL 正常返回。状态改变后不再发起下一次读取或保存，未提交版本留在待办中。
    private static final class Paused extends RuntimeException {}
    private record Batch(BooleanSupplier available) {
        void check() {
            if (!available.getAsBoolean()) throw new Paused();
        }
        <T> T read(RuntimeHistoryDao.PeriodWork work,String step,java.util.function.Supplier<T> query) {
            check();
            return periodRead(work,step,query);
        }
    }

    // 一次调度最多处理少量周期，释放后台维护时段，让实时写入和其他任务获得机会。
    private static final int PERIODS_PER_TICK = 4;

    synchronized Result calculate(Instant now,boolean dailyOnly,BooleanSupplier available) {
        if (!available.getAsBoolean()) return new Result(false,true);
        var batch=new Batch(available);
        var closedDayCutoff=businessDay(now);
        boolean failed=false;
        var page=dailyOnly?dao.pendingDays(200,closedDayCutoff):dao.pendingPeriods(200,closedDayCutoff);
        int processed = 0;
        for (var pending:page) {
            if (processed++ >= PERIODS_PER_TICK) return new Result(failed,true);
            boolean daily="DAY".equals(pending.periodType());
            Instant through=pending.end().isBefore(now)?pending.end():now;
            var work=pending.withDataThrough(through);
            long started=System.nanoTime();
            try {
                if (daily) {
                    var runs=batch.read(work,"periodRuns",()->dao.periodRuns(work.systemId(),work.start(),through));
                    var measured=batch.read(work,"measuredRuns",()->dao.measuredRuns(work.systemId(),work.start(),through));
                    batch.check();
                    var summaries=dayPeriods(work,runs,measured);
                    if (work.rebuildActualHeight()) {
                        var heights=batch.read(work,"representativeFrames",()->dao.readPeriodFrames(
                                work.systemId(),work.start(),work.dataThrough(),frames->{
                                    var display=new HeightAccumulator(true,false);
                                    var actual=new HeightAccumulator(true,true);
                                    frames.forEachOrdered(frame->{display.accept(frame);actual.accept(frame);});
                                    return new DayHeights(display.finish(work),actual.finish(work));
                                }));
                        batch.check();
                        dao.storePeriod(work,summaries,heights.display(),heights.actual());
                    } else {
                        var heights=readDayHeights(batch,work,false);
                        batch.check();
                        dao.storePeriod(work,summaries,heights);
                    }
                } else if ("MONTH".equals(work.periodType())) {
                    // DAO day bounds are exclusive calendar dates. Include a partial current day without claiming tomorrow as dataThrough.
                    Instant dayEnd=exclusiveDayEnd(through);
                    var periods=batch.read(work,"dailyPeriods",()->dao.dailyPeriods(work.systemId(),work.start(),dayEnd));
                    var summaries=mergePeriods(work,periods);
                    batch.check();
                    boolean complete=dao.completeDailyBasis(work.systemId());
                    Instant first=periods.stream().map(Period::start).min(Instant::compareTo).orElse(dayEnd);
                    var means=new DayMeans(work);
                    List<Height> display;
                    if (complete) display=mergeDailyBatches(batch,work,first,dayEnd,false,means);
                    else {
                        var days=batch.read(work,"dailyHeights",()->dao.dailyHeights(work.systemId(),work.start(),dayEnd));
                        display=mergeHeights(work,days);
                        means.add(days);
                    }
                    List<Height> actual=List.of();
                    if (work.rebuildActualHeight()) {
                        actual=complete ? mergeDailyBatches(batch,work,first,dayEnd,true,null)
                                : mergeHeights(work,readActualDays(batch,work,periods));
                    }
                    batch.check();
                    dao.storeMonth(work,summaries,display,actual,means.finish());
                } else {
                    var end=exclusiveDayEnd(through);
                    var months=batch.read(work,"monthlyPeriods",()->dao.monthlyPeriods(work.systemId(),work.start(),end));
                    var summaries=mergePeriods(work,months);
                    var display=mergeHeights(work,batch.read(work,"monthlyHeights",
                            ()->dao.monthlyHeights(work.systemId(),work.start(),end,false)));
                    if (work.rebuildActualHeight()) {
                        var actual=mergeHeights(work,batch.read(work,"monthlyActualHeights",
                                ()->dao.monthlyHeights(work.systemId(),work.start(),end,true)));
                        batch.check();
                        dao.storePeriod(work,summaries,display,actual);
                    } else {
                        batch.check();
                        dao.storePeriod(work,summaries,display);
                    }
                }
                long elapsed=(System.nanoTime()-started)/1_000_000;
                MaintenanceLog.SYSTEM.info("统计处理返回，系统 {}，周期 {}，起点 {}，版本 {}，耗时 {} 毫秒",work.systemId(),work.periodType(),MaintenanceLog.time(work.start()),work.version(),elapsed);
                if (elapsed>=3000) log.warn("周期统计处理较慢 system={} period={} start={} through={} version={} elapsedMs={}",
                        work.systemId(),work.periodType(),work.start(),through,work.version(),elapsed);
            } catch (Paused paused) {
                return new Result(failed,true);
            } catch (RuntimeException failure) {
                MaintenanceLog.SYSTEM.warn("周期统计尚未完成，系统 {}，周期 {}，原因 {}",work.systemId(),work.periodType(),failure.getClass().getSimpleName());
                failed=true;
                log.warn("Period summary remains pending system={} period={} start={}",
                        work.systemId(),work.periodType(),work.start(),failure);
            }
        }
        // 提交日报/月报后，上级依赖才可能满足。即使不足一页也要再查一次。
        return new Result(failed,page.size()==200 || !dailyOnly && page.stream()
                .anyMatch(w->"DAY".equals(w.periodType()) || "MONTH".equals(w.periodType())));
    }

    private List<Height> readDayHeights(Batch batch,RuntimeHistoryDao.PeriodWork work,boolean actual) {
        return batch.read(work,actual?"actualRepresentativeFrames":"representativeFrames",
                ()->dao.readPeriodFrames(work.systemId(),work.start(),work.dataThrough(),
                frames->heightMeans(work,frames::iterator,true,actual)));
    }

    private List<Height> readActualDays(Batch batch,RuntimeHistoryDao.PeriodWork work,List<Period> periods) {
        var stored=batch.read(work,"dailyActualHeights",
                ()->dao.dailyActualHeights(work.systemId(),work.start(),exclusiveDayEnd(work.dataThrough())));
        var result=new ArrayList<>(stored);
        var storedDays=new HashSet<Instant>();
        stored.forEach(height->storedDays.add(height.periodStart()));
        // 旧的日汇总可能只落了展示口径。从同日已保存的代表帧补齐长周期所需的实测贡献。
        for (var day:periods.stream().map(Period::start).distinct().sorted().toList()) {
            if (storedDays.contains(day)) continue;
            var end=day.plus(java.time.Duration.ofDays(1));
            var through=end.isBefore(work.dataThrough())?end:work.dataThrough();
            var oneDay=new RuntimeHistoryDao.PeriodWork(work.systemId(),"DAY",day,end,work.version());
            result.addAll(readDayHeights(batch,oneDay.withDataThrough(through),true));
        }
        return result;
    }

    private static <T> T periodRead(RuntimeHistoryDao.PeriodWork work,String step,java.util.function.Supplier<T> query) {
        long started=System.nanoTime();
        try {
            T result=query.get();
            long elapsed=(System.nanoTime()-started)/1_000_000;
            if (elapsed>=1000) MaintenanceLog.SYSTEM.warn("读取历史统计较慢，系统 {}，步骤 {}，耗时 {} 毫秒",work.systemId(),step,elapsed);
            if (elapsed>=1000) log.warn("历史统计读取较慢 system={} period={} start={} through={} step={} elapsedMs={}",
                    work.systemId(),work.periodType(),work.start(),work.dataThrough(),step,elapsed);
            return result;
        } catch (RuntimeException failure) {
            java.sql.SQLException sql=null;
            var chain=new ArrayList<String>();
            for (Throwable cause=failure;cause!=null && chain.size()<12;cause=cause.getCause()) {
                chain.add(cause.getClass().getSimpleName());
                if (cause instanceof java.sql.SQLException driver) sql=driver;
            }
            log.error("Trend query failed requestId={} system={} winch={} businessDay={} step={} sqlState={} jdbcCode={} causes={}",
                    org.slf4j.MDC.get("trendRequest"),work.systemId(),org.slf4j.MDC.get("trendWinch"),
                    work.start().atZone(ZoneId.of("Asia/Shanghai")).toLocalDate(),step,
                    sql==null?null:sql.getSQLState(),sql==null?null:sql.getErrorCode(),chain);
            throw failure;
        }
    }
    /** 从轮次分日统计取出对应业务日与设备的测量汇总和运动时长。 */
    private List<Period> dayPeriods(RuntimeHistoryDao.PeriodWork w,List<Run> runs,List<Run> measured) {
        Map<String,String> scopes=new LinkedHashMap<>();scopes.put(w.systemId(),"SYSTEM");
        dao.winches(w.systemId()).forEach((id,slot)->scopes.put(id,"W"+slot));
        String date=w.start().atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate().toString();
        List<Period> output=new ArrayList<>();
        for(var scope:scopes.entrySet()) {
            Map<String,Measure> metrics=new TreeMap<>();
            String prefix=date+"/"+scope.getValue()+"/";
            for(Run run:measured)run.measures().forEach((key,value)->{
                if(key.startsWith(prefix))metrics.merge(key.substring(prefix.length()),value,PeriodStatistics::merge);
            });
            output.add(daySummary(w,scope.getKey(),runs,Map.copyOf(metrics),
                    measured.stream().mapToLong(r->dailyMotionMillis(w,r,date,scope.getValue())).sum()));
        }
        return output;
    }

    static long dailyMotionMillis(RuntimeHistoryDao.PeriodWork day, Run run, String date, String scope) {
        Long recorded=run.motionMillis().get(date+"/"+scope);
        if (recorded!=null) return recorded;
        // 历史补建可能只保存整机已确认运动区间，没有写入逐日运动快照。
        var timing=run.timing();
        if (!"SYSTEM".equals(scope) || !WorkTiming.BASIS.equals(run.timingBasis()) || timing==null
                || !Objects.equals(run.settledMotionMs(),timing.motionMs())) return 0;
        long from=day.start().toEpochMilli();
        long to=(day.dataThrough()==null?day.end():day.dataThrough()).toEpochMilli();
        return timing.motionIntervals().stream().mapToLong(interval->
                Math.max(0,Math.min(to,interval.endMs())-Math.max(from,interval.startMs()))).sum();
    }
    /** 将运行记录按结果计数，结束时间为空的轮次计为进行中。 */
    private static Period daySummary(RuntimeHistoryDao.PeriodWork work,String scope,List<Run> runs,Map<String,Measure> metrics,long motionMillis) {
        return new Period(work.systemId(),scope,work.periodType(),work.start(),work.end(),runs.size(),
                count(runs,"NORMAL_COMPLETED"),count(runs,"ABNORMAL_COMPLETED"),count(runs,"ABNORMAL_ENDED"),
                runs.stream().filter(r->"RUNNING".equals(r.state())||"PAUSED".equals(r.state())).count(),metrics,work.version(),Instant.now(),motionMillis);
    }
    private static long count(List<Run> runs,String result) { return runs.stream().filter(r->result.equals(r.result())).count(); }
    private record Node(String run,String scope,String source,BigDecimal height) { }
    /** 先计算同轮同设备同高度的统计，再以每轮为单位归并到周期。 */
    List<Height> dayHeights(RuntimeHistoryDao.PeriodWork work,Iterable<SavedFrame> frames) {
        return heightMeans(work,frames,false,null);
    }

    /** 历史回算时按明确的统计口径重选后重建单轮摘要。 */
    public static List<Height> historicalRunHeights(String system,Run run,Iterable<SavedFrame> frames,boolean actual) {
        var work=new RuntimeHistoryDao.PeriodWork(system,"DAY",run.startedAt(),run.observedThrough(),run.lastSequence());
        return heightMeans(work,frames,false,actual);
    }

    private static List<Height> heightMeans(RuntimeHistoryDao.PeriodWork work,Iterable<SavedFrame> frames,
                                            boolean savedPointsOnly,Boolean actualBasis) {
        var accumulator=new HeightAccumulator(savedPointsOnly,actualBasis);
        frames.forEach(accumulator::accept);
        return accumulator.finish(work);
    }

    private record DayHeights(List<Height> display,List<Height> actual) {}

    /** 每批只解码一次，两种口径各自累计，不保留整天的原始快照。 */
    private static final class HeightAccumulator {
        private final boolean savedPointsOnly;
        private final Boolean actualBasis;
        private final Map<Node,Measure> inside=new LinkedHashMap<>();
        private final Map<Node,Measure> speeds=new LinkedHashMap<>();
        private final Map<String,Set<String>> participants=new LinkedHashMap<>();
        private final Set<String> modeAware = new HashSet<>();

        HeightAccumulator(boolean savedPointsOnly,Boolean actualBasis) {
            this.savedPointsOnly=savedPointsOnly;
            this.actualBasis=actualBasis;
        }
        void accept(SavedFrame frame) {
          if (frame.sample().operationMode() == com.company.project.domain.bo.OperationMode.MANUAL) return;
          boolean useActual=Boolean.TRUE.equals(actualBasis);
          boolean legacyActual=actualBasis==null?frame.sample().actualForceDisplay():useActual;
          if (frame.sample().operationMode() != null) modeAware.add(frame.recordCode());
          participants.computeIfAbsent(frame.recordCode(),key->new LinkedHashSet<>()).addAll(frame.sample().winches().stream().map(w->w.winchId()).toList());
          for(var entry:frame.selections().entrySet()) {
            var selection=entry.getValue();if(!selection.heightNode()||selection.targetHeight()==null||selection.carriedStart())continue;
            int i=entry.getKey()-1;
            if (i < 0 || i >= frame.sample().winches().size()) continue;
            var winch=frame.sample().winches().get(i);
            if (!"UP".equals(winch.direction())) continue;
            // V4的区间总和/计数仅附在一个代表批次上；其余极值点不重复参加均值计算。
            if(!savedPointsOnly && selection.compressed() && frame.sample().operationMode() == null) {
                selection.intervalMeasures().forEach((source,value)->{
                    if (!"SPEED".equals(source) && (legacyActual ? source.startsWith("DISPLAY_") : !source.startsWith("DISPLAY_"))) return;
                    String displaySource = source.startsWith("DISPLAY_") ? source.substring("DISPLAY_".length()) : source;
                    Node node = new Node(frame.recordCode(), winch.winchId(), displaySource,
                            selection.plotHeight().stripTrailingZeros());
                    inside.merge(node,value,PeriodStatistics::merge);
                    var speed=selection.intervalSpeeds().get(source);
                    if(speed!=null)speeds.merge(node,speed,PeriodStatistics::merge);
                });
            } else {
                var values=new LinkedHashMap<String,BigDecimal>();
                var ropes = frame.sample().ropes().stream().filter(rope -> winch.winchId().equals(rope.winchId())).toList();
                var a = !ropes.isEmpty() && ropes.get(0).valid()
                        ? (useActual?ropes.get(0).tension():ropes.get(0).displayTensionKg()) : null;
                var b = ropes.size() > 1 && ropes.get(1).valid()
                        ? (useActual?ropes.get(1).tension():ropes.get(1).displayTensionKg()) : null;
                values.put("ROPE1", a);
                values.put("ROPE2", b);
                values.put("ROPE_TOTAL", a == null || b == null ? null : a.add(b));
                values.put("SERVO", winch.torqueValid() ? (useActual?winch.torqueKg():winch.displayTorqueKg()) : null);
                var detail=frame.detailPoints().get(entry.getKey());
                BigDecimal speed=winch.speedValid() && (detail==null || detail.speedReferenceSlot()==null && detail.speedBasis()!=DetailSpeedBasis.APPLIED_SETTING
                        && detail.speedBasis()!=DetailSpeedBasis.UNAVAILABLE)
                        ?winch.speed():null;
                values.put("SPEED",speed);
                BigDecimal height = savedPointsOnly || actualBasis!=null ? selection.plotHeight() : selection.targetHeight();
                if (savedPointsOnly && height.remainder(HEIGHT_STEP).signum() != 0) continue;
                for(var value:values.entrySet())if(value.getValue()!=null
                        && (!savedPointsOnly && actualBasis==null || selection.includes(value.getKey()))) {
                    Node node=new Node(frame.recordCode(),winch.winchId(),value.getKey(),height.stripTrailingZeros());
                    inside.merge(node,single(value.getValue(),frame.sampledAt(),winch.heightMeters()),PeriodStatistics::merge);
                    if(speed!=null)speeds.merge(node,single(speed,frame.sampledAt(),winch.heightMeters()),PeriodStatistics::merge);
                }
            }
          }
        }
        List<Height> finish(RuntimeHistoryDao.PeriodWork work) {
            // 高度合计由同轮、同高度的完整设备集合构成。它是高度对齐后的派生值，
            // 不代替运行列表中同批观测累计得到的系统真实最大/最小拉力。
            record RunHeight(String run,BigDecimal height){}
            Map<RunHeight,Map<String,Measure>> totals=new LinkedHashMap<>();
            inside.forEach((node,m)->{if(node.source().equals("ROPE_TOTAL"))totals.computeIfAbsent(new RunHeight(node.run(),node.height()),key->new LinkedHashMap<>()).put(node.scope(),m);});
            totals.forEach((key,devices)->{
                // 新记录的严格同批系统总力单独在结束事务保存，旧高度派生结果维持旧口径。
                if(modeAware.contains(key.run()) || !devices.keySet().containsAll(participants.get(key.run())))return;
                BigDecimal total=devices.values().stream().map(Measure::average).reduce(BigDecimal.ZERO,BigDecimal::add);
                Instant at=devices.values().stream().map(Measure::lastAt).filter(Objects::nonNull).max(Instant::compareTo).orElse(null);
                inside.put(new Node(key.run(),work.systemId(),"ROPE_TOTAL",key.height()),single(total,at,key.height()));
            });
            Map<String,Height> groups=new LinkedHashMap<>();
            inside.forEach((node,value)->{
                String key=node.scope()+"/"+node.source()+"/"+node.height().toPlainString();
                // 周期高度均值按轮次等权。各轮真实极值仍可参与周期极值比较。
                Measure representative=new Measure(value.average(),1,value.minimum(),value.maximum(),value.minimumAt(),value.maximumAt(),
                        value.minimumHeight(),value.maximumHeight(),value.firstAt(),value.lastAt());
                Measure speed=speeds.get(node);
                if(speed!=null)speed=single(speed.average(),null,node.height());
                Height current=new Height(work.systemId(),node.scope(),node.source(),work.periodType(),work.start(),node.height(),representative,speed,1);
                groups.merge(key,current,PeriodStatistics::mergeHeight);
            });
            return List.copyOf(groups.values());
        }
    }
    /** 合并日报的次数、运动时长和各测量项统计。 */
    private List<Period> mergePeriods(RuntimeHistoryDao.PeriodWork work,List<Period> days) {
        Map<String,Period> scopes=new LinkedHashMap<>();
        for(Period day:days) {
            Period old=scopes.get(day.scopeId());
            Map<String,Measure> metrics=new TreeMap<>();
            if(old!=null)metrics.putAll(old.measures());
            day.measures().forEach((key,value)->metrics.merge(key,value,PeriodStatistics::merge));
            scopes.put(day.scopeId(),new Period(work.systemId(),day.scopeId(),work.periodType(),work.start(),work.end(),
                    day.started()+(old==null?0:old.started()),day.normalCompleted()+(old==null?0:old.normalCompleted()),
                    day.abnormalCompleted()+(old==null?0:old.abnormalCompleted()),day.abnormalEnded()+(old==null?0:old.abnormalEnded()),
                    day.running()+(old==null?0:old.running()),Map.copyOf(metrics),work.version(),Instant.now(),
                    day.motionMillis()+(old==null?0:old.motionMillis())));
        }
        if(scopes.isEmpty())scopes.put(work.systemId(),new Period(work.systemId(),work.systemId(),work.periodType(),work.start(),work.end(),
                0,0,0,0,0,Map.of(),work.version(),Instant.now()));
        return List.copyOf(scopes.values());
    }
    /** 按设备、测量来源和高度合并日报，累加参与轮次数。 */
    // Keep at most seven days of input heights and one aggregate per channel/height in memory.
    private List<Height> mergeDailyBatches(Batch batch,RuntimeHistoryDao.PeriodWork work,Instant first,Instant end,
                                           boolean actual,DayMeans means) {
        Map<String,Height> groups=new LinkedHashMap<>();
        for(Instant cursor=first;cursor.isBefore(end);){
            Instant from=cursor,next=from.plus(java.time.Duration.ofDays(7));
            Instant to=next.isBefore(end)?next:end;
            var days=batch.read(work,actual?"dailyActualHeights":"dailyHeights",()->actual
                    ?dao.dailyActualHeights(work.systemId(),from,to):dao.dailyHeights(work.systemId(),from,to));
            addHeights(work,groups,days);
            if (means!=null) means.add(days);
            cursor=to;
        }
        return List.copyOf(groups.values());
    }
    /** 和月报共用同一批日报。每个有效日只提供一个均值，速度按独立有效天数统计。 */
    static final class DayMeans {
        private static final Set<String> SOURCES=Set.of("ROPE1","ROPE2","SERVO","ROPE_TOTAL");
        private record Key(String device,String source,BigDecimal height) {}
        private final Map<Key,Height> groups=new LinkedHashMap<>();
        private final RuntimeHistoryDao.PeriodWork month;
        DayMeans(RuntimeHistoryDao.PeriodWork month) { this.month=month; }

        void add(List<Height> days) {
            for (var day:days) {
                if (month.systemId().equals(day.scopeId()) || day.contributingRuns()<=0 || !SOURCES.contains(day.source())) continue;
                var force=oneDay(day.value(),"SERVO".equals(day.source()));
                if (force==null) continue;
                var h=new Height(month.systemId(),day.scopeId(),day.source(),"MONTH",month.start(),
                        day.targetHeight(),force,oneDay(day.speed(),false),day.contributingRuns());
                groups.merge(new Key(h.scopeId(),h.source(),h.targetHeight().stripTrailingZeros()),h,PeriodStatistics::mergeHeight);
            }
        }

        private static Measure oneDay(Measure value,boolean servo) {
            if (value==null || value.count()<=0 || value.sum()==null) return null;
            var mean=value.average();
            if (servo && value.minimum()!=null && value.minimum().signum()<0) mean=mean.abs();
            var first=earlier(earlier(value.firstAt(),value.lastAt()),earlier(value.minimumAt(),value.maximumAt()));
            var last=later(later(value.firstAt(),value.lastAt()),later(value.minimumAt(),value.maximumAt()));
            return new Measure(mean,1,mean,mean,null,null,null,null,first,last);
        }

        List<Height> finish() { return List.copyOf(groups.values()); }
    }

    private List<Height> mergeHeights(RuntimeHistoryDao.PeriodWork work,List<Height> days) {
        Map<String,Height> groups=new LinkedHashMap<>();
        addHeights(work,groups,days);
        return List.copyOf(groups.values());
    }
    private void addHeights(RuntimeHistoryDao.PeriodWork work,Map<String,Height> groups,List<Height> days) {
        for(Height day:days) {
            Height value=new Height(work.systemId(),day.scopeId(),day.source(),work.periodType(),work.start(),
                    day.targetHeight(),day.value(),day.speed(),day.contributingRuns());
            groups.merge(day.scopeId()+"/"+day.source()+"/"+day.targetHeight().stripTrailingZeros().toPlainString(),value,PeriodStatistics::mergeHeight);
        }
    }
    private static Height mergeHeight(Height a,Height b) {
        return new Height(a.systemId(),a.scopeId(),a.source(),a.periodType(),a.periodStart(),a.targetHeight(),
                merge(a.value(),b.value()),a.speed()==null?b.speed():b.speed()==null?a.speed():merge(a.speed(),b.speed()),
                a.contributingRuns()+b.contributingRuns());
    }
    private static Measure single(BigDecimal value,Instant at,BigDecimal height) {
        return new Measure(value,1,value,value,at,at,height,height);
    }
    /** 归并总和及样本数，并保留极值发生的时间、高度和完整观测范围。 */
    static Measure merge(Measure a,Measure b) {
        boolean min=b.minimum().compareTo(a.minimum())<0,max=b.maximum().compareTo(a.maximum())>0;
        return new Measure(a.sum().add(b.sum()),a.count()+b.count(),min?b.minimum():a.minimum(),max?b.maximum():a.maximum(),
                min?b.minimumAt():a.minimumAt(),max?b.maximumAt():a.maximumAt(),
                min?b.minimumHeight():a.minimumHeight(),max?b.maximumHeight():a.maximumHeight(),
                earlier(a.firstAt(),b.firstAt()),later(a.lastAt(),b.lastAt()));
    }
    private static Instant earlier(Instant a,Instant b){return a==null?b:b==null?a:a.isBefore(b)?a:b;}
    private static Instant later(Instant a,Instant b){return a==null?b:b==null?a:a.isAfter(b)?a:b;}
}
