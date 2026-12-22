package com.company.project.domain.bo.telemetry;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Period;
import java.time.*;
import java.util.*;

/** 已经绑定系统权限的只读历史视图，不暴露DAO或任意SQL。 */
public interface HistoryReader {
    /** 已登记的最近维护日期；没有登记时不生成默认维护记录。 */
    default Optional<Instant> lastMaintenanceAt(String winchId) { return Optional.empty(); }
    /** 读取整机已存累计及当日完成数；winchId 仅为调用兼容。 */
    default com.company.project.domain.bo.DeviceRuntimeSummaryBo runtimeSummary(String winchId,Instant todayStart,Instant tomorrowStart) { return null; }
    /**
     * 按时间范围和运行结果分页查询系统运行主记录。
     *
     * @param from 查询或统计的起始时间
     * @param to 查询或统计的结束时间
     * @param result PLC写入结果或运行结果筛选条件
     * @param offset 从0开始的分页偏移量
     * @param limit 本次最多读取的记录条数
     * @return 符合条件的数据分页及总条数
     */
    Page<Run> runs(Instant from,Instant to,String result,int offset,int limit);
    default Page<Run> historyRuns(Instant from,Instant to,String result,String stateRange,boolean observed,int offset,int limit) {
        return "ENDED".equals(stateRange)?runs(from,to,result,offset,limit):new Page<>(List.of(),0);
    }
    default List<LocalDate> historyDates(String stateRange,String result,boolean observed,int offset,int limit) {
        return "ENDED".equals(stateRange)?dates(offset,limit):List.of();
    }
    /** 曲线导航只需要运行概要，无需从采样补算总拉力。 */
    default Page<Run> runHeaders(Instant from,Instant to,String recordCode,int offset,int limit) {
        if(recordCode==null)return runs(from,to,null,offset,limit);
        var matching=run(recordCode).filter(r->!r.startedAt().isBefore(from)&&r.startedAt().isBefore(to));
        return new Page<>(offset==0?matching.stream().limit(limit).toList():List.of(),matching.isPresent()?1:0);
    }
    /**
     * 按运行编号查询单轮主记录。
     *
     * @param recordCode 运行记录编号；可选筛选时为空表示不限定
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<Run> run(String recordCode);
    default Optional<Run> comparisonRun(String code) { return run(code); }
    default List<ComparisonPoint> comparisonPoints(String code,int mask) { return List.of(); }
    /** 来源位依次为钢绳 1、钢绳 2 和伺服。旧实现仍由调用方按通道筛选。 */
    default List<ComparisonPoint> comparisonPoints(String code,int winchMask,int sourceMask) {
        return comparisonPoints(code,winchMask);
    }
    /**
     * 分页读取一轮运行已保存的采样批次。
     *
     * @param recordCode 运行记录编号；可选筛选时为空表示不限定
     * @param offset 从0开始的分页偏移量
     * @param limit 本次最多读取的记录条数
     * @return 符合条件的数据集合
     */
    List<SavedFrame> frames(String recordCode,int offset,int limit);
    List<SavedFrame> upwardFrames(String recordCode,int offset,int limit,int winchMask);
    /** 已保存的历史代表帧，不读取普通运行观测帧。 */
    default List<SavedFrame> selectedFrames(String recordCode,int offset,int limit) { return List.of(); }
    /** 查询选点时，mask 的低四位分别代表四台动力设备。 */
    default List<SavedFrame> selectedFrames(String recordCode,int offset,int limit,int mask) {
        return selectedFrames(recordCode,offset,limit);
    }
    /** 当前页已登记代表点的概览批次。未返回的轮次沿用兼容读取。 */
    default Map<String,List<SavedFrame>> overviewFrames(List<String> recordKeys,int mask,boolean displayOnly) {
        return Map.of();
    }
    default List<SavedFrame> storedForceFrames(String recordCode, int offset, int limit, int mask, boolean upward) {
        return upward ? upwardFrames(recordCode,offset,limit,mask) : selectedFrames(recordCode,offset,limit,mask);
    }
    /**
     * 按运行编号和采样键定位同一保存批次。
     *
     * @param recordCode 运行记录编号；可选筛选时为空表示不限定
     * @param sampleKey 定位保存批次的采样键
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<SavedFrame> frame(String recordCode,String sampleKey);
    Optional<SavedFrame> upwardFrame(String recordCode,String sampleKey);
    /**
     * 分页读取存在历史记录的业务日期。
     *
     * @param offset 从0开始的分页偏移量
     * @param limit 本次最多读取的记录条数
     * @return 符合条件的数据集合
     */
    List<LocalDate> dates(int offset,int limit);
    /**
     * 按时间、告警类别、动力设备及运行关联分页查询异常事件。
     *
     * @param from 查询或统计的起始时间
     * @param to 查询或统计的结束时间
     * @param alarm true只查告警，false只查非告警事件，null不限制
     * @param winchSlot 动力设备槽位1～4；可选筛选时为空表示不限定
     * @param recordCode 运行记录编号；可选筛选时为空表示不限定
     * @param offset 从0开始的分页偏移量
     * @param limit 本次最多读取的记录条数
     * @return 符合条件的数据分页及总条数
     */
    Page<Event> events(Instant from,Instant to,Boolean alarm,Integer winchSlot,String recordCode,int offset,int limit);
    /**
     * 按时间、告警类别、动力设备及运行关联分页查询异常事件。
     * <p>带方向参数的默认实现转发基础查询，方向筛选由实际实现提供。</p>
     *
     * @param from 查询或统计的起始时间
     * @param to 查询或统计的结束时间
     * @param alarm true只查告警，false只查非告警事件，null不限制
     * @param winchSlot 动力设备槽位1～4；可选筛选时为空表示不限定
     * @param recordCode 运行记录编号；可选筛选时为空表示不限定
     * @param direction 需要筛选的运行方向
     * @param offset 从0开始的分页偏移量
     * @param limit 本次最多读取的记录条数
     * @return 符合条件的数据分页及总条数
     */
    default Page<Event> events(Instant from,Instant to,Boolean alarm,Integer winchSlot,String recordCode,String direction,int offset,int limit) {
        return events(from,to,alarm,winchSlot,recordCode,offset,limit);
    }
    /**
     * 按告警等级在分页前筛选事件，保证列表及总条数使用相同条件。
     * @param from 起始时间（包含）
     * @param to 结束时间（不包含）
     * @param alarm true只查告警，false只查非告警，null不限制
     * @param winchSlot 动力设备槽位，null不限制
     * @param recordCode 关联运行编号，null不限制
     * @param direction 运行方向，null不限制
     * @param levels 告警等级集合；null不限制，空集合不返回记录
     * @param offset 从0开始的分页偏移量
     * @param limit 最多返回条数
     * @return 符合条件的事件及总条数
     */
    Page<Event> events(Instant from,Instant to,Boolean alarm,Integer winchSlot,String recordCode,String direction,Set<String> levels,int offset,int limit);
    /** 告警页面在分页前按业务日期合并同一现场的连接告警。 */
    Page<Event> alarmHistory(Instant from,Instant to,Integer winchSlot,Set<String> levels,int offset,int limit);
    default Page<Event> alarmHistoryBefore(Instant from,Instant to,Integer winchSlot,Set<String> levels,
                                           String beforeEventCode,int limit) {
        throw new UnsupportedOperationException("告警续页未接入");
    }
    /**
     * 按事件编号读取完整告警或异常事实。
     *
     * @param eventCode 告警或异常事件编号
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<Event> event(String eventCode);
    /**
     * 按周期类型、时间范围和统计对象读取周期摘要。
     *
     * @param type 周期类型或导出类型
     * @param from 查询或统计的起始时间
     * @param to 查询或统计的结束时间
     * @param scopeId 统计对象标识，用于区分系统、设备和测量来源
     * @return 符合条件的数据集合
     */
    List<Period> periods(String type,Instant from,Instant to,String scopeId);
    /**
     * 读取指定周期及对象按统一高度节点汇总的曲线。
     *
     * @param type 周期类型或导出类型
     * @param start 自然周期起始时间
     * @param scopeId 统计对象标识，用于区分系统、设备和测量来源
     * @return 符合条件的数据集合
     */
    List<Height> heights(String type,Instant start,String scopeId);
    /** 同一已提交版本的周期曲线与统计状态。 */
    PeriodTrend periodTrend(String type,Instant start,String winch);
    default Map<AverageWindow,SavedAverage> displayAverages(String winch, List<AverageWindow> windows,
                                                           Set<String> sources) {
        throw new UnsupportedOperationException("周期展示平均查询尚未启用");
    }
    /**
     * 读取单轮运行按对象和高度节点整理的曲线。
     *
     * @param recordCode 运行记录编号；可选筛选时为空表示不限定
     * @param scopeId 统计对象标识，用于区分系统、设备和测量来源
     * @return 符合条件的数据集合
     */
    List<Height> runHeights(String recordCode,String scopeId);
    /**
     * 读取单轮运行按对象和高度节点整理的曲线。
     * <p>带时间参数的默认实现转发基础查询，时间筛选由实际实现提供。</p>
     *
     * @param recordCode 运行记录编号；可选筛选时为空表示不限定
     * @param scopeId 统计对象标识，用于区分系统、设备和测量来源
     * @param from 查询或统计的起始时间
     * @param to 查询或统计的结束时间
     * @return 符合条件的数据集合
     */
    default List<Height> runHeights(String recordCode,String scopeId,Instant from,Instant to) {return runHeights(recordCode,scopeId);}
    /** 读取已定位轮次的系统合计，多轮对比可直接复用本页的运行主记录。 */
    default List<Height> systemRunHeights(Run run,Instant from,Instant to) {
        return runHeights(run.recordCode(),null,from,to);
    }
    /**
     * 读取尚未结束的告警和异常事件，供状态恢复或当前提醒使用。
     *
     * @return 符合条件的数据集合
     */
    List<Event> activeEvents();
    default AlarmSnapshot alarmSnapshot() { return new AlarmSnapshot(activeEvents(),0); }
    default AlarmChanges alarmChanges(long after,Long upperBound,int limit) {
        return new AlarmChanges(List.of(),0);
    }
    /**
     * 按告警结束时间查询近期已解除的普通和严重告警。
     *
     * @param from 查询或统计的起始时间
     * @param to 查询或统计的结束时间
     * @param winchSlot 动力设备槽位1～4；可选筛选时为空表示不限定
     * @param limit 本次最多读取的记录条数
     * @return 符合条件的数据分页及总条数
     */
    Page<Event> recentEndedAlarms(Instant from,Instant to,Integer winchSlot,int limit);
    /**
     * 按对象、测量来源和时间分组读取归档测量摘要。
     *
     * @param scopeId 统计对象标识，用于区分系统、设备和测量来源
     * @param source 归档测量来源或指标标识
     * @param from 查询或统计的起始时间
     * @param to 查询或统计的结束时间
     * @param grouping 时间分组方式
     * @return 对应的查询结果、保存结果或操作状态
     */
    ArchiveMetricBo archive(String scopeId,String source,Instant from,Instant to,String grouping);
}
