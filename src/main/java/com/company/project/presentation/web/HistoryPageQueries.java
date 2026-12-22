package com.company.project.presentation.web;

import com.company.project.domain.bo.telemetry.HistoryTimingDisplay;

import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.bo.telemetry.HistoryReader;
import com.company.project.domain.bo.telemetry.RunHistoryBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Period;
import com.company.project.domain.exception.PageApiException;
import com.company.project.dto.page.PageRequests.*;
import com.company.project.service.CleaningLobbyService;
import com.company.project.vo.page.PageResponses.*;
import org.springframework.security.core.Authentication;
import java.math.BigDecimal;
import com.company.project.domain.bo.ForceValues;
import com.company.project.domain.bo.ForceReadingPrecision;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;

/** 历史HTTP查询组织与单位/身份转换；生命周期和统计由业务模块提供。 */
final class HistoryPageQueries {
    private static final Duration RECENT_RUN_DETAIL_DELAY = Duration.ofSeconds(10);
    private static final Map<String,Integer> COMPARISON_SOURCES = Map.of("ROPE1",1,"ROPE2",2,"SERVO",4);
    private final CleaningLobbyService lobby;
    private final PageAccess access;
    HistoryPageQueries(CleaningLobbyService lobby,PageAccess access){this.lobby=lobby;this.access=access;}
    private HistoryReader reader(PageAccess.Resolved resolved) {
        HistoryReader value=lobby.history(resolved.context());
        if(value==null)throw new PageApiException(503,"HISTORY_NOT_READY","正式历史尚未启用");
        return value;
    }
    /** 按轮次开始时间分页，另用独立游标读取有历史的业务日期。 */
    RunListResponse list(RunListQuery q,Authentication auth) {
        var resolved=access.resolve(q.getSystemCode(),null,"device:read",auth);
        if(q.getWinchCode()!=null)access.winch(resolved.system(),q.getWinchCode());
        var reader=reader(resolved);
        var from=q.getStartTime()==null?null:q.getStartTime().toInstant();
        var to=q.getEndTime()==null?null:q.getEndTime().toInstant();
        var range=q.getStateRange();
        boolean observed=!"ENDED".equals(range) && "FIRST_OBSERVED".equals(q.getDateBasis());
        String dateBasis=observed?"OBSERVED_OVERLAP":"STARTED";
        boolean legacy="ENDED".equals(range) && q.getRunResult()==null;
        var offset=Math.multiplyExact(q.getPage()-1,q.getPageSize());
        var page=legacy?reader.runs(from,to,null,offset,q.getPageSize())
                :reader.historyRuns(from,to,q.getRunResult(),range,observed,offset,q.getPageSize());
        String datesKey=q.getSystemCode()+"/dates"+(legacy?"":"/"+range+"/"+dateBasis+"/"+q.getRunResult());
        int dateOffset=cursor(q.getAvailableDatesCursor(),datesKey);
        List<LocalDate> dates=List.of();
        if(q.isIncludeAvailableDates())dates=legacy?reader.dates(dateOffset,501)
                :reader.historyDates(range,q.getRunResult(),observed,dateOffset,501);
        boolean datesComplete=q.isIncludeAvailableDates()&&dates.size()<=500;
        return RunListResponse.builder().systemCode(q.getSystemCode()).entries(page.entries().stream().map(this::entry).toList())
                .total(page.total()).page(q.getPage()).pageSize(q.getPageSize())
                .filters(new RunFilters("RUN",from,to,true,dateBasis,q.getRunResult(),q.getWinchCode(),range))
                .availableDates(dates.stream().limit(500).toList()).availableDatesComplete(datesComplete)
                .availableDatesNextCursor(!q.isIncludeAvailableDates()||datesComplete?null:encode(dateOffset+500,datesKey))
                .datesBasis(dateBasis).asOf(Instant.now()).build();
    }
    /** 组织单轮曲线与关联事件，采样页和事件页分别维护游标。 */
    RunDetailResponse detail(RunDetailQuery q,Authentication auth) {
        var resolved=access.resolve(q.getSystemCode(),null,"device:read",auth);var reader=reader(resolved);
        if(q.getWinchCode()!=null)access.winch(resolved.system(),q.getWinchCode());
        var key=RunHistoryBo.storedRunKey(q.getRecordCode());
        boolean rawPoints="RAW".equals(q.getResolution());
        boolean comparison=!rawPoints && q.isComparisonOnly() && q.getEventCursor()==null && q.getSources()!=null
                && Arrays.stream(q.getSources().split(",")).allMatch(COMPARISON_SOURCES::containsKey);
        Run run=(comparison?reader.comparisonRun(key):reader.run(key)).orElseThrow(()->missing("RECORD_NOT_FOUND"));
        String identity=q.getSystemCode()+"/"+q.getRecordCode()+"/"+q.getWinchCode()+"/"+q.getResolution()+"/"+q.getFromAt()+"/"+q.getToAt()+"/"+q.getHeightMin()+"/"+q.getHeightMax()+"/"+q.getMaxPointsPerSeries()+"/"+q.getGroupNos()+"/"+q.getSources();
        boolean tonnes = "t".equals(q.getForceUnit());
        if (tonnes) identity += "/t";
        int offset=cursor(q.getCursor(),identity),limit=q.getMaxPointsPerSeries();
        int eventOffset=cursor(q.getEventCursor(),q.getSystemCode()+"/"+q.getRecordCode()+"/events");
        // 仅单轮对比页省略结束时间。上一轮校验和 RAW 分页仍需比对结束边界。
        RunEntry summary = entry(run,comparison);
        if (tonnes) summary = summary.toBuilder().unit("t").maxTension(exactTonnes(summary.maxTension()))
                .minTension(exactTonnes(summary.minTension())).averageTension(exactTonnes(summary.averageTension())).build();
        var response = RunDetailResponse.builder().systemCode(q.getSystemCode()).entry(summary)
                .heightMin(bound(run,"heightMin")).heightMax(bound(run,"heightMax"))
                .heightLimits(new HeightLimits(bound(run,"heightMin"),bound(run,"heightMax"),"CONFIGURATION",null))
                .dataRange(new TimeRange(run.startedAt(),run.observedThrough(),true)).resolution(q.getResolution())
                .notices(List.of());
        if (q.isDeferRecentCompletion() && !rawPoints && q.getCursor()==null && q.getEventCursor()==null) {
            var now=Instant.now();
            long remaining=remainingDetailDelayMillis(run,now);
            if (remaining>0) {
                return response.asOf(now).detailRetryAfterMs(remaining).complete(false).loadedPointCount(0)
                        .sensors(List.of()).servos(List.of()).winchTotals(List.of()).systemTotals(List.of())
                        .speeds(List.of()).exceptionEvents(List.of()).build();
            }
        }
        // 按运行当时的留存策略决定 RAW 返回实测上行批次还是带真实坐标的代表点。
        boolean representativeRaw=rawPoints&&com.company.project.domain.bo.telemetry.RunHistoryBo.REPRESENTATIVE_STORAGE
                .equals(run.configuration().get("historySamplePolicy"));
        var groups=q.getGroupNos()==null?Set.<String>of():new HashSet<>(Arrays.asList(q.getGroupNos().split(",")));
        var sources=q.getSources()==null?Set.<String>of():new HashSet<>(Arrays.asList(q.getSources().split(",")));
        var winches=resolved.system().winches().stream()
                .filter(w->q.getWinchCode()==null||q.getWinchCode().equals(w.winchCode()))
                .filter(w->groups.isEmpty()||groups.contains(Integer.toString(w.groupNo()))).toList();
        int winchMask=winches.stream().mapToInt(w->1<<(w.groupNo()-1)).reduce(0,(a,b)->a|b);
        int sourceMask=comparison ? sources.stream().mapToInt(COMPARISON_SOURCES::get).reduce(0,(a,b)->a|b) : 0;
        List<ComparisonPoint> direct=sourceMask!=0 && tonnes && winchMask!=0
                && RunHistoryBo.INDEPENDENT_DETAIL_RULE.equals(run.configuration().get("detailRuleVersion"))
                ?reader.comparisonPoints(run.recordCode(),winchMask,sourceMask):List.of();
        List<SavedFrame> loaded;
        if (!direct.isEmpty()) {
            loaded=List.of();
        } else if (!rawPoints) {
            var saved=overviewFrames(reader,List.of(run),winchMask,tonnes);
            loaded=heightFrames(reader,run.recordCode(),winchMask,tonnes,saved);
        } else if (tonnes) {
            loaded = reader.storedForceFrames(run.recordCode(),offset,limit+1,winchMask,!representativeRaw);
        } else {
            loaded = representativeRaw ? reader.selectedFrames(run.recordCode(),offset,limit+1,winchMask)
                    : reader.upwardFrames(run.recordCode(),offset,limit+1,winchMask);
        }
        boolean complete=!rawPoints||loaded.size()<=limit;
        List<SavedFrame> frames=loaded.stream().limit(rawPoints?limit:loaded.size()).filter(f->q.getFromAt()==null||!f.sampledAt().isBefore(q.getFromAt().toInstant()))
                .filter(f->q.getToAt()==null||f.sampledAt().isBefore(q.getToAt().toInstant())).toList();
        Set<String> returnedFrames=new HashSet<>();
        List<RunSeries> sensors=new ArrayList<>(),motors=new ArrayList<>(),totals=new ArrayList<>(),speeds=new ArrayList<>();
        for(var winch:winches) {
            for(String source:List.of("ROPE1","ROPE2","SERVO","ROPE_TOTAL","SPEED")) {
                if(!sources.isEmpty()&&!sources.contains(source))continue;
                var sourceFrames=representativeRaw?frames.stream().filter(f->{
                    var selection=f.selections().get(winch.groupNo());
                    return selection!=null&&selection.heightNode()&&selection.includes(source);
                }).toList():frames;
                var points=direct.isEmpty()?points(sourceFrames,winch,source,q.getHeightMin(),q.getHeightMax(),rawPoints)
                        :comparisonPoints(direct,winch,source,q);
                if(!rawPoints) {
                    var upward=points.stream().filter(p -> "PRODUCTION_UP".equals(p.motionRole()) && "UP".equals(p.direction())).toList();
                    points=heightGrid(upward,bound(run,"heightMin"),bound(run,"heightMax"));
                    complete &= points.size()<=offset+(long)limit;
                    points=points.stream().skip(offset).limit(limit).toList();
                    points.stream().map(ChartPoint::sampleKey).filter(Objects::nonNull).forEach(returnedFrames::add);
                }
                String sensor=source.equals("ROPE1")||source.equals("ROPE2")?winch.sensors().stream()
                        .filter(s->s.ropeNo()==(source.equals("ROPE1")?1:2)).map(PageSystemBo.Sensor::sensorCode).findFirst().orElse(null):null;
                boolean speedSeries = "SPEED".equals(source);
                if (tonnes) points = displayPoints(points, speedSeries);
                var series=RunSeries.builder().id(winch.winchCode()+"/"+source).name(name(source)).winchCode(winch.winchCode())
                        .groupNo(winch.groupNo()).ropeNo(sensor==null?null:Integer.valueOf("ROPE1".equals(source)?1:2))
                        .sensorCode(sensor).sourceRole(source).unit(speedSeries ? "m/min" : q.getForceUnit())
                        .empty(points.isEmpty()).points(points).segments(comparison?List.of():segments(points)).build();
                if(source.startsWith("ROPE")&&!source.equals("ROPE_TOTAL"))sensors.add(series);
                else if(source.equals("SERVO"))motors.add(series);else if(source.equals("SPEED"))speeds.add(series);else totals.add(series);
            }
        }
        Page<Event> eventPage=comparison?new Page<>(List.of(),0):reader.events(Instant.EPOCH,Instant.now().plusSeconds(1),Boolean.TRUE,null,run.recordCode(),eventOffset,101);
        List<EventSummary> events=eventPage.entries().stream().limit(100).map(e->eventSummary(resolved.system(),e)).toList();
        // 只有查询整套系统且没有限定来源时，附带四机对齐的系统总力曲线。
        boolean includeSystem=q.getWinchCode()==null&&groups.isEmpty()&&sources.isEmpty();
        List<ChartPoint> systemPoints=!includeSystem?List.of():reader.systemRunHeights(run,q.getFromAt()==null?null:q.getFromAt().toInstant(),q.getToAt()==null?null:q.getToAt().toInstant()).stream()
                .filter(h->h.source().equals("ROPE_TOTAL"))
                .filter(h->q.getHeightMin()==null||h.targetHeight().compareTo(q.getHeightMin())>=0)
                .filter(h->q.getHeightMax()==null||h.targetHeight().compareTo(q.getHeightMax())<=0)
                .map(HistoryPageQueries::heightPoint)
                .map(point -> rawPoints ? point : point.toBuilder().motionRole("PRODUCTION_UP").build()).toList();
        systemPoints=systemPoints.stream().skip(offset).limit(limit+1L).toList();
        if(!rawPoints&&systemPoints.size()>limit)complete=false;
        systemPoints=systemPoints.stream().limit(limit).toList();
        if (tonnes) systemPoints = displayPoints(systemPoints, false);
        var systemSeries=RunSeries.builder().id("SYSTEM/ROPE_TOTAL").name("八传感器高度对齐总拉力").sourceRole("SYSTEM_ROPE_TOTAL")
                .unit(q.getForceUnit()).empty(systemPoints.isEmpty()).points(systemPoints).segments(segments(systemPoints)).build();
        return response.sensors(sensors).servos(motors).winchTotals(totals).speeds(speeds)
                .systemTotals(includeSystem?List.of(systemSeries):List.of())
                .asOf(Instant.now()).complete(complete).nextCursor(complete?null:encode(offset+limit,identity))
                .loadedPointCount(rawPoints?frames.size():returnedFrames.size()).aggregation(new Aggregation(rawPoints&&!representativeRaw?"SAVED_RUNTIME_OBSERVATIONS":"SAVED_HEIGHT_WINDOW_REPRESENTATIVES",rawPoints&&!representativeRaw?null:new BigDecimal("0.5"),
                        String.valueOf(run.configuration().getOrDefault("selectionRuleVersion",com.company.project.domain.bo.telemetry.RunHistoryBo.RULE)),Long.toString(run.lastSequence()),representativeRaw?"按拉力来源返回已保存代表点的实测高度和采样时刻":rawPoints?"只展示实际确认上行的采样，保留实测高度和采样时刻":"读取本轮已保存的上行高度代表点"))
                .exceptionEvents(events).eventTotal(eventPage.total()).eventsComplete(eventOffset+events.size()>=eventPage.total())
                .eventNextCursor(eventOffset+events.size()>=eventPage.total()?null:encode(eventOffset+events.size(),q.getSystemCode()+"/"+q.getRecordCode()+"/events"))
                .build();
    }
    private static List<ChartPoint> comparisonPoints(List<ComparisonPoint> rows,PageSystemBo.Winch winch,
                                                     String source,RunDetailQuery q) {
        var points=new ArrayList<ChartPoint>();
        for (var row:rows) {
            if (!winch.winchId().equals(row.winchId()) || !source.equals(row.source())) continue;
            if (!"SERVO".equals(source) && winch.sensors().stream().noneMatch(sensor->
                    sensor.sensorId().equals(row.sensorId()) && source.equals("ROPE"+sensor.ropeNo()))) continue;
            if (q.getFromAt()!=null && row.time().isBefore(q.getFromAt().toInstant())
                    || q.getToAt()!=null && !row.time().isBefore(q.getToAt().toInstant())
                    || q.getHeightMin()!=null && row.height().compareTo(q.getHeightMin())<0
                    || q.getHeightMax()!=null && row.height().compareTo(q.getHeightMax())>0) continue;
            var speed=ForceReadingPrecision.nonnegativeSpeed(row.speed());
            var seq=Long.toString(row.sequence());
            points.add(ChartPoint.builder().sampleKey(row.sampleKey()).sampleFrameId(row.sampleKey()).sequence(seq)
                    .time(row.time()).height(row.height()).value(row.kilograms()).quality("GOOD").valueValid(true)
                    .speed(speed).speedValid(speed!=null).speedSampleCount(speed==null?0L:1L).sampleCount(1L)
                    .direction("UP").motionRole("PRODUCTION_UP").segmentCode(row.segment())
                    .heightRuleVersion(RunHistoryBo.RULE).computedVersion(seq).build());
        }
        return points;
    }

    static long remainingDetailDelayMillis(Run run,Instant now) {
        if (!"ENDED".equals(run.state()) || run.endedAt()==null
                || !("TRAVEL_COMPLETED".equals(run.endReason()) || "EARLY_RETURN".equals(run.endReason()))) return 0;
        var age=Duration.between(run.endedAt(),now);
        if (age.isNegative() || age.compareTo(RECENT_RUN_DETAIL_DELAY)>=0) return 0;
        return RECENT_RUN_DETAIL_DELAY.toMillis()-age.toMillis();
    }
    private static Map<String,List<SavedFrame>> overviewFrames(HistoryReader reader,List<Run> runs,int mask,boolean storedForce) {
        var keys=runs.stream().filter(run->RunHistoryBo.INDEPENDENT_DETAIL_RULE.equals(run.configuration().get("detailRuleVersion")))
                .map(Run::recordCode).toList();
        return keys.isEmpty() || mask==0 ? Map.of() : reader.overviewFrames(keys,mask,storedForce);
    }

    private static List<SavedFrame> heightFrames(HistoryReader reader,String code,int winchMask,boolean storedForce,
                                                 Map<String,List<SavedFrame>> saved) {
        if(winchMask==0)return List.of();
        var overview=saved.get(code);
        if (overview!=null) return overview;
        final int batchSize=500;
        List<SavedFrame> frames=new ArrayList<>();
        for(int offset=0;;offset+=batchSize) {
            var batch=storedForce ? reader.storedForceFrames(code,offset,batchSize,winchMask,false)
                    : reader.selectedFrames(code,offset,batchSize,winchMask);
            frames.addAll(batch);
            if(batch.size()<batchSize)return frames;
        }
    }

    private static List<ChartPoint> displayPoints(List<ChartPoint> points, boolean speedSeries) {
        return points.stream().map(point -> point.toBuilder().height(ForceReadingPrecision.height(point.height()))
                .actualHeight(null).speed(ForceReadingPrecision.speed(point.speed()))
                .value(speedSeries ? ForceReadingPrecision.speed(point.value()) : ForceReadingPrecision.tonnes(point.value()))
                .minimum(speedSeries ? ForceReadingPrecision.speed(point.minimum()) : ForceReadingPrecision.tonnes(point.minimum()))
                .maximum(speedSeries ? ForceReadingPrecision.speed(point.maximum()) : ForceReadingPrecision.tonnes(point.maximum()))
                .build()).toList();
    }
    private static List<ChartPoint> heightGrid(List<ChartPoint> points, BigDecimal lowerLimit, BigDecimal upperLimit) {
        Map<BigDecimal,ChartPoint> heights=new TreeMap<>();
        var step=new BigDecimal("0.5");
        for(var point:points) {
            if(point.height()==null || point.height().remainder(step).signum()!=0
                    && (lowerLimit==null || point.height().compareTo(lowerLimit)!=0)
                    && (upperLimit==null || point.height().compareTo(upperLimit)!=0))continue;
            // 老记录可能同一高度重复选点；优先保留第一个有读数的代表点。
            heights.merge(point.height(),point,(old,current)->!Boolean.TRUE.equals(old.valueValid())&&Boolean.TRUE.equals(current.valueValid())?current:old);
        }
        return List.copyOf(heights.values());
    }
    /** 将已入库的静止起点映射到曲线；起点的来源身份不会被当成本轮实测采样键。 */
    private static ChartPoint savedStart(Run run,PageSystemBo.Winch winch,String source) {
        var point=run.startPoints().get(winch.winchId());
        if(point==null)return null;
        if("SPEED".equals(source)) {
            var speed = ForceReadingPrecision.nonnegativeSpeed(point.speed());
            return startPoint(point.height(),speed,speed,speed==null?"MISSING":"GOOD");
        }
        var reading=point.readings().get(source);
        if(reading==null)return startPoint(point.height(),point.speed(),null,"MISSING");
        return startPoint(point.height(),point.speed(),reading.value(),
                run.recordCode().equals(reading.recordCode())?"GOOD":"LAST_KNOWN");
    }
    private static ChartPoint savedSystemStart(Run run,List<PageSystemBo.Winch> winches) {
        if(winches.size()!=4)return null;
        var starts=winches.stream().map(w->run.startPoints().get(w.winchId())).toList();
        if(starts.stream().anyMatch(Objects::isNull))return null;
        var readings=starts.stream().map(p->p.readings().get("ROPE_TOTAL")).toList();
        var first=starts.get(0);
        if(readings.stream().anyMatch(Objects::isNull)
                ||readings.stream().map(StartReading::sampleKey).distinct().count()!=1)
            return startPoint(first.height(),first.speed(),null,"MISSING");
        var total=readings.stream().map(StartReading::value).reduce(BigDecimal.ZERO,BigDecimal::add);
        return startPoint(first.height(),first.speed(),total,
                run.recordCode().equals(readings.get(0).recordCode())?"GOOD":"LAST_KNOWN");
    }
    private static ChartPoint startPoint(BigDecimal height,BigDecimal speed,BigDecimal value,String quality) {
        speed = ForceReadingPrecision.nonnegativeSpeed(speed);
        return ChartPoint.builder().height(height).speed(speed).value(value).valueValid(value!=null).speedValid(speed!=null)
                .quality(quality).motionRole("OBSERVATION").sampleCount(0L).speedSampleCount(0L).build();
    }
    private static List<ChartPoint> withSavedStart(List<ChartPoint> points,ChartPoint start,BigDecimal min,BigDecimal max) {
        if(start==null||min!=null&&start.height().compareTo(min)<0||max!=null&&start.height().compareTo(max)>0)return points;
        List<ChartPoint> result=new ArrayList<>(points.size()+1);
        result.add(start);
        points.stream().filter(p->p.height()!=null&&p.height().compareTo(start.height())!=0).forEach(result::add);
        return result;
    }
    /** 用采样键查单点详情，输出该批确认上行的设备读数。 */
    SamplePointResponse point(SamplePointQuery q,Authentication auth) {
        var resolved=access.resolve(q.getSystemCode(),null,"device:read",auth);
        if(q.getWinchCode()!=null)access.winch(resolved.system(),q.getWinchCode());
        var history=reader(resolved);
        var recordKey=RunHistoryBo.storedRunKey(q.getRecordCode());
        var frame=history.upwardFrame(recordKey,q.getSampleKey())
                .or(()->history.frame(recordKey,q.getSampleKey()).filter(f->f.selections().values().stream().anyMatch(Selection::carriedStart)))
                .orElseThrow(()->missing("SAMPLE_NOT_FOUND"));
        var rows=readings(resolved.system(),frame.sample(),q.getWinchCode()).stream().map(row->{
            var configured=resolved.system().winches().stream().filter(w->w.winchCode().equals(row.winchCode())).findFirst().orElseThrow();
            var selection=frame.selections().get(configured.groupNo());
            if(selection!=null&&selection.carriedStart())return new WinchReadings(row.winchCode(),selection.plotHeight(),null,row.direction(),row.sources());
            if(!"UP".equals(row.direction()))return null;
            return selection!=null&&selection.compressed()?new WinchReadings(row.winchCode(),selection.plotHeight(),row.speed(),row.direction(),row.sources()):row;
        }).filter(Objects::nonNull).toList();
        if(rows.isEmpty())throw missing("SAMPLE_NOT_FOUND");
        return SamplePointResponse.builder().systemCode(q.getSystemCode()).recordCode(q.getRecordCode()).sampleKey(frame.sampleKey())
                .sampleFrameId(frame.sampleKey()).time(frame.sampledAt()).winchReadings(rows).build();
    }
    /** RAW 使用实际高度，高度视图以区间终点作横坐标，仍保留实测高度和采样时刻。 */
    private List<ChartPoint> points(List<SavedFrame> frames,PageSystemBo.Winch winch,String source,BigDecimal min,BigDecimal max,boolean raw) {
        List<ChartPoint> output=new ArrayList<>();
        for(var frame:frames) {
            var selection=frame.selections().get(winch.groupNo());
            if(raw&&(selection==null||!selection.carriedStart())) {
                var reading=frame.sample().winches().stream().filter(w->winch.winchId().equals(w.winchId())).findFirst().orElse(null);
                if(reading==null||!"UP".equals(reading.direction()))continue;
                var height=reading.heightMeters();
                if(min!=null&&(height==null||height.compareTo(min)<0)||max!=null&&(height==null||height.compareTo(max)>0))continue;
                var value=value(frame.sample(),winch,source);
                var fault=invalidReason(frame.sample(),winch,source);
                output.add(ChartPoint.builder().sampleKey(frame.sampleKey()).sampleFrameId(frame.sampleKey()).sequence(Long.toString(frame.sequence()))
                        .time(frame.sampledAt()).height(height).actualHeight(height).value(value).speed(reading.speed()).direction(reading.direction())
                        .motionRole("PRODUCTION_UP")
                        .valueValid(value!=null).quality(pointQuality(source,value,fault)).missingReason(fault).speedValid(reading.speed()!=null)
                        .sampleCount(value==null?0L:1L).speedSampleCount(reading.speed()==null?0L:1L)
                        .computedVersion(Long.toString(frame.sequence())).segmentCode("OBSERVED/"+winch.winchCode()+"/"+reading.direction()).build());
                continue;
            }
            if(selection==null||!selection.heightNode()||selection.targetHeight()==null||!selection.includes(source))continue;
            var reading=frame.sample().winches().stream().filter(w->winch.winchId().equals(w.winchId())).findFirst().orElse(null);
            if(reading==null)continue;
            BigDecimal axis=selection.plotHeight();
            if(min!=null&&(axis==null||axis.compareTo(min)<0)||max!=null&&(axis==null||axis.compareTo(max)>0))continue;
            BigDecimal value=value(frame.sample(),winch,source);
            var fault=invalidReason(frame.sample(),winch,source);
            output.add(ChartPoint.builder().sampleKey(frame.sampleKey()).sampleFrameId(frame.sampleKey()).sequence(Long.toString(frame.sequence()))
                    .time(frame.sampledAt()).height(axis).actualHeight(reading.heightMeters())
                    .value(value).valueValid(value!=null).quality(selection.carriedStart() && value!=null?"LAST_KNOWN":pointQuality(source,value,fault)).missingReason(fault)
                    .speedValid(!selection.carriedStart()&&reading.speed()!=null).speed(selection.carriedStart()?null:reading.speed()).direction(reading.direction())
                    .motionRole(selection.carriedStart()?"OBSERVATION":"PRODUCTION_UP").sampleCount(value==null?0L:1L)
                    .speedSampleCount(selection.carriedStart()||reading.speed()==null?0L:1L)
                    .heightRuleVersion(com.company.project.domain.bo.telemetry.RunHistoryBo.RULE).segmentCode(selection.segmentCode())
                    .computedVersion(Long.toString(frame.sequence())).build());
        }
        return List.copyOf(output);
    }
    static BigDecimal value(com.company.project.domain.bo.TelemetrySample frame, PageSystemBo.Winch winch, String source) {
        var reading = frame.winches().stream().filter(v -> winch.winchId().equals(v.winchId())).findFirst().orElse(null);
        if (reading == null) return null;
        if ("SPEED".equals(source)) return reading.speed();
        if ("SERVO".equals(source)) return reading.torqueValid()
                ? historyDisplay(frame, reading.displayTorqueKg(), reading.torqueKg()) : null;
        if ("ROPE_TOTAL".equals(source)) {
            if (winch.sensors().size()!=2) return null;
            BigDecimal sum=null;
            for (var sensor:winch.sensors()) {
                var rope=matchingRope(frame,winch,sensor);
                if (rope==null) return null;
                if (rope.confirmedInvalid()) continue;
                var force=displayRope(frame,winch,sensor);
                if (force==null) return null;
                sum=sum==null?force:sum.add(force);
            }
            return sum;
        }
        int slot = "ROPE1".equals(source) ? 1 : 2;
        var sensor = winch.sensors().stream().filter(candidate -> candidate.ropeNo() == slot).findFirst().orElse(null);
        return sensor == null ? null : displayRope(frame, winch, sensor);
    }

    private static String pointQuality(String source, BigDecimal value, String fault) {
        if ("ROPE_TOTAL".equals(source)) return value==null?"MISSING":fault==null?"GOOD":"PARTIAL";
        return fault!=null?"INVALID":value==null?"MISSING":"GOOD";
    }

    private static String invalidReason(com.company.project.domain.bo.TelemetrySample frame, PageSystemBo.Winch winch,String source) {
        if (!Set.of("ROPE1","ROPE2","ROPE_TOTAL").contains(source)) return null;
        for (var sensor:winch.sensors()) {
            if (!"ROPE_TOTAL".equals(source) && !source.equals("ROPE"+sensor.ropeNo())) continue;
            var rope=matchingRope(frame,winch,sensor);
            if (rope!=null && rope.confirmedInvalid()) return rope.invalidReason();
        }
        return null;
    }

    private static com.company.project.domain.bo.TelemetrySample.RopeSample matchingRope(com.company.project.domain.bo.TelemetrySample frame,
                                                                                        PageSystemBo.Winch winch, PageSystemBo.Sensor sensor) {
        return frame.ropes().stream().filter(r->sensor.sensorId().equals(r.sensorId()) && winch.winchId().equals(r.winchId())
                && Objects.equals(sensor.ropeId(),r.ropeId())).findFirst().orElse(null);
    }

    private static BigDecimal displayRope(com.company.project.domain.bo.TelemetrySample frame,
                                          PageSystemBo.Winch winch, PageSystemBo.Sensor sensor) {
        var rope=matchingRope(frame,winch,sensor);
        return rope==null || !rope.valid() || rope.tension()==null ? null : historyDisplay(frame,rope.displayTensionKg(),rope.tension());
    }

    private static BigDecimal historyDisplay(com.company.project.domain.bo.TelemetrySample frame,
                                             BigDecimal stored, BigDecimal actual) {
        if (stored != null) return stored;
        return frame.actualForceDisplay() ? ForceValues.actualKg(actual) : null;
    }

    /** 依据点位附带的分段身份组织曲线。 */
    static List<ChartSegment> segments(List<ChartPoint> points) {
        List<ChartSegment> segments=new ArrayList<>();List<ChartPoint> current=new ArrayList<>();String key=null;
        for(var p:points) {
            String segment=p.segmentCode()==null?"HEIGHT_PROFILE":p.segmentCode();
            if(key!=null&&!Objects.equals(key,segment)) { segments.add(new ChartSegment(key,current.get(0).motionRole(),!segments.isEmpty(),List.copyOf(current)));current.clear(); }
            key=segment;current.add(p);
        }
        if(!current.isEmpty())segments.add(new ChartSegment(key,current.get(0).motionRole(),!segments.isEmpty(),List.copyOf(current)));
        return List.copyOf(segments);
    }
    RunEntry entry(Run run) { return entry(run,false); }

    private RunEntry entry(Run run,boolean overview) {
        String text=run.result()==null?("INTERRUPTED".equals(run.state())?"中断待核对":null):switch(run.result()) {
            case "NORMAL_COMPLETED"->"正常完成";case "ABNORMAL_COMPLETED"->"异常完成";
            case "ABNORMAL_ENDED"->"异常结束";default->null;
        };
        String endReasonText=run.endReason()==null?null:switch(run.endReason()) {
            case RunHistoryBo.ASCENT_ARCHIVED -> "上行已完成，正在跟踪后续行程";
            case RunHistoryBo.ASCENT_BEFORE_GAP -> "上行已完成，后续观测中断";
            case "M204_COMPLETED" -> "现场已确认本轮完成";
            case "TRAVEL_COMPLETED"->"完成往返并回到起始端停稳";
            case "EARLY_RETURN"->"未完成完整往返，已回到起始端并停稳";
            case "MOTION_DATA_GAP"->"运动轨迹缺测，运行结果未确认";
            default->null;
        };
        if (RunHistoryBo.ASCENT_ARCHIVED.equals(run.endReason()) || RunHistoryBo.ASCENT_BEFORE_GAP.equals(run.endReason()))
            text="上行已完成";
        var total = run.displayedTotal();
        var evidence = run.roundEvidence();
        var wait = evidence == null ? null : evidence.waitEvidence();
        Long duration = run.motionDurationSeconds();
        Object applied=run.configuration().get("settingsApplied");
        BigDecimal speed=null;Long interval=null;String start=null;
        if(applied instanceof com.company.project.domain.bo.CleaningSettingsBo settings){speed=settings.groupSpeedMetersPerMinute();interval=settings.intervalSeconds();start=settings.startTime()==null?null:settings.startTime().toString();}
        else if(applied instanceof Map<?,?> settings){
            Object v=settings.get("groupSpeedMetersPerMinute");if(v!=null)speed=new BigDecimal(v.toString());
            v=settings.get("intervalSeconds");if(v!=null)interval=Long.valueOf(v.toString());
            v=settings.get("startTime");if(v!=null)start=v.toString();
        }
        return RunEntry.builder().id(RunHistoryBo.publicRunKey(run.recordCode())).runNo(run.runNo()).kind("RUN").name("自动运行").startDate(run.startedAt().atZone(ZoneId.of("Asia/Shanghai")).toLocalDate())
                .endDate(overview||run.endedAt()==null?null:run.endedAt().atZone(ZoneId.of("Asia/Shanghai")).toLocalDate()).startedAt(run.startedAt()).endedAt(overview?null:run.endedAt())
                .firstObservedAt(run.startedAt()).lastObservedAt(run.observedThrough()).state(run.state()).runResult(run.result())
                .completionKind(run.result()).runResultText(text).statusText(text).endReason(run.endReason()).endReasonText(endReasonText)
                .startMethod("AUTOMATIC").startMethodText("TOP".equals(run.configuration().get("startingEnd"))
                        && "DOWN".equals(run.configuration().get("firstDirection")) ? "旧记录从顶部下行计时" : "PLC自动运行")
                .durationSeconds(duration).durationText(duration == null ? null : duration + "秒").motionDurationSeconds(duration)
                .timingBasis(overview?null:run.reportedTimingBasis()).elapsedDurationSeconds(overview?null:run.elapsedDurationSeconds())
                .maxTension(total==null?null:total.maximum())
                .averageTension(total==null?null:total.average())
                .waitDurationSeconds(wait==null?null:wait.seconds()).waitSettlement(wait==null?null:wait.state())
                .waitEvidenceComplete(wait==null?null:wait.complete()).waitHasGap(wait==null?null:wait.hasGap())
                .waitSettledAt(overview||wait==null?null:wait.settledAt())
                .timingDisplay(HistoryTimingDisplay.from(run)).timingEvidence(overview?null:HistoryTimingDisplay.breakdown(run))
                .historicalTiming(!overview && run.configuration().get(RunHistoryBo.HISTORICAL_TIMING_KEY)
                        instanceof RunHistoryBo.HistoricalTiming value ? value : null)
                .configuredIntervalSeconds(overview?interval:null).setSpeedMPerMinute(speed).intervalMinutes(interval==null||interval%60!=0?null:Math.toIntExact(interval/60)).startTime(start)
                .topDwellSeconds(overview?null:run.topDwellSeconds()).parameterVersion(run.configuration().get("settingsAppliedVersion")==null?null:run.configuration().get("settingsAppliedVersion").toString())
                .minTension(total==null?null:total.minimum()).unit("kg").extremaScope("SYSTEM_SIMULTANEOUS_UP_WINDOW")
                .abnormalCount(run.eventCodes().size()).runCount(1).completedCount(run.endedAt()!=null&&!"ABNORMAL_ENDED".equals(run.result())?1:0)
                .normalCompletedCount("NORMAL_COMPLETED".equals(run.result())?1:0).recoveredCount("ABNORMAL_COMPLETED".equals(run.result())?1:0)
                .faultTerminatedCount("ABNORMAL_ENDED".equals(run.result())?1:0).incompleteCount(run.endedAt()==null?1:0)
                .exceptionEvents(List.of()).exceptionEventsComplete(false).eventTotal((long)run.eventCodes().size())
                .boundaryConfirmed(!"INTERRUPTED".equals(run.state())).hasDataGap(Boolean.TRUE.equals(run.configuration().get("hasDataGap"))
                        ||Set.of("PLC_DISCONNECTED","BACKEND_RESTART").contains(run.endReason()==null?"":run.endReason())).dataCoverage(List.of()).build();
    }

    private static BigDecimal exactTonnes(BigDecimal kg) { return kg == null ? null : kg.movePointLeft(3); }
    /** 单轮对比读已保存运行，周期对比按业务日范围读取统计结果。 */
    WinchTrendResponse trend(WinchTrendQuery q,Authentication auth) {
        var resolved=access.resolve(q.getSystemCode(),null,"device:read",auth);
        var winch=access.winch(resolved.system(),q.getWinchCode());var reader=reader(resolved);
        String identity=q.getSystemCode()+"/"+q.getWinchCode()+"/"+q.getComparisonView()+"/"+q.getPeriodStartDate()+"/"+q.getResolution()+"/"+q.getMaxPointsPerSeries()+"/"+q.getUnitPageSize()+"/"+q.getRecordCode()+"/"+q.isMetadataOnly()+"/"+q.getSources();
        int offset=cursor(q.getCursor(),identity);
        List<ChartUnit> units=new ArrayList<>();List<TrendSeries> series=new ArrayList<>();
        boolean complete=true,observations=false;
        if("COUNT".equals(q.getComparisonView())) {
            LocalDate day=q.getPeriodStartDate()==null?LocalDate.now(ZoneId.of("Asia/Shanghai")):q.getPeriodStartDate();
            var records=reader.runHeaders(day.atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant(),day.plusDays(1).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant(),q.getRecordCode(),offset,q.getUnitPageSize()+1);
            var requested=q.getSources()==null?Set.<String>of():new HashSet<>(Arrays.asList(q.getSources().split(",")));
            complete=records.entries().size()<=q.getUnitPageSize();
            var page=records.entries().stream().limit(q.getUnitPageSize()).toList();
            boolean raw="RAW".equals(q.getResolution());
            boolean deviceCurves=!requested.equals(Set.of("SYSTEM_ROPE_TOTAL"));
            var saved=q.isMetadataOnly() || raw || !deviceCurves ? Map.<String,List<SavedFrame>>of()
                    : overviewFrames(reader,page,1<<(winch.groupNo()-1),false);
            for(Run run:page) {
                String outcomeText=entry(run).runResultText();
                String unitName=outcomeText!=null?outcomeText:"PAUSED".equals(run.state())?"已暂停":"运行中";
                units.add(ChartUnit.builder().id(run.recordCode()).name(unitName).recordCode(run.recordCode())
                        .startAt(run.startedAt()).endAt(run.endedAt()).dataThrough(run.observedThrough()).runState(run.state()).recordState(run.state())
                        .runResult(run.result()).runResultText(outcomeText).abnormal(run.hadAbnormal()||run.hadAbnormalEnd()).includedRunCount(1L).build());
                if(q.isMetadataOnly())continue;
                if (deviceCurves || raw)
                    observations|=addSelectedRunSeries(series,reader,run,winch,q.getMaxPointsPerSeries(),raw,requested,saved);
                if(requested.isEmpty() || requested.contains("SYSTEM_ROPE_TOTAL")) {
                    var values=systemHeightPoints(reader.systemRunHeights(run,null,null));
                    if(!raw)values=withSavedStart(values,savedSystemStart(run,resolved.system().winches()),null,null);
                    addSystemHeightSeries(series,values,run.recordCode(),q.getMaxPointsPerSeries());
                }
            }
        } else {
            String type=q.getComparisonView();
            LocalDate today=LocalDate.now(ZoneId.of("Asia/Shanghai"));
            LocalDate selected=q.getPeriodStartDate()==null?today:q.getPeriodStartDate();
            LocalDate start=periodStart(selected,type),end=periodEnd(start,type);
            Instant from=start.atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant(),to=end.atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant();
            var requested=q.getSources()==null?Set.<String>of():Set.copyOf(Arrays.asList(q.getSources().split(",")));
            var current=readSavedPeriod(reader,q,type,from,winch.winchId());
            var period=current.period();
            String id=type+"/"+start;
            var selectedHeights=current.winchHeights().stream()
                    .filter(h->requested.isEmpty() || requested.contains(h.source())).toList();
            boolean includeSystem=requested.isEmpty() || requested.contains("SYSTEM_ROPE_TOTAL");
            var systemPoints=includeSystem?systemHeightPoints(current.systemHeights()):List.<ChartPoint>of();
            if (!q.isMetadataOnly()) {
                addHeightSeries(series,selectedHeights,winch,id,q.getMaxPointsPerSeries(),requested);
                if (includeSystem) addSystemHeightSeries(series,systemPoints,id,q.getMaxPointsPerSeries());
            }
            boolean hasPoints=selectedHeights.stream().anyMatch(h->h.value().count()>0)
                    || systemPoints.stream().anyMatch(point->point.value()!=null);
            String emptyReason=hasPoints?null:current.pending()?"STATISTICS_PENDING":"NO_VALID_UPWARD_DATA";
            units.add(ChartUnit.builder().id(id).name(start.toString()).periodType(type).startAt(from).endAt(to).endExclusive(true)
                    .dataThrough(current.dataThrough()).statisticsPending(current.pending())
                    .systemWorkSeconds(current.systemWorkMillis()==null?null:BigDecimal.valueOf(current.systemWorkMillis(),3))
                    .rangeLabel(dataDateRange(selectedHeights)).empty(!hasPoints).emptyReason(emptyReason)
                    .includedRunCount(period==null?null:period.started())
                    .counts(period==null?null:new PeriodCounts(period.started(),period.normalCompleted(),period.abnormalCompleted(),period.abnormalEnded(),
                            period.normalCompleted()+period.abnormalCompleted(),period.normalCompleted()+period.abnormalCompleted()+period.abnormalEnded(),
                            period.running())).build());
        }
        return WinchTrendResponse.builder().systemCode(q.getSystemCode()).winchCode(q.getWinchCode()).kind("FORCE_COMPARISON")
                .comparisonView(q.getComparisonView()).units(List.copyOf(units)).series(List.copyOf(series)).asOf(Instant.now())
                .resolution(q.getResolution()).complete(complete).nextCursor(complete?null:encode(offset+q.getUnitPageSize(),identity))
                .loadedUnits(units.size()).loadedPointCount(series.stream().mapToInt(s->s.points().size()).sum())
                .aggregation(new Aggregation(observations?"SAVED_RUNTIME_OBSERVATIONS":"COUNT".equals(q.getComparisonView())?"SAVED_HEIGHT_WINDOW_REPRESENTATIVES":"EQUAL_RUN_WEIGHT_BY_HEIGHT",
                        new BigDecimal("0.5"),"COUNT".equals(q.getComparisonView())?"PER_RUN_SELECTION_RULE":com.company.project.domain.bo.telemetry.RunHistoryBo.DISPLAY_HEIGHT_RULE,null,
                        observations?"没有上行高度代表点时，显示已确认上行的实测采样":"COUNT".equals(q.getComparisonView())?"动力设备返回运行记录已保存的代表点；系统合计仍按同轮同高度四机统计对齐":"各轮同高度先合并，动力设备总拉力采用本机两路传感器合计")).notices(List.of()).build();
    }
    private com.company.project.domain.bo.telemetry.RunHistoryBo.PeriodTrend readSavedPeriod(
            HistoryReader reader,WinchTrendQuery query,String type,Instant start,String winch) {
        String requestId=null;
        if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
                instanceof org.springframework.web.context.request.ServletRequestAttributes web) {
            requestId=web.getRequest().getHeader("X-Request-Id");
            if (requestId==null || !requestId.matches("[A-Za-z0-9._:-]{1,80}"))
                requestId=java.util.UUID.randomUUID().toString();
            if (web.getResponse()!=null) web.getResponse().setHeader("X-Request-Id",requestId);
        }
        try {
            return reader.periodTrend(type,start,winch);
        } catch (RuntimeException failure) {
            java.sql.SQLException driver=null;
            Throwable cause=failure;
            for (int depth=0;cause!=null && depth<12;depth++,cause=cause.getCause())
                if (cause instanceof java.sql.SQLException sql) driver=sql;
            org.slf4j.LoggerFactory.getLogger(HistoryPageQueries.class).error(
                    "Trend query failed requestId={} system={} winch={} businessDay={} period={} step=readCommittedSummary sqlState={} jdbcCode={} type={}",
                    requestId,query.getSystemCode(),query.getWinchCode(),start.atZone(ZoneId.of("Asia/Shanghai")).toLocalDate(),
                    type,driver==null?null:driver.getSQLState(),driver==null?null:driver.getErrorCode(),failure.getClass().getSimpleName());
            throw failure;
        }
    }

    /** 单轮曲线优先读取代表点，RAW 且没有代表点时回退到实际观测。 */
    private boolean addSelectedRunSeries(List<TrendSeries> output,HistoryReader reader,Run run,PageSystemBo.Winch winch,int budget,
                                         boolean raw,Set<String> requested,Map<String,List<SavedFrame>> saved) {
        String record=run.recordCode();
        var sources=List.of("ROPE1","ROPE2","SERVO","ROPE_TOTAL","SPEED").stream().filter(s->requested.isEmpty()||requested.contains(s)).toList();
        var frames=heightFrames(reader,record,1<<(winch.groupNo()-1),false,saved);
        boolean observations=false;
        if(raw&&frames.stream().noneMatch(f->{
            var selection=f.selections().get(winch.groupNo());
            return selection!=null&&selection.heightNode()&&selection.targetHeight()!=null;
        })) {
            frames=reader.upwardFrames(record,0,budget+1,1<<(winch.groupNo()-1));
            observations=!frames.isEmpty();
        }
        for(String source:sources) {
            var values=points(frames,winch,source,null,null,observations);
            if(!raw)values=withSavedStart(heightGrid(values,null,bound(run,"heightMax")),savedStart(run,winch,source),null,null);
            addTrendSeries(output,winch,record,source,values,budget,null);
        }
        return observations;
    }
    /** 概览保留真实首尾和每个时间段的极值；不重排高度、不生成插值点。 */
    static List<ChartPoint> overviewPoints(List<ChartPoint> points,int budget) {
        if(points.size()<=budget)return List.copyOf(points);
        if(budget==1)return List.of(points.get(0));
        SortedSet<Integer> keep=new TreeSet<>();keep.add(0);keep.add(points.size()-1);
        int buckets=Math.max(1,(budget-2)/2);
        for(int bucket=0;bucket<buckets&&keep.size()<budget;bucket++) {
            int from=1+(points.size()-2)*bucket/buckets,to=1+(points.size()-2)*(bucket+1)/buckets;
            int min=from,max=from;
            for(int i=from;i<to;i++) {
                var value=points.get(i).value();if(value==null)continue;
                if(points.get(min).value()==null||value.compareTo(points.get(min).value())<0)min=i;
                if(points.get(max).value()==null||value.compareTo(points.get(max).value())>0)max=i;
            }
            if(keep.size()<budget)keep.add(min);if(keep.size()<budget)keep.add(max);
        }
        return keep.stream().map(points::get).toList();
    }
    private void addHeightSeries(List<TrendSeries> output,List<Height> heights,PageSystemBo.Winch winch,String unit,int budget,Set<String> requested) {
        for(String source:List.of("ROPE1","ROPE2","SERVO","ROPE_TOTAL","SPEED")) {
            if (!requested.isEmpty() && !requested.contains(source)) continue;
            var matching=heights.stream().filter(h->source.equals(h.source())).toList();
            var values=matching.stream().map(HistoryPageQueries::heightPoint).toList();
            addTrendSeries(output,winch,unit,source,values,budget,dataDateRange(matching));
        }
    }
    private void addTrendSeries(List<TrendSeries> output,PageSystemBo.Winch winch,String unit,String source,List<ChartPoint> values,int budget,String rangeLabel) {
        var sensor=winch.sensors().stream().filter(s->s.ropeNo()!=null&&s.ropeNo()==("ROPE1".equals(source)?1:2)
                &&Set.of("ROPE1","ROPE2").contains(source)).findFirst().orElse(null);
        if(values.size()>budget)throw new PageApiException(400,"POINT_BUDGET_TOO_SMALL","所选高度节点超过点数预算，请增大maxPointsPerSeries");
        output.add(TrendSeries.builder().id(unit+"/"+winch.winchCode()+"/"+source).unitId(unit).winchCode(winch.winchCode())
                .sourceRole(source).sourceCode(winch.winchCode()+"/"+source).sourceSensorCode(sensor==null?null:sensor.sensorCode()).sourceSensorName(sensor==null?null:sensor.sensorName())
                .name(name(source)).metric(source.equals("SPEED")?"SPEED":"TENSION")
                .unit(source.equals("SPEED")?"m/min":"kg").empty(values.isEmpty()).rangeLabel(rangeLabel).points(values).segments(segments(values)).build());
    }
    private static List<ChartPoint> systemHeightPoints(List<Height> heights) {
        return heights.stream().filter(h->"ROPE_TOTAL".equals(h.source())).map(HistoryPageQueries::heightPoint).toList();
    }
    private void addSystemHeightSeries(List<TrendSeries> output,List<ChartPoint> values,String unit,int budget) {
        if(values.size()>budget)throw new PageApiException(400,"POINT_BUDGET_TOO_SMALL","系统高度节点超过点数预算");
        output.add(TrendSeries.builder().id(unit+"/SYSTEM/ROPE_TOTAL").unitId(unit).sourceRole("SYSTEM_ROPE_TOTAL").name("八传感器高度对齐总拉力")
                .metric("TENSION").unit("kg").empty(values.isEmpty()).points(values).segments(segments(values)).build());
    }
    static String dataDateRange(List<Height> heights) {
        var times=heights.stream().map(Height::value)
                // 旧统计的首末时间可能沿用了极值时间，两个方向都纳入日期边界。
                .flatMap(m->java.util.stream.Stream.of(m.firstAt(),m.lastAt(),m.minimumAt(),m.maximumAt()))
                .filter(Objects::nonNull).mapToLong(Instant::getEpochSecond).summaryStatistics();
        if(times.getCount()==0)return null;
        var zone=ZoneId.of("Asia/Shanghai");
        var first=Instant.ofEpochSecond(times.getMin()).atZone(zone).toLocalDate();
        var last=Instant.ofEpochSecond(times.getMax()).atZone(zone).toLocalDate();
        return first.equals(last)?first.toString():first+" 至 "+last;
    }
    static ChartPoint heightPoint(Height h) {
        var average=h.value().average();
        var minimum=h.value().minimum();
        var maximum=h.value().maximum();
        if ("SERVO".equals(h.source()) && minimum!=null && minimum.signum()<0) {
            // 旧混合符号统计的最小幅值无法从正负极值还原。
            if (average!=null) average=average.abs();
            maximum=maximum==null?minimum.abs():maximum.max(minimum.abs());
            minimum=null;
        }
        return ChartPoint.builder().height(h.targetHeight()).value(average)
                .minimum(minimum).maximum(maximum)
                .speed(h.speed()==null?null:h.speed().average()).sampleCount(h.value().count()).contributingRuns(h.contributingRuns())
                .heightRuleVersion(com.company.project.domain.bo.telemetry.RunHistoryBo.RULE).build();
    }
    static LocalDate periodStart(LocalDate d,String type) {
        return switch(type){case "DAY"->d;case "MONTH"->d.withDayOfMonth(1);case "QUARTER"->LocalDate.of(d.getYear(),((d.getMonthValue()-1)/3)*3+1,1);
            case "HALF_YEAR"->LocalDate.of(d.getYear(),d.getMonthValue()<=6?1:7,1);case "YEAR"->LocalDate.of(d.getYear(),1,1);default->throw new PageApiException(400,"INVALID_PERIOD","周期无效");};
    }
    static LocalDate periodEnd(LocalDate d,String type) {
        return switch(type){case "DAY"->d.plusDays(1);case "MONTH"->d.plusMonths(1);case "QUARTER"->d.plusMonths(3);case "HALF_YEAR"->d.plusMonths(6);case "YEAR"->d.plusYears(1);default->throw new PageApiException(400,"INVALID_PERIOD","周期无效");};
    }
    /** 将已保存的内部绞机与传感器测量映射成页面公开编号。 */
    static List<WinchReadings> readings(PageSystemBo system,com.company.project.domain.bo.TelemetrySample sample,String winchCode) {
        List<WinchReadings> output=new ArrayList<>();
        for(var w:system.winches()) {
            if(winchCode!=null&&!winchCode.equals(w.winchCode()))continue;
            var reading=sample.winches().stream().filter(v->v.winchId().equals(w.winchId())).findFirst().orElse(null);
            if(reading==null)continue;
            List<SourceReading> sources=new ArrayList<>();
            for(String source:List.of("ROPE1","ROPE2","SERVO","ROPE_TOTAL")) {
                int rope="ROPE1".equals(source)?1:"ROPE2".equals(source)?2:0;
                String code=w.sensors().stream().filter(s->s.ropeNo()==rope).map(PageSystemBo.Sensor::sensorCode).findFirst().orElse(null);
                var value=value(sample,w,source);
                var reason=invalidReason(sample,w,source);
                var quality=pointQuality(source,value,reason);
                sources.add(new SourceReading(source,code,"INVALID".equals(quality)?BigDecimal.ZERO:value,"kg",quality,reason));
            }
            output.add(new WinchReadings(w.winchCode(),reading.heightMeters(),ForceReadingPrecision.nonnegativeSpeed(reading.speed()),
                    reading.direction(),List.copyOf(sources)));
        }
        return List.copyOf(output);
    }
    /** 整理事件范围、报码和来源，供历史与告警页共用。 */
    static EventSummary eventSummary(PageSystemBo system,Event event) {
        var winch=system.winches().stream().filter(w->w.groupNo()==event.winchSlot()).findFirst().orElse(null);
        var rule=event.ruleSnapshot();
        var driverDetails = AlarmEventPresentation.driverDetails(event);
        return EventSummary.builder().eventCode(event.eventCode()).alarmCode(event.alarm()?event.eventCode():null).isAlarm(event.alarm())
                .recordCode(event.alarm()?event.runCode():event.recordCode()).runCode(event.runCode())
                .objectType(rule!=null?rule.objectType():winch==null?"SYSTEM":"WINCH")
                .objectCode(rule!=null?rule.objectCode():winch==null?system.systemCode():winch.winchCode())
                .objectName(rule!=null?rule.objectName():"CONNECTION".equals(event.sourceKind())||event.plcBehavior()
                        ?"现场控制系统":winch==null?system.systemName():winch.winchName())
                .occurredAt(event.firstObservedAt()).firstObservedAt(event.firstObservedAt())
                .timeBasis("FIRST_OBSERVED").outcome(event.endedAt()==null?"ACTIVE":"ENDED")
                .direction(event.direction()).reason(event.content()).hasSnapshots(!event.plcBehavior() && event.trigger()!=null)
                .faultCode(event.faultCode()).faultDetails(driverDetails.isEmpty()?null:driverDetails)
                .driverDetails(AlarmEventPresentation.driverCodes(event,driverDetails))
                .message(rule!=null?null:"CONNECTION".equals(event.sourceKind())?"与现场控制系统连接断开，请检查现场网络连接。"
                        :event.faultCode()==null?null:com.company.project.domain.bo.plc.PlcFaultDefinition.of(event.faultCode()).message())
                .endedAt(event.endedAt()).updatedAt(event.updatedAt()).revision(event.revision()).build();
    }
    static BigDecimal bound(Run run,String name){Object value=run.configuration().get(name);return value==null?null:new BigDecimal(value.toString());}
    static String name(String source){return switch(source){case "ROPE1"->"传感器1拉力";case "ROPE2"->"传感器2拉力";case "ROPE_TOTAL"->"传感器总拉力";case "SERVO"->"电机等效拉力";case "SPEED"->"运行速度";default->source;};}
    static PageApiException missing(String code){return new PageApiException(404,code,"该系统中不存在此记录");}
    /** 游标包含偏移及筛选条件指纹，变更查询条件后必须重新开始分页。 */
    static int cursor(String cursor,String identity) {
        if(cursor==null||cursor.isBlank())return 0;
        try {
            String[] values=new String(Base64.getUrlDecoder().decode(cursor),StandardCharsets.UTF_8).split(":");
            int offset=Integer.parseInt(values[1]);
            if(values.length!=2||!values[0].equals(fingerprint(identity))||offset<0||offset>10000000)throw new IllegalArgumentException();
            return offset;
        }catch(Exception invalid){throw new PageApiException(400,"INVALID_CURSOR","游标无效或查询条件已经改变");}
    }
    static String encode(int offset,String identity) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString((fingerprint(identity)+":"+offset).getBytes(StandardCharsets.UTF_8));
    }
    static String fingerprint(String value) {
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}
        catch(Exception failure){throw new IllegalStateException(failure);}
    }
}
