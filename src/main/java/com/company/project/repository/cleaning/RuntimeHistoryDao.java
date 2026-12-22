package com.company.project.repository.cleaning;

import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.CleaningCommand;
import com.company.project.domain.bo.CleaningCommandStatusBo;
import com.company.project.domain.bo.CleaningSettingsBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

/** 正式运行、统计和操作持久化端口；不向数据层传HTTP对象。 */
public interface RuntimeHistoryDao {
    /** 后台工作线程只在初始化时取得通知对象，空闲检查无需数据库连接。 */
    default HistoryChanges historyChanges() { return new HistoryChanges(); }
    /** 已刷盘的逐米结算任务，自动轮在同一事务内暂存并确认。 */
    default void commitDetailWrite(Write write) { save(write); }
    default void refreshSystemWorkPeriods() {}
    default boolean systemWorkPeriodsReady(String source,String type,Instant from,Instant to){return true;}
    default Optional<Instant> lastMaintenanceAt(String deviceId,String winchId) { return Optional.empty(); }
    default com.company.project.domain.bo.DeviceRuntimeSummaryBo runtimeSummary(String deviceId,String winchId,Instant todayStart,Instant tomorrowStart) { return null; }
    default void saveSystemWork(com.company.project.domain.bo.plc.SystemWorkObservation observation) { }
    default void saveSystemWork(com.company.project.domain.bo.plc.SystemWorkObservation observation, boolean latchedLegacy) {
        saveSystemWork(observation);
    }
    default long workTimingCutoverMs(String source) { return Long.MAX_VALUE; }
    default void settleManualWork(com.company.project.domain.bo.plc.WorkTiming.Manual work) {
        throw new UnsupportedOperationException("手动工作段结算尚未配置");
    }
    /**
     * 同步现场当前模式参数；存在待下发任务时保留平台期望值，仅更新现场实际值。
     * @param deviceId PLC设备编号
     * @param value 已完成单位换算的现场参数
     * @param observedAt 本批观测时间
     * @return 现场参数或其保存版本是否变化
     */
    boolean observeSettings(String deviceId,CleaningSettingsBo value,Instant observedAt);
    default boolean observeSettings(String deviceId,CleaningSettingsBo value,Instant at,
            com.company.project.domain.bo.plc.PlcParameterMapping.Feedback feedback) {
        return observeSettings(deviceId,value,at);
    }
    record PeriodWork(String systemId,String periodType,Instant start,Instant end,long version,Instant dataThrough,
                      boolean rebuildActualHeight) {
        public PeriodWork(String systemId,String periodType,Instant start,Instant end,long version,Instant dataThrough) {
            this(systemId,periodType,start,end,version,dataThrough,false);
        }
        public PeriodWork(String systemId,String periodType,Instant start,Instant end,long version) {
            this(systemId,periodType,start,end,version,null);
        }
        public PeriodWork withDataThrough(Instant through) {
            return new PeriodWork(systemId,periodType,start,end,version,through,rebuildActualHeight);
        }
    }
    /**
     * 按采集检查点事务保存运行、采样、事件和操作状态，避免重放重复累计。
     *
     * @param write 含运行、采样、事件或审计信息的待写批次
     */
    void save(Write write);
    default void saveIndependentMeasurement(Write write) { save(write); }
    default void stageFinishedRun(Write write) { save(write); }
    default void confirmFinishedRun(Write write) {}
    default void cleanupUnconfirmedRuns() {}
    /**
     * 准备持久化访问所需的数据库时区等连接约定。
     */
    void prepare();
    /**
     * 读取数据库中的公开编号与内部编号映射，供页面身份注册表刷新。
     * <p>默认实现返回空列表；正式实现返回数据库中的权威公开编号。</p>
     *
     * @return 数据库中的页面系统映射
     */
    default List<com.company.project.domain.bo.page.PageSystemBo> readConfiguredTopology() { return List.of(); }
    /**
     * 按重启规则结算后台中断遗留的运行及未确认操作。
     *
     * @param recoveredAt 本次启动恢复的观测时间
     */
    void recoverInterruptedRuns(Instant recoveredAt);
    /**
     * 读取启动恢复使用的设备最后持久状态。
     *
     * @param deviceId 通信设备内部编号
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<TelemetrySample> lastState(String deviceId);
    /** 仅在恢复首页缓存时调用。键是该来源所属系统内的动力设备运行标识。 */
    default Map<String,com.company.project.domain.bo.LastMeasuredHeight> lastMeasuredHeights(String source) {
        return Map.of();
    }
    /**
     * 读取尚未结束的告警和异常事件，供状态恢复或当前提醒使用。
     *
     * @param deviceId 通信设备内部编号
     * @return 符合条件的数据集合
     */
    List<Event> activeEvents(String deviceId);
    default List<Event> visibleActiveEvents(String deviceId) { return activeEvents(deviceId); }
    default AlarmSnapshot alarmSnapshot(String deviceId) { return new AlarmSnapshot(visibleActiveEvents(deviceId),0); }
    default AlarmChanges alarmChanges(String deviceId,long after,Long upperBound,int limit) {
        return new AlarmChanges(List.of(),0);
    }
    /**
     * 按告警结束时间查询近期已解除的普通和严重告警。
     *
     * @param deviceId 通信设备内部编号
     * @param from 查询或统计的起始时间
     * @param to 查询或统计的结束时间
     * @param winchSlot 动力设备槽位1～4；可选筛选时为空表示不限定
     * @param limit 本次最多读取的记录条数
     * @return 符合条件的数据分页及总条数
     */
    Page<Event> recentEndedAlarms(String deviceId,Instant from,Instant to,Integer winchSlot,int limit);
    /** 告警页面在分页前按业务日期合并同一现场的连接告警。 */
    Page<Event> alarmHistory(String deviceId,Instant from,Instant to,Integer winchSlot,Set<String> levels,int offset,int limit);
    default Page<Event> alarmHistoryBefore(String deviceId,Instant from,Instant to,Integer winchSlot,
                                           Set<String> levels,String beforeEventCode,int limit) {
        throw new UnsupportedOperationException("告警续页未接入");
    }
    /**
     * 按时间范围和运行结果分页查询系统运行主记录。
     *
     * @param deviceId 通信设备内部编号
     * @param from 查询或统计的起始时间
     * @param to 查询或统计的结束时间
     * @param result PLC写入结果或运行结果筛选条件
     * @param offset 从0开始的分页偏移量
     * @param limit 本次最多读取的记录条数
     * @return 符合条件的数据分页及总条数
     */
    Page<Run> runs(String deviceId, Instant from, Instant to, String result, int offset, int limit);
    /** 查询已取得最终结果的运行记录，分页与总数使用相同条件。 */
    Page<Run> endedRuns(String deviceId, Instant from, Instant to, String result, int offset, int limit);
    default Page<Run> historyRuns(String device,Instant from,Instant to,String result,String stateRange,boolean observed,int offset,int limit) {
        return "ENDED".equals(stateRange)?endedRuns(device,from,to,result,offset,limit):new Page<>(List.of(),0);
    }
    default List<LocalDate> historyDates(String device,String stateRange,String result,boolean observed,int offset,int limit) {
        return "ENDED".equals(stateRange)?dates(device,offset,limit):List.of();
    }
    Page<Run> runHeaders(String deviceId,Instant from,Instant to,String recordCode,int offset,int limit);
    /**
     * 按运行编号查询单轮主记录。
     *
     * @param deviceId 通信设备内部编号
     * @param recordCode 运行记录编号；可选筛选时为空表示不限定
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<Run> run(String deviceId, String recordCode);
    Optional<Run> comparisonRun(String deviceId,String recordCode);
    List<ComparisonPoint> comparisonPoints(String deviceId,String recordCode,int mask);
    List<ComparisonPoint> comparisonPoints(String deviceId,String recordCode,int winchMask,int sourceMask);
    /**
     * 分页读取一轮运行已保存的采样批次。
     *
     * @param deviceId 通信设备内部编号
     * @param recordCode 运行记录编号；可选筛选时为空表示不限定
     * @param offset 从0开始的分页偏移量
     * @param limit 本次最多读取的记录条数
     * @return 符合条件的数据集合
     */
    List<SavedFrame> frames(String deviceId, String recordCode, int offset, int limit);
    /** 页面只读取工程值和选点信息；原始寄存器仍完整保留在存储中。 */
    default List<SavedFrame> chartFrames(String deviceId,String recordCode,int offset,int limit) {
        return frames(deviceId,recordCode,offset,limit);
    }
    List<SavedFrame> upwardChartFrames(String deviceId,String recordCode,int offset,int limit,int winchMask);
    Optional<SavedFrame> upwardFrame(String deviceId,String recordCode,String sampleKey);
    default List<SavedFrame> selectedFrames(String deviceId,String recordCode,int offset,int limit) {
        return frames(deviceId,recordCode,offset,limit);
    }
    default List<SavedFrame> selectedFrames(String deviceId,String recordCode,int offset,int limit,int mask) {
        return selectedFrames(deviceId,recordCode,offset,limit);
    }
    default Map<String,List<SavedFrame>> overviewFrames(String deviceId,List<String> recordKeys,int mask,boolean displayOnly) {
        return Map.of();
    }
    default List<SavedFrame> storedForceFrames(String deviceId, String recordCode, int offset, int limit, int mask, boolean upward) {
        return upward ? upwardChartFrames(deviceId,recordCode,offset,limit,mask) : selectedFrames(deviceId,recordCode,offset,limit,mask);
    }
    /**
     * 按采样时间和运行结果分页读取已保存批次。
     *
     * @param deviceId 通信设备内部编号
     * @param from 查询或统计的起始时间
     * @param to 查询或统计的结束时间
     * @param result PLC写入结果或运行结果筛选条件
     * @param offset 从0开始的分页偏移量
     * @param limit 本次最多读取的记录条数
     * @return 符合条件的数据集合
     */
    List<SavedFrame> framesByTime(String deviceId,Instant from,Instant to,String result,int offset,int limit);
    /**
     * 按运行编号和采样键定位同一保存批次。
     *
     * @param deviceId 通信设备内部编号
     * @param recordCode 运行记录编号；可选筛选时为空表示不限定
     * @param sampleKey 定位保存批次的采样键
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<SavedFrame> frame(String deviceId, String recordCode, String sampleKey);
    /**
     * 分页读取存在历史记录的业务日期。
     *
     * @param deviceId 通信设备内部编号
     * @param offset 从0开始的分页偏移量
     * @param limit 本次最多读取的记录条数
     * @return 符合条件的数据集合
     */
    List<java.time.LocalDate> dates(String deviceId, int offset, int limit);
    /**
     * 按时间、告警类别、动力设备及运行关联分页查询异常事件。
     *
     * @param deviceId 通信设备内部编号
     * @param from 查询或统计的起始时间
     * @param to 查询或统计的结束时间
     * @param alarm true只查告警，false只查非告警事件，null不限制
     * @param winchSlot 动力设备槽位1～4；可选筛选时为空表示不限定
     * @param recordCode 运行记录编号；可选筛选时为空表示不限定
     * @param offset 从0开始的分页偏移量
     * @param limit 本次最多读取的记录条数
     * @return 符合条件的数据分页及总条数
     */
    Page<Event> events(String deviceId, Instant from, Instant to, Boolean alarm, Integer winchSlot,
                       String recordCode, int offset, int limit);
    /**
     * 按时间、告警类别、动力设备及运行关联分页查询异常事件。
     *
     * @param deviceId 通信设备内部编号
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
    Page<Event> events(String deviceId, Instant from, Instant to, Boolean alarm, Integer winchSlot,
                       String recordCode, String direction, int offset, int limit);
    /**
     * 在数据库分页前按等级筛选告警，列表和总条数使用同一条件。
     * @param deviceId 通信设备内部编号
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
    Page<Event> events(String deviceId,Instant from,Instant to,Boolean alarm,Integer winchSlot,
                       String recordCode,String direction,Set<String> levels,int offset,int limit);
    /**
     * 按事件编号读取完整告警或异常事实。
     *
     * @param deviceId 通信设备内部编号
     * @param eventCode 告警或异常事件编号
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<Event> event(String deviceId, String eventCode);
    /**
     * 读取需要重新构建的周期统计工作项。
     *
     * @param limit 本次最多读取的记录条数
     * @return 符合条件的数据集合
     */
    List<PeriodWork> pendingPeriods(int limit);
    List<PeriodWork> pendingPeriods(int limit,Instant closedDayCutoff);
    List<PeriodWork> pendingDays(int limit,Instant closedDayCutoff);
    default void reopenClosedDays(Instant cutoff) {}
    default void repairDisplayPeriods() {}
    PeriodTrend periodTrend(String source,String type,Instant start,String winch);
    default Map<AverageWindow,SavedAverage> displayAverages(String source, String winch, List<AverageWindow> windows,
                                                           Set<String> sources) {
        throw new UnsupportedOperationException("周期展示平均查询尚未启用");
    }
    /**
     * 按运行开始时间读取周期归属所需的运行记录。
     *
     * @param systemId 系统内部编号
     * @param from 查询或统计的起始时间
     * @param to 查询或统计的结束时间
     * @return 符合条件的数据集合
     */
    List<Run> periodRuns(String systemId, Instant from, Instant to);
    /**
     * 读取时间范围内存在实际观测数据的运行记录。
     *
     * @param systemId 系统内部编号
     * @param from 查询或统计的起始时间
     * @param to 查询或统计的结束时间
     * @return 符合条件的数据集合
     */
    List<Run> measuredRuns(String systemId, Instant from, Instant to);
    /**
     * 读取系统内部动力设备编号到1～4号槽位的映射。
     *
     * @param systemId 系统内部编号
     * @return 对应的键值映射或配置快照
     */
    Map<String,Integer> winches(String systemId);
    /**
     * 流式读取周期内已保存批次，供高度统计或导出处理。
     *
     * @param systemId 系统内部编号
     * @param from 查询或统计的起始时间
     * @param to 查询或统计的结束时间
     * @return 符合条件的数据流，调用方使用后需关闭
     */
    java.util.stream.Stream<SavedFrame> periodFrames(String systemId, Instant from, Instant to);
    default <T> T readPeriodFrames(String system,Instant from,Instant to,
                                  java.util.function.Function<java.util.stream.Stream<SavedFrame>,T> consumer) {
        try (var frames=periodFrames(system,from,to)) {
            return consumer.apply(frames);
        }
    }
    /**
     * 读取指定时间范围的日报摘要，供长周期合并。
     *
     * @param systemId 系统内部编号
     * @param from 查询或统计的起始时间
     * @param to 查询或统计的结束时间
     * @return 符合条件的数据集合
     */
    default boolean completeDailyBasis(String system){return false;}
    List<Period> dailyPeriods(String systemId, Instant from, Instant to);
    /**
     * 读取指定时间范围的日高度节点统计，供长周期合并。
     *
     * @param systemId 系统内部编号
     * @param from 查询或统计的起始时间
     * @param to 查询或统计的结束时间
     * @return 符合条件的数据集合
     */
    List<Height> dailyHeights(String systemId, Instant from, Instant to);
    default List<Height> dailyActualHeights(String systemId,Instant from,Instant to) { return List.of(); }
    List<Period> monthlyPeriods(String systemId,Instant from,Instant to);
    List<Height> monthlyHeights(String systemId,Instant from,Instant to,boolean actual);
    /**
     * 按工作版本保存重建后的周期摘要及高度节点统计。
     *
     * @param work 待重建的周期范围及版本
     * @param periods 本次重建得到的周期摘要
     * @param heights 本次重建得到的高度节点统计
     */
    void storePeriod(PeriodWork work, List<Period> periods, List<Height> heights);
    /** 月报的两种展示口径应在同一版本、同一事务发布。 */
    void storeMonth(PeriodWork work,List<Period> periods,List<Height> display,
                    List<Height> actual,List<Height> dayMeans);
    default void storePeriod(PeriodWork work,List<Period> periods,List<Height> heights,List<Height> actualHeights) {
        storePeriod(work,periods,heights);
    }
    /**
     * 按周期类型、时间范围和统计对象读取周期摘要。
     *
     * @param deviceId 通信设备内部编号
     * @param type 周期类型或导出类型
     * @param from 查询或统计的起始时间
     * @param to 查询或统计的结束时间
     * @param scopeId 统计对象标识，用于区分系统、设备和测量来源
     * @return 符合条件的数据集合
     */
    List<Period> periods(String deviceId, String type, Instant from, Instant to, String scopeId);
    /**
     * 读取指定周期及对象按统一高度节点汇总的曲线。
     *
     * @param deviceId 通信设备内部编号
     * @param type 周期类型或导出类型
     * @param start 自然周期起始时间
     * @param scopeId 统计对象标识，用于区分系统、设备和测量来源
     * @return 符合条件的数据集合
     */
    List<Height> heights(String deviceId, String type, Instant start, String scopeId);
    /**
     * 读取设备运行参数及其保存、同步或现场生效状态。
     *
     * @param deviceId 通信设备内部编号
     * @return 对应的查询结果、保存结果或操作状态
     */
    com.company.project.domain.bo.StoredSettingsBo settings(String deviceId);
    /**
     * 校验预期版本并持久保存运行参数及相应操作审计。
     *
     * @param command 已生成操作编号和幂等请求号的业务命令
     * @param expectedVersion 预期配置版本，用于并发更新校验
     * @param settings 需要持久保存的运行参数
     * @return 对应的查询结果、保存结果或操作状态
     */
    com.company.project.domain.bo.StoredSettingsBo saveSettings(CleaningCommand command, long expectedVersion, CleaningSettingsBo settings);
    /**
     * 读取已登记的通信设备内部编号。
     *
     * @return 符合条件的数据集合
     */
    List<String> deviceIds();
    /**
     * 按通信设备内部编号查找所属系统内部编号。
     *
     * @param deviceId 通信设备内部编号
     * @return 所属系统内部编号
     */
    String systemId(String deviceId);
    /**
     * 读取本机两路传感器已保存的阈值及版本。
     *
     * @param deviceId 通信设备内部编号
     * @param winchId 动力设备内部编号
     * @return 对应的查询结果、保存结果或操作状态
     */
    com.company.project.domain.bo.StoredThresholdsBo thresholds(String deviceId,String winchId);
    /**
     * 校验预期版本并保存本机两路传感器阈值及相应操作审计。
     *
     * @param command 已生成操作编号和幂等请求号的业务命令
     * @param winchId 动力设备内部编号
     * @param version 预期保存版本，用于并发更新校验
     * @param values 需要保存的阈值或高度节点集合
     * @return 对应的查询结果、保存结果或操作状态
     */
    com.company.project.domain.bo.StoredThresholdsBo saveThresholds(CleaningCommand command,String winchId,long version,
            List<com.company.project.domain.bo.StoredThresholdsBo.Value> values);
    /**
     * 读取设备用于运行计算的持久配置快照。
     *
     * @param deviceId 通信设备内部编号
     * @return 对应的键值映射或配置快照
     */
    Map<String,Object> configuration(String deviceId);
    /**
     * 持久保存设备配置快照，供后续运行和启动恢复使用。
     *
     * @param deviceId 通信设备内部编号
     * @param configuration 需要保存的配置键值快照
     */
    void saveConfiguration(String deviceId, Map<String,Object> configuration);
    /**
     * 持久保存远程操作申请及其处理状态。
     *
     * @param command 已生成操作编号和幂等请求号的业务命令
     * @param state 需要持久保存的操作处理状态
     */
    void saveOperation(CleaningCommand command, CleaningCommandStatusBo state);
    default boolean reserveOperation(CleaningCommand command,CleaningCommandStatusBo initial) {
        if (operation(command.deviceId(),command.requestId(),null).isPresent()) return false;
        saveOperation(command,initial);
        return true;
    }
    default boolean claimParameterSubmission(CleaningCommand command,CleaningCommandStatusBo initial) {
        if (operation(command.deviceId(),command.requestId(),null)
                .filter(receipt->"SETTINGS_REQUEST_REGISTERED".equals(receipt.code())).isEmpty()) return false;
        saveOperation(command,initial);
        return true;
    }
    default Optional<CleaningCommandStatusBo> rejectUnsubmittedParameter(CleaningCommand command,CleaningCommandStatusBo initial) {
        return Optional.empty();
    }
    /**
     * 将PLC反馈确认的参数和操作状态保存为现场生效版本。
     *
     * @param command 已生成操作编号和幂等请求号的业务命令
     * @param status 现场反馈对应的操作状态
     * @param value 需要保存或确认生效的运行参数
     */
    default void confirmSettings(CleaningCommand command, CleaningCommandStatusBo status, CleaningSettingsBo value) {
        throw new UnsupportedOperationException("参数生效持久化未配置");
    }
    /**
     * 读取等待现场反馈确认的参数命令。
     * <p>默认实现返回空结果，正式数据由实现类提供。</p>
     *
     * @return 符合条件的数据集合
     */
    default List<CleaningCommand> unconfirmedCommands(){return List.of();}
    /**
     * 按目标设备及请求号或操作编号查询远程操作状态。
     *
     * @param deviceId 通信设备内部编号
     * @param requestId 原请求的幂等编号
     * @param commandCode 平台操作编号
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<CleaningCommandStatusBo> operation(String deviceId, String requestId, String commandCode);
    default boolean operationHidden(String deviceId, String requestId, String commandCode) { return false; }
    /**
     * 登记后台导出任务，并处理请求幂等。
     *
     * @param task 需要保存的持久导出任务
     * @return 对应的查询结果、保存结果或操作状态
     */
    com.company.project.domain.bo.ExportTaskBo createExport(com.company.project.domain.bo.ExportTaskBo task);
    /**
     * 按设备、操作账号、导出类型和状态分页读取持久导出任务。
     *
     * @param deviceId 通信设备内部编号
     * @param operator 操作账号标识，用于导出任务访问约束
     * @param type 周期类型或导出类型
     * @param state 需要筛选的任务状态
     * @param offset 从0开始的分页偏移量
     * @param limit 本次最多读取的记录条数
     * @return 符合条件的数据分页及总条数
     */
    Page<com.company.project.domain.bo.ExportTaskBo> exports(String deviceId,String operator,String type,String state,int offset,int limit);
    default Page<com.company.project.domain.bo.ExportTaskBo> exportsForTypes(String deviceId, String operator,
            List<String> types, String state, int offset, int limit) {
        var page = exports(deviceId, operator, null, state, offset, limit);
        var entries = page.entries().stream().filter(task -> types.contains(task.exportType())).toList();
        return new Page<>(entries, entries.size());
    }
    /**
     * 按设备、操作账号和任务编号读取持久导出任务。
     *
     * @param deviceId 通信设备内部编号
     * @param operator 操作账号标识，用于导出任务访问约束
     * @param code 需要查询的导出任务编号
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<com.company.project.domain.bo.ExportTaskBo> export(String deviceId,String operator,String code);
    /**
     * 按文件存储实例标识领取一个待处理导出任务。
     *
     * @param storeId 生成和保存导出文件的存储实例标识
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<com.company.project.domain.bo.ExportTaskBo> claimExport(String storeId);
    /**
     * 保存导出进度、状态和已发布文件信息。
     *
     * @param task 需要保存的持久导出任务
     */
    void updateExport(com.company.project.domain.bo.ExportTaskBo task);
    /** 仅允许领取当前任务的存储实例重试尚未确认的状态。 */
    void retryExportResult(com.company.project.domain.bo.ExportTaskBo task);
    /**
     * 恢复指定文件存储实例遗留的导出任务状态。
     *
     * @param storeId 生成和保存导出文件的存储实例标识
     * @param now 本次恢复任务的当前时间
     */
    void recoverExports(String storeId,Instant now);
    /**
     * 在一致的数据库导出快照上下文中执行读取动作。
     *
     * @param action 在一致快照内执行的导出读取动作
     */
    void exportSnapshot(Runnable action);
    /**
     * 读取已保存的单轮高度曲线缓存。
     *
     * @param deviceId 通信设备内部编号
     * @param recordCode 运行记录编号；可选筛选时为空表示不限定
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<List<Height>> runHeightCache(String deviceId,String recordCode);
    /** 已结束自动轮的同批代表点系统总力。 */
    default List<Height> savedRepresentativeTotals(String deviceId, String recordCode) { return List.of(); }
    /**
     * 按版本保存单轮高度曲线缓存，供重复查询使用。
     *
     * @param deviceId 通信设备内部编号
     * @param recordCode 运行记录编号；可选筛选时为空表示不限定
     * @param version 预期保存版本，用于并发更新校验
     * @param values 需要保存的阈值或高度节点集合
     */
    void cacheRunHeights(String deviceId,String recordCode,long version,List<Height> values);
    /**
     * 检查指定时间范围的周期统计是否已完成重建。
     *
     * @param deviceId 通信设备内部编号
     * @param type 周期类型或导出类型
     * @param from 查询或统计的起始时间
     * @param to 查询或统计的结束时间
     * @return 统计已就绪返回true，否则返回false
     */
    boolean statisticsReady(String deviceId,String type,Instant from,Instant to);
}
