package com.company.project.repository.cleaning;

import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Period;
import com.company.project.domain.bo.telemetry.RunHistoryBo;
import java.time.*;
import java.util.*;
import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 日/月/季度/半年/年共用新摘要；任务版本存在同一周期行，避免另一套统计流程。 */
final class SummaryDataStore {
    static final String DISPLAY="DISPLAY";
    static final String ACTUAL="ACTUAL";
    static final String RUN_PARTICIPANTS="RUN_PARTICIPANTS";
    // 月报另存按日均值之和，快照中的 value.count 和 speed.count 分别记录有效天数。
    // participating_run_count 保留真实参与轮数，仅供核对，长周期归并只取 RUN_PARTICIPANTS。
    static final String VALID_DAYS="VALID_DAYS";
    static final String DISPLAY_RULE=RunHistoryBo.DISPLAY_HEIGHT_RULE;
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(SummaryDataStore.class);
    private final SchemaJdbc db;
    private final RunDataStore runs;
    SummaryDataStore(SchemaJdbc db,RunDataStore runs){this.db=db;this.runs=runs;}
    static LocalDate start(LocalDate date,String type){return switch(type){case "DAY"->date;case "MONTH"->date.withDayOfMonth(1);case "QUARTER"->LocalDate.of(date.getYear(),(date.getMonthValue()-1)/3*3+1,1);case "HALF_YEAR"->LocalDate.of(date.getYear(),date.getMonthValue()<7?1:7,1);case "YEAR"->LocalDate.of(date.getYear(),1,1);default->throw new IllegalArgumentException("统计周期无效");};}
    static LocalDate end(LocalDate date,String type){return switch(type){case "DAY"->date.plusDays(1);case "MONTH"->date.plusMonths(1);case "QUARTER"->date.plusMonths(3);case "HALF_YEAR"->date.plusMonths(6);case "YEAR"->date.plusYears(1);default->throw new IllegalArgumentException("统计周期无效");};}
    // Old summaries remain available for audit. Bound every summary reader, including parent-period rollups.
    private Instant lower(long site,String type,Instant from){
        var floor=db.statisticsStart(site);
        if(floor==null)return from;
        var first=start(floor.atZone(BUSINESS_ZONE).toLocalDate(),type).atStartOfDay(BUSINESS_ZONE).toInstant();
        return first.isAfter(from)?first:from;
    }
    void scheduleBoundary(long site,Instant from,boolean force){
        var day=from.atZone(BUSINESS_ZONE).toLocalDate();
        var p=args("s",site,"day",day,"from",time(from),"end",time(day.plusDays(1).atStartOfDay(BUSINESS_ZONE).toInstant()));
        if(!force){
            long expected=db.id("""
                    SELECT COUNT(*) FROM run_record WHERE system_id=:s AND started_at>=:from AND started_at<:end
                      AND deleted=0 AND voided_at IS NULL AND runtime_pending_owner IS NULL AND runtime_snapshot IS NOT NULL
                      AND state='ENDED' AND result IN ('NORMAL_COMPLETED','ABNORMAL_COMPLETED') AND NOT(end_reason <=> 'ASCENT_ARCHIVED')
                      AND COALESCE(operation_mode,1)=1
                    """,p);
            long current=db.id("""
                    SELECT COALESCE(MAX(started_count),-1) FROM period_run_summary
                    WHERE system_id=:s AND period_type='DAY' AND period_start=:day
                    """,p);
            if(current==expected || current<0 && expected==0)return;
        }
        var days=new TreeSet<>(db.jdbc.query("""
                SELECT period_start FROM period_run_summary WHERE system_id=:s AND period_type='DAY' AND period_start>=:day
                UNION SELECT run_date FROM run_record WHERE system_id=:s AND deleted=0 AND voided_at IS NULL AND started_at>=:from
                """,p,(r,n)->r.getObject(1,LocalDate.class)));
        days.add(day);
        markHistoricalHeightDays(site,days);
        markWorkDays(site,Set.of(day));
        log.info("统计起点已登记，系统 {}，起点 {}，待核对日报 {} 天",site,from,days.size());
    }
    void markDays(long site,Instant from,Instant through) {
        db.jdbc.update("UPDATE site_system SET trend_history_revision=trend_history_revision+1 WHERE id=:s",args("s",site));
        LocalDate today=LocalDate.now(BUSINESS_ZONE);
        LocalDate last=through.atZone(BUSINESS_ZONE).toLocalDate();
        for (LocalDate day=from.atZone(BUSINESS_ZONE).toLocalDate();!day.isAfter(last);day=day.plusDays(1)) {
            if(day.isAfter(today) || db.statisticsStart(site)!=null && day.isBefore(db.statistics.day()))continue;
            mark(site,day,"DAY");
            markLongPeriods(site,day);
        }
        db.changes.afterCommit(HistoryChanges.Task.PERIODS);
    }

    private void markLongPeriods(long site,LocalDate day) {
        for (String type:List.of("MONTH","QUARTER","HALF_YEAR","YEAR")) mark(site,day,type);
        db.changes.afterCommit(HistoryChanges.Task.PERIODS);
    }
    /** 只登记发生了历史实测或代表点变化的业务日。调用方与历史修复共用系统锁和事务。 */
    void markHistoricalHeightDays(long site,Set<LocalDate> days) {
        if (days.isEmpty()) return;
        db.jdbc.update("UPDATE site_system SET trend_history_revision=trend_history_revision+1 WHERE id=:s",args("s",site));
        var windows=new LinkedHashSet<WorkPeriodKey>();
        for (var day:days.stream().sorted().toList()) {
            for (String type:List.of("DAY","MONTH","QUARTER","HALF_YEAR","YEAR"))
                windows.add(new WorkPeriodKey(type,start(day,type)));
        }
        for (var window:windows) {
            var date=window.start();
            db.jdbc.update("""
                    INSERT INTO period_run_summary(system_id,period_type,period_start,period_end,computed_at,rule_version,
                        requested_version,computed_version,actual_height_rebuild_pending)
                    VALUES(:s,:type,:start,:end,:now,:rule,1,0,1)
                    ON DUPLICATE KEY UPDATE requested_version=GREATEST(requested_version,computed_version)+1,
                        actual_height_rebuild_pending=1
                    """,args("s",site,"type",window.type(),"start",date,
                    "end",end(date,window.type()),"now",time(Instant.now()),"rule",RunHistoryBo.RULE));
        }
        db.changes.afterCommit(HistoryChanges.Task.PERIODS);
    }

    private record WorkPeriodKey(String type,LocalDate start) {}
    private record PendingWork(long site,String type,LocalDate start,LocalDate end,long version) {}
    private record StoredWork(LocalDate start,LocalDate end,long millis,Instant computedAt) {}

    /** 每个事务对受影响的日/月/季度/半年/年窗口各登记一次。 */
    void markWorkDays(long site, Set<LocalDate> days) {
        var windows=new LinkedHashSet<WorkPeriodKey>();
        for (var day:days.stream().sorted().toList()) {
            for (String type:List.of("DAY","MONTH","QUARTER","HALF_YEAR","YEAR"))
                windows.add(new WorkPeriodKey(type,start(day,type)));
        }
        for (var window:windows) {
            db.jdbc.update("""
                    INSERT INTO system_work_period(system_id,period_type,period_start,period_end)
                    VALUES(:s,:type,:start,:end)
                    ON DUPLICATE KEY UPDATE requested_version=requested_version+1
                    """,args("s",site,"type",window.type(),"start",window.start(),"end",end(window.start(),window.type())));
        }
        if (!windows.isEmpty()) db.changes.afterCommit(HistoryChanges.Task.WORK);
    }

    /** 读已结算日值。并发结算若改变待处理版本，保留该窗口待下一次刷新。 */
    void refreshSystemWorkPeriods() {
        var pending=db.jdbc.query("""
                SELECT system_id,period_type,period_start,period_end,requested_version
                FROM system_work_period WHERE requested_version>computed_version
                ORDER BY system_id,period_type,period_start LIMIT 200
                """,args(),(r,i)->new PendingWork(r.getLong(1),r.getString(2),
                r.getObject(3,LocalDate.class),r.getObject(4,LocalDate.class),r.getLong(5)));
        if (pending.size()==200) db.changes.afterCommit(HistoryChanges.Task.WORK);
        for (var window:pending) {
            var params=args("s",window.site(),"type",window.type(),"start",window.start(),
                    "end",window.end(),"version",window.version());
            var floor=db.statisticsStart(window.site());
            long workMs=floor==null?db.id("""
                    SELECT COALESCE(SUM(work_ms),0) FROM system_work_day
                    WHERE system_id=:s AND business_date>=:start AND business_date<:end
                    """,params):db.id("""
                    SELECT COALESCE((SELECT SUM(work_ms) FROM system_work_day
                        WHERE system_id=:s AND business_date>=:start AND business_date<:end AND business_date>:day),0)
                      + COALESCE((SELECT SUM(end_ms-GREATEST(start_ms,:floor)) FROM system_work_interval
                        WHERE system_id=:s AND business_date=:day AND business_date>=:start AND business_date<:end
                          AND end_ms>:floor),0)
                    """,params.addValue("day",floor.atZone(BUSINESS_ZONE).toLocalDate()).addValue("floor",floor.toEpochMilli()));
            db.jdbc.update("""
                    UPDATE system_work_period SET work_ms=:ms,computed_version=:version,computed_at=:now
                    WHERE system_id=:s AND period_type=:type AND period_start=:start
                      AND requested_version=:version AND computed_version<:version
                    """,params.addValue("ms",workMs).addValue("now",time(Instant.now())));
        }
    }

    boolean systemWorkReady(long site,String type,Instant from,Instant to) {
        from=lower(site,type,from);
        return db.id("""
                SELECT COUNT(*) FROM system_work_period
                WHERE system_id=:s AND period_type=:type AND period_start>=:from AND period_start<:to
                  AND computed_version<>requested_version
                """,workRange(site,type,from,to))==0;
    }

    private List<StoredWork> workPeriods(long site,String type,Instant from,Instant to) {
        return db.jdbc.query("""
                SELECT period_start,period_end,work_ms,computed_at FROM system_work_period
                WHERE system_id=:s AND period_type=:type AND period_start>=:from AND period_start<:to
                  AND computed_version>0 ORDER BY period_start
                """,workRange(site,type,from,to),(r,i)->new StoredWork(r.getObject(1,LocalDate.class),
                r.getObject(2,LocalDate.class),r.getLong(3),instant(r.getObject(4,LocalDateTime.class))));
    }

    private static org.springframework.jdbc.core.namedparam.MapSqlParameterSource workRange(
            long site,String type,Instant from,Instant to) {
        return args("s",site,"type",type,"from",from.atZone(BUSINESS_ZONE).toLocalDate(),
                "to",to.atZone(BUSINESS_ZONE).toLocalDate());
    }

    private void mark(long site,LocalDate day,String type) {
        LocalDate start=start(day,type);
        db.jdbc.update("""
                INSERT INTO period_run_summary(system_id,period_type,period_start,period_end,computed_at,rule_version,
                    requested_version,computed_version,actual_height_rebuild_pending)
                VALUES(:s,:type,:start,:end,:now,:rule,1,0,:actual)
                ON DUPLICATE KEY UPDATE requested_version=requested_version+1,
                    actual_height_rebuild_pending=GREATEST(actual_height_rebuild_pending,:actual)
                """,args("actual",db.statisticsStart(site)!=null?1:0,"s",site,"type",type,"start",start,"end",end(start,type),"now",time(Instant.now()),"rule",RunHistoryBo.RULE));
    }

    void reopenClosedDays(Instant cutoff) {
        var due=db.jdbc.query("""
                SELECT id,system_id,period_start FROM period_run_summary p
                WHERE period_type='DAY' AND period_start<:today AND computed_version=requested_version
                  AND data_through<DATE_SUB(CAST(period_end AS DATETIME),INTERVAL 8 HOUR)
                    AND EXISTS (SELECT 1 FROM run_record r WHERE r.system_id=p.system_id
                        AND r.deleted=0 AND r.voided_at IS NULL AND r.runtime_pending_owner IS NULL AND r.runtime_snapshot IS NOT NULL
                        AND r.started_at<DATE_SUB(CAST(p.period_end AS DATETIME),INTERVAL 8 HOUR)
                        AND r.observed_through>=p.data_through)
                ORDER BY period_start,id LIMIT 200
                """,args("today",cutoff.atZone(BUSINESS_ZONE).toLocalDate()),
                (r,n)->new ClosedDay(r.getLong(1),r.getLong(2),r.getObject(3,LocalDate.class)));
        if (due.size()==200) db.changes.afterCommit(HistoryChanges.Task.INSPECT);
        for (var day:due) {
            // 版本未变且上次汇总后无新观测时，跨零点也不重新读取代表帧。
            int changed=db.jdbc.update("""
                    UPDATE period_run_summary SET requested_version=requested_version+1
                    WHERE id=:id AND computed_version=requested_version
                      AND data_through<DATE_SUB(CAST(period_end AS DATETIME),INTERVAL 8 HOUR)
                    """,args("id",day.id()));
            if (changed==1) markLongPeriods(day.site(),day.date());
        }
    }

    void repairDisplayPeriods() {
        // 旧档可能只有日报。先登记缺失的月报，避免季、半年、年汇总时漏掉整月。
        var missing=db.jdbc.query("""
                SELECT DISTINCT d.system_id,DATE_SUB(d.period_start,INTERVAL (DAYOFMONTH(d.period_start)-1) DAY) month_start
                FROM period_run_summary d JOIN site_system s ON s.id=d.system_id
                WHERE d.period_type='DAY' AND s.deleted=0 AND s.trend_history_importing=0
                  AND d.requested_version=d.computed_version AND d.computed_version>0
                  AND d.data_through IS NOT NULL AND d.scope_snapshots IS NOT NULL
                  AND (:boundarySite IS NULL OR d.system_id<>:boundarySite OR d.period_start>=:boundaryDay)
                  AND NOT EXISTS (SELECT 1 FROM period_run_summary m WHERE m.system_id=d.system_id
                      AND m.period_type='MONTH' AND d.period_start>=m.period_start AND d.period_start<m.period_end)
                ORDER BY d.system_id,month_start LIMIT 100
                """,args("boundarySite",db.statistics==null?null:db.statistics.site(),"boundaryDay",db.statistics==null?null:db.statistics.day()),
                (r,n)->new MissingMonth(r.getLong(1),r.getObject(2,LocalDate.class)));
        if (missing.size()==100) db.changes.afterCommit(HistoryChanges.Task.INSPECT);
        for (var month:missing) markLongPeriods(month.site(),month.start());
        var damaged=db.jdbc.query("""
                SELECT p.id,p.system_id,p.period_type,p.period_start
                FROM period_run_summary p JOIN site_system s ON s.id=p.system_id
                WHERE s.deleted=0 AND s.trend_history_importing=0 AND (
                    p.requested_version<p.computed_version
                    OR (p.requested_version=p.computed_version
                        AND (p.computed_version=0 OR p.data_through IS NULL OR p.scope_snapshots IS NULL)))
                ORDER BY p.period_start,p.id LIMIT 100
                """,args(),(r,n)->new DamagedPeriod(r.getLong(1),r.getLong(2),r.getString(3),r.getObject(4,LocalDate.class)));
        if (damaged.size()==100) db.changes.afterCommit(HistoryChanges.Task.INSPECT);
        for (var period:damaged) {
            int changed=db.jdbc.update("""
                    UPDATE period_run_summary p SET requested_version=computed_version+1
                    WHERE p.id=:id AND (requested_version<computed_version OR
                      (requested_version=computed_version AND (computed_version=0 OR data_through IS NULL OR scope_snapshots IS NULL)))
                      AND EXISTS (SELECT 1 FROM site_system s WHERE s.id=p.system_id AND s.deleted=0 AND s.trend_history_importing=0)
                    """,args("id",period.id()));
            if (changed==0) continue;
            log.warn("Display period version requeued systemId={} period={} day={}",period.site(),period.type(),period.start());
        }
    }

    private record DamagedPeriod(long id,long site,String type,LocalDate start) {}
    private record ClosedDay(long id,long site,LocalDate date) {}
    private record MissingMonth(long site,LocalDate start) {}
    List<RuntimeHistoryDao.PeriodWork> pending(int limit,Instant cutoff) { return pending(limit,cutoff,false); }
    List<RuntimeHistoryDao.PeriodWork> pending(int limit,Instant cutoff,boolean dailyOnly) {
        return db.jdbc.query("""
                SELECT s.runtime_key,p.period_type,p.period_start,p.period_end,p.requested_version,p.actual_height_rebuild_pending
                FROM period_run_summary p JOIN site_system s ON s.id=p.system_id
                WHERE p.requested_version>p.computed_version AND s.deleted=0 AND s.trend_history_importing=0
                  AND (:dailyOnly=0 OR p.period_type='DAY')
                  AND (:today IS NULL OR (p.period_type='DAY' AND p.period_start<=:today)
                      OR (p.period_type<>'DAY' AND p.period_start<=:today AND NOT EXISTS (
                          SELECT 1 FROM period_run_summary d WHERE d.system_id=p.system_id AND d.period_type='DAY'
                            AND d.period_start>=p.period_start AND d.period_start<p.period_end AND d.period_start<=:today
                            AND (:boundarySite IS NULL OR d.system_id<>:boundarySite OR d.period_start>=:boundaryDay)
                            AND (d.requested_version<>d.computed_version OR d.computed_version=0
                                OR d.rule_version<>:displayRule OR d.scope_snapshots IS NULL OR d.data_through IS NULL))
                          AND (p.period_type='MONTH' OR NOT EXISTS (
                              SELECT 1 FROM period_run_summary m WHERE m.system_id=p.system_id AND m.period_type='MONTH'
                                AND m.period_start>=p.period_start AND m.period_start<p.period_end AND m.period_start<=:today
                                AND (:boundarySite IS NULL OR m.system_id<>:boundarySite OR m.period_end>:boundaryDay)
                                AND (m.requested_version<>m.computed_version OR m.computed_version=0
                                    OR m.rule_version<>:displayRule OR m.scope_snapshots IS NULL OR m.data_through IS NULL)))))
                ORDER BY FIELD(p.period_type,'DAY','MONTH','QUARTER','HALF_YEAR','YEAR'),p.period_start,p.id LIMIT :limit
                """,args("boundarySite",db.statistics==null?null:db.statistics.site(),"boundaryDay",db.statistics==null?null:db.statistics.day(),
                        "dailyOnly",dailyOnly?1:0,"limit",limit,"today",cutoff==null?null:cutoff.atZone(BUSINESS_ZONE).toLocalDate(),"displayRule",DISPLAY_RULE),
                (r,n)->new RuntimeHistoryDao.PeriodWork(r.getString(1),r.getString(2),
                        r.getObject(3,LocalDate.class).atStartOfDay(BUSINESS_ZONE).toInstant(),
                        r.getObject(4,LocalDate.class).atStartOfDay(BUSINESS_ZONE).toInstant(),r.getLong(5),null,r.getBoolean(6)));
    }

    PeriodTrend trend(long site,String system,String type,Instant from,String winch) {
        if(from.isBefore(lower(site,type,from)))return new PeriodTrend(null,List.of(),List.of(),null,false,null);
        LocalDate start=from.atZone(BUSINESS_ZONE).toLocalDate();
        Instant end=end(start,type).atStartOfDay(BUSINESS_ZONE).toInstant();
        var period=db.jdbc.queryForObject("""
                SELECT s.trend_backfill_verified_at IS NOT NULL AND s.trend_history_importing=0 AS history_verified,
                       p.id IS NOT NULL AS registered,p.computed_version,p.requested_version,p.data_through,
                       p.scope_snapshots IS NOT NULL AND p.rule_version=:displayRule AS has_snapshot
                FROM site_system s LEFT JOIN period_run_summary p
                  ON p.system_id=s.id AND p.period_type=:type AND p.period_start=:start
                WHERE s.id=:s AND s.deleted=0
                """,args("s",site,"type",type,"start",start,"displayRule",DISPLAY_RULE),
                (r,n)->new TrendStatus(r.getBoolean(1),r.getBoolean(2),r.getLong(3),r.getLong(4),
                        instant(r.getObject(5,LocalDateTime.class)),r.getBoolean(6)));
        if (period==null) throw new IllegalStateException("缺少系统统计核对状态");
        Long systemWork=workPeriods(site,type,from,end).stream().map(StoredWork::millis).findFirst().orElse(null);
        if (!period.hasCommittedDisplay())
            return new PeriodTrend(null,List.of(),List.of(),null,period.pending(),systemWork);
        return new PeriodTrend(runPeriods(site,type,from,end,system,false).stream().findFirst().orElse(null),
                heights(site,type,from,end,winch,false,DISPLAY,RUN_PARTICIPANTS),
                heights(site,type,from,end,system,false,DISPLAY,RUN_PARTICIPANTS),period.through(),period.pending(),systemWork);
    }

    /** 数据源、发布版本及所选曲线一次读取。即使某个周期或设备无曲线也保留核对状态。 */
    Map<AverageWindow,SavedAverage> displayAverages(String source, String winch, List<AverageWindow> windows,
                                                   Set<String> sources) {
        if (windows.isEmpty()) return Map.of();
        var keys=windows.stream().map(window->new Object[]{window.periodType(),window.startDate()}).toList();
        boolean byDay=windows.stream().anyMatch(AverageWindow::byDay);
        if (byDay && windows.stream().anyMatch(w->"MONTH".equals(w.periodType()) && !w.byDay()))
            throw new IllegalArgumentException("同一组曲线的月报口径应一致");
        var query=args("source",source,"windows",keys,"winch",winch,"sources",sources,"basis",DISPLAY,
                "group",RUN_PARTICIPANTS,"monthGroup",byDay?VALID_DAYS:RUN_PARTICIPANTS,"rule",DISPLAY_RULE);
        var byWindow=new HashMap<AverageWindow,AverageMetadata>();
        var heights=new HashMap<AverageWindow,List<Height>>();
        var damaged=new HashSet<AverageWindow>();
        // 先确定设备和来源键，再按对象、指标、周期和口径读取 ix_pheight_curve。
        return db.jdbc.query("""
                SELECT s.id,s.trend_backfill_verified_at IS NOT NULL AND s.trend_history_importing=0,
                       p.period_type,p.period_start,p.computed_version,p.requested_version,p.data_through,
                       p.scope_snapshots IS NOT NULL,p.rule_version,
                       k.point_source,h.height_m,h.rule_version,h.data_through,h.height_snapshot
                FROM data_source d JOIN site_system s ON s.id=d.system_id AND s.deleted=0
                LEFT JOIN period_run_summary p ON p.system_id=s.id AND (p.period_type,p.period_start) IN (:windows)
                LEFT JOIN (
                  SELECT w.system_id,'COMPONENT' AS scope,c.id AS scope_id,'ROPE_FORCE' AS metric_code,
                         CONCAT('ROPE',c.slot_no) AS point_source
                  FROM power_device w JOIN device_component c ON c.device_id=w.id
                  WHERE w.runtime_key=:winch AND w.deleted=0 AND c.component_type='TENSION_SENSOR' AND c.slot_no IN (1,2)
                  UNION ALL
                  SELECT w.system_id,'DEVICE',w.id,'MOTOR_FORCE','SERVO' FROM power_device w
                  WHERE w.runtime_key=:winch AND w.deleted=0
                  UNION ALL
                  SELECT w.system_id,'DEVICE',w.id,'ROPE_TOTAL','ROPE_TOTAL' FROM power_device w
                  WHERE w.runtime_key=:winch AND w.deleted=0
                ) k ON k.system_id=s.id AND k.point_source IN (:sources)
                LEFT JOIN period_height_summary h ON h.system_id=p.system_id
                  AND h.period_type=p.period_type AND h.period_start=p.period_start
                  AND h.scope=k.scope AND h.scope_id=k.scope_id AND h.metric_code=k.metric_code
                  AND h.value_basis=:basis AND h.participating_run_count>0
                  AND h.aggregation_key=CASE WHEN p.period_type='MONTH' THEN :monthGroup ELSE :group END
                  AND p.rule_version=:rule AND p.computed_version>0 AND p.data_through IS NOT NULL
                  AND p.scope_snapshots IS NOT NULL
                WHERE d.source_code=:source AND d.deleted=0
                ORDER BY p.period_start,p.period_type,k.point_source,h.height_m
                """,query,rs->{
            if (!rs.next()) throw new IllegalStateException("缺少系统统计核对状态");
            long site=rs.getLong(1);
            boolean verified=rs.getBoolean(2);
            do {
                var type=rs.getString(3);
                if (type==null) continue;
                var window=new AverageWindow(type,rs.getObject(4,LocalDate.class),byDay && "MONTH".equals(type));
                if (!byWindow.containsKey(window))
                    byWindow.put(window,new AverageMetadata(verified,rs.getLong(5),rs.getLong(6),
                            instant(rs.getObject(7,LocalDateTime.class)),rs.getBoolean(8),rs.getString(9)));
                var height=rs.getBigDecimal(11);
                if (height==null) continue;
                var point=new AverageRow(window,rs.getString(10),height,rs.getString(12),
                        instant(rs.getObject(13,LocalDateTime.class)),rs.getString(14));
                try {
                    var data=point.decode(db,winch,byWindow.get(window).dataThrough());
                    heights.computeIfAbsent(window,ignored->new ArrayList<>()).add(data);
                } catch (IllegalStateException invalid) {
                    damaged.add(window);
                }
            } while (rs.next());
            return savedAverages(site,windows,verified,byWindow,heights,damaged);
        });
    }

    private Map<AverageWindow,SavedAverage> savedAverages(long site,List<AverageWindow> windows,boolean verified,
            Map<AverageWindow,AverageMetadata> byWindow,Map<AverageWindow,List<Height>> heights,Set<AverageWindow> damaged) {

        var result=new LinkedHashMap<AverageWindow,SavedAverage>();
        for (var window:windows) {
            var at=window.startDate().atStartOfDay(BUSINESS_ZONE).toInstant();
            if(at.isBefore(lower(site,window.periodType(),at))){
                result.put(window,new SavedAverage(List.of(),null,0,0,null));
                continue;
            }
            var status=byWindow.get(window);
            var values=List.copyOf(heights.getOrDefault(window,List.of()));
            String reason=status==null?(verified?null:"HISTORY_UNVERIFIED"):status.unresolvedReason();
            if (damaged.contains(window)) reason="DISPLAY_POINT_SNAPSHOT_INVALID";
            result.put(window,new SavedAverage(values,status==null?null:status.dataThrough(),
                    status==null?0:status.computed(),status==null?0:status.requested(),reason));
        }
        return result;
    }

    private record AverageMetadata(boolean verifiedHistory, long computed, long requested,
                                   Instant dataThrough, boolean hasSnapshot, String rule) {
        String unresolvedReason() {
            if (!DISPLAY_RULE.equals(rule)) return "DISPLAY_RULE_OUTDATED";
            if (computed<=0 || dataThrough==null || !hasSnapshot) return "DISPLAY_VERSION_UNAVAILABLE";
            if (requested!=computed) return "DISPLAY_REBUILD_PENDING";
            return verifiedHistory?null:"HISTORY_UNVERIFIED";
        }
    }

    private record AverageRow(AverageWindow window, String source, java.math.BigDecimal height, String rule,
                              Instant dataThrough, String snapshot) {
        Height decode(SchemaJdbc db, String winch, Instant expectedThrough) {
            if (!DISPLAY_RULE.equals(rule) || !Objects.equals(dataThrough,expectedThrough) || snapshot==null)
                throw new IllegalStateException("展示高度点缺少同一提交版本的快照");
            var point=db.read(snapshot,Height.class);
            if (point==null || !winch.equals(point.scopeId()) || !source.equals(point.source())
                    || !window.periodType().equals(point.periodType())
                    || !window.startDate().atStartOfDay(BUSINESS_ZONE).toInstant().equals(point.periodStart())
                    || point.targetHeight()==null || point.targetHeight().compareTo(height)!=0
                    || point.contributingRuns()<=0 || point.value()==null || point.value().count()<=0 || point.value().sum()==null)
                throw new IllegalStateException("展示高度点与周期对象或有效样本不符");
            if (point.speed()!=null && (point.speed().count()<=0 || point.speed().sum()==null))
                return new Height(point.systemId(),point.scopeId(),point.source(),point.periodType(),point.periodStart(),
                        point.targetHeight(),point.value(),null,point.contributingRuns());
            return point;
        }
    }

    record TrendStatus(boolean historyVerified,boolean registered,long computed,long requested,Instant through,boolean hasSnapshot) {
        boolean hasCommittedDisplay() { return registered && computed>0 && through!=null && hasSnapshot; }
        boolean pending() { return !historyVerified || registered && (!hasCommittedDisplay() || computed!=requested); }
    }

    private record TrendVersion(long computed,long requested,boolean actualHeightPending) {}
    List<Period> periods(long site,String type,Instant from,Instant to,String scope,boolean all){
        from=lower(site,type,from);
        var committed=runPeriods(site,type,from,to,scope,all);
        if (all || scope==null || !scope.equals(db.jdbc.queryForObject(
                "SELECT runtime_key FROM site_system WHERE id=:s",args("s",site),String.class))) return committed;
        var byStart=new TreeMap<Instant,Period>();
        committed.forEach(period->byStart.put(period.start(),period));
        for (var work:workPeriods(site,type,from,to)) {
            Instant start=work.start().atStartOfDay(BUSINESS_ZONE).toInstant();
            var prior=byStart.get(start);
            byStart.put(start,prior==null
                    ?new Period(scope,scope,type,start,work.end().atStartOfDay(BUSINESS_ZONE).toInstant(),
                            0,0,0,0,0,Map.of(),0,work.computedAt(),0,work.millis())
                    :prior.withSystemWorkMillis(work.millis()));
        }
        return List.copyOf(byStart.values());
    }

    private List<Period> runPeriods(long site,String type,Instant from,Instant to,String scope,boolean all){
        var rows=db.jdbc.queryForList("SELECT scope_snapshots FROM period_run_summary WHERE system_id=:s AND period_type=:type AND period_start>=:from AND period_start<:to AND scope_snapshots IS NOT NULL ORDER BY period_start",args("s",site,"type",type,"from",from.atZone(BUSINESS_ZONE).toLocalDate(),"to",to.atZone(BUSINESS_ZONE).toLocalDate()),String.class);
        List<Period> output=new ArrayList<>();for(String row:rows)try{List<Period> p=db.mapper.readValue(row,db.mapper.getTypeFactory().constructCollectionType(List.class,Period.class));p.stream().filter(v->all||Objects.equals(scope,v.scopeId())).forEach(output::add);}catch(Exception e){throw new IllegalStateException("周期摘要无法读取",e);}return output;
    }
    List<Height> heights(long site,String type,Instant from,Instant to,String scope,boolean all,String valueBasis,String aggregationKey) {
        from=lower(site,type,from);
        return db.list("""
                SELECT h.height_snapshot FROM period_height_summary h JOIN period_run_summary p
                  ON p.system_id=h.system_id AND p.period_type=h.period_type AND p.period_start=h.period_start
                WHERE h.system_id=:s AND h.period_type=:type AND h.period_start>=:from AND h.period_start<:to
                  AND h.value_basis=:valueBasis AND h.aggregation_key=:aggregationKey AND h.participating_run_count>0
                  AND h.height_snapshot IS NOT NULL AND p.computed_version>0 AND p.data_through IS NOT NULL
                  AND p.scope_snapshots IS NOT NULL
                  AND (h.value_basis<>'DISPLAY' OR (p.rule_version=:displayRule AND h.rule_version=:displayRule))
                """+(all?" AND p.computed_version=p.requested_version"
                        :" AND JSON_UNQUOTE(JSON_EXTRACT(h.height_snapshot,'$.scopeId'))=:scope")
                +" ORDER BY h.period_start,h.height_m,h.metric_code",
                args("s",site,"type",type,"from",from.atZone(BUSINESS_ZONE).toLocalDate(),
                        "to",to.atZone(BUSINESS_ZONE).toLocalDate(),"scope",scope,
                        "valueBasis",valueBasis,"aggregationKey",aggregationKey,"displayRule",DISPLAY_RULE),Height.class);
    }
    void save(RuntimeHistoryDao.PeriodWork work,List<Period> values,List<Height> heights){
        save(work,values,heights,List.of());
    }
    void save(RuntimeHistoryDao.PeriodWork work,List<Period> values,List<Height> heights,List<Height> actualHeights){
        save(work,values,heights,actualHeights,List.of());
    }
    void save(RuntimeHistoryDao.PeriodWork work,List<Period> values,List<Height> heights,List<Height> actualHeights,
              List<Height> dayMeans){
        long site=db.siteByKey(work.systemId());var p=args("s",site,"type",work.periodType(),"start",work.start().atZone(BUSINESS_ZONE).toLocalDate());
        if (db.lockImportState(site)) return;
        var existing=db.jdbc.query("""
                SELECT requested_version,computed_version,actual_height_rebuild_pending FROM period_run_summary
                WHERE system_id=:s AND period_type=:type AND period_start=:start FOR UPDATE
                """,p,(r,n)->new TrendVersion(r.getLong(2),r.getLong(1),r.getBoolean(3))).stream().findFirst().orElse(null);
        if (existing==null || existing.requested()!=work.version() || existing.computed()>=work.version()
                || existing.actualHeightPending()!=work.rebuildActualHeight()) return;
        Instant through=work.dataThrough()==null?work.end():work.dataThrough();
        Instant now=Instant.now();
        Period system=values.stream().filter(v->v.scopeId().equals(work.systemId())).findFirst().orElse(new Period(work.systemId(),work.systemId(),work.periodType(),work.start(),work.end(),0,0,0,0,0,Map.of(),work.version(),Instant.now(),0));
        long interrupted=Math.max(0,system.started()-system.normalCompleted()-system.abnormalCompleted()-system.abnormalEnded()-system.running());
        db.jdbc.update("UPDATE period_run_summary SET started_count=:started,normal_completed_count=:normal,abnormal_completed_count=:abnormal,abnormal_ended_count=:ended,interrupted_count=:interrupted,open_count=:open,motion_ms=:motion,data_through=:through,computed_at=:now,rule_version=:rule,computed_version=:version,scope_snapshots=:payload,actual_height_rebuild_pending=0 WHERE system_id=:s AND period_type=:type AND period_start=:start",
                p.addValue("started",system.started()).addValue("normal",system.normalCompleted()).addValue("abnormal",system.abnormalCompleted()).addValue("ended",system.abnormalEnded()).addValue("interrupted",interrupted).addValue("open",system.running()).addValue("motion",system.motionMillis()).addValue("through",time(through)).addValue("now",time(now)).addValue("rule",DISPLAY_RULE).addValue("version",work.version()).addValue("payload",db.json(values)));
        replacePeriodHeights(site,work,heights,DISPLAY,RUN_PARTICIPANTS,system.started(),through,now);
        if ("MONTH".equals(work.periodType()))
            replacePeriodHeights(site,work,dayMeans,DISPLAY,VALID_DAYS,system.started(),through,now);
        if (work.rebuildActualHeight()) replacePeriodHeights(site,work,actualHeights,ACTUAL,RUN_PARTICIPANTS,system.started(),through,now);
        if ("DAY".equals(work.periodType()))
            markLongPeriods(site,work.start().atZone(BUSINESS_ZONE).toLocalDate());
    }
    private void replacePeriodHeights(long site,RuntimeHistoryDao.PeriodWork work,List<Height> heights,String basis,String group,
                                      long started,Instant through,Instant now) {
        var start=work.start().atZone(BUSINESS_ZONE).toLocalDate();
        db.jdbc.update("""
                DELETE FROM period_height_summary WHERE system_id=:s AND period_type=:type AND period_start=:start
                  AND value_basis=:valueBasis AND aggregation_key=:aggregationKey
                """,args("s",site,"type",work.periodType(),"start",start,"valueBasis",basis,"aggregationKey",group));
        var batch=new HeightBatch(site,"period_height_summary");
        for(Height h:heights){
            var scope=batch.scope(h);
            if (scope==null && (work.rebuildActualHeight() || VALID_DAYS.equals(group))) throw new IllegalStateException("无法确定历史高度汇总的设备 " + h.scopeId());
            if (scope==null) continue;
            Measure m=h.value();
            batch.add(row("system_id",site,"period_type",work.periodType(),"period_start",start,"period_end",work.end().atZone(BUSINESS_ZONE).toLocalDate(),"scope",scope.kind(),"scope_id",scope.id(),"metric_code",scope.metric(),"height_m",h.targetHeight(),"value_basis",basis,"aggregation_key",group,
                    "run_mean_sum",m.sum(),"participating_run_count",h.contributingRuns(),"expected_run_count",Math.max(started,h.contributingRuns()),"min_value",m.minimum(),"max_value",m.maximum(),"rule_version",DISPLAY.equals(basis)?DISPLAY_RULE:RunHistoryBo.RULE,"data_through",time(through),"computed_at",time(now),"height_snapshot",db.json(h)));
        }
        batch.flush();
    }
    void runHeights(String device,String code,long version,List<Height> values){
        Run run=runs.run(device,code).orElseThrow();long id=db.runId(run.recordCode()),site=db.site(device);db.lockSite(site);
        Long current=db.jdbc.queryForObject("SELECT summary_version FROM run_record WHERE id=:r FOR UPDATE",args("r",id),Long.class);if(current==null||current!=version)return;
        runs.cache(device,code,version,values);
        replaceRunHeightBasis(site,id,run,values,run.actualForceDisplay()?ACTUAL:DISPLAY);
    }
    void replaceRunHeightBasis(long site,long id,Run run,List<Height> values,String basis) {
        db.jdbc.update("""
                DELETE FROM run_height_summary WHERE system_id=:s AND run_id=:r
                  AND value_basis=:basis AND aggregation_key=:group
                """,args("s",site,"r",id,"basis",basis,"group",RUN_PARTICIPANTS));
        var batch=new HeightBatch(site,"run_height_summary");
        for(Height h:values){var scope=batch.scope(h);if(scope==null)continue;Measure m=h.value();if(m==null||m.count()==0)continue;
            batch.add(row("system_id",site,"run_id",id,"scope",scope.kind(),"scope_id",scope.id(),"metric_code",scope.metric(),"height_m",h.targetHeight(),"value_basis",basis,"aggregation_key",RUN_PARTICIPANTS,"sum_value",m.sum(),"expected_count",m.count(),"valid_count",m.count(),"min_value",m.minimum(),"max_value",m.maximum(),"rule_version",RunHistoryBo.RULE,"data_through",time(run.observedThrough()),"computed_at",time(Instant.now()),"height_snapshot",db.json(h)));
        }
        batch.flush();
    }

    // 同一组高度共用设备归属。分批仅减少数据库往返，所有批次仍随原事务一起提交或回滚。
    private final class HeightBatch {
        private record Key(String scope,String source) {}
        private final long site;
        private final String table;
        private final Map<Key,Optional<RunDataStore.Scope>> scopes=new HashMap<>();
        private final List<Map<String,Object>> rows=new ArrayList<>(64);

        HeightBatch(long site,String table) { this.site=site; this.table=table; }

        RunDataStore.Scope scope(Height h) {
            return scopes.computeIfAbsent(new Key(h.scopeId(),h.source()),
                    key->Optional.ofNullable(runs.scope(site,key.scope(),key.source()))).orElse(null);
        }

        void add(Map<String,Object> row) {
            rows.add(row);
            if (rows.size()==64) flush();
        }

        void flush() {
            if (rows.isEmpty()) return;
            db.putGroup(table,rows);
            rows.clear();
        }
    }

    boolean ready(String source,String type,Instant from,Instant to){
        from=lower(db.site(source),type,from);
        return db.id("""
                SELECT COUNT(*) FROM period_run_summary
                WHERE system_id=:s AND period_type=:type AND period_start>=:from AND period_start<:to
                  AND (requested_version<>computed_version OR computed_version=0 OR data_through IS NULL
                    OR scope_snapshots IS NULL OR rule_version<>:displayRule)
                """,args("s",db.site(source),"type",type,"from",from.atZone(BUSINESS_ZONE).toLocalDate(),
                "to",to.atZone(BUSINESS_ZONE).toLocalDate(),"displayRule",DISPLAY_RULE))==0;
    }
}
