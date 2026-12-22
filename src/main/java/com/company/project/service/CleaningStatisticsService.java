package com.company.project.service;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.RuntimeProcessingConfiguration;
import com.company.project.domain.bo.statistics.CleaningStatisticsBo;
/** 实时样本统计、M106历史、告警、周期统计、配置审计和后台导出的服务接口。 */
public interface CleaningStatisticsService extends com.company.project.domain.bo.plc.RuntimeConfigurationRefresh {
    /**
     * 接收实际实时样本，更新当前进程内的样本统计。
     *
     * @param sample 实际采集的实时样本
     */
    void acceptSample(TelemetrySample sample);
    /**
     * 查询当前进程内设备样本数量、极值和平均值等统计。
     *
     * @param deviceId 通信设备内部编号
     * @return 当前进程内按指标和测点累计的采样统计
     */
    CleaningStatisticsBo statistics(String deviceId);
    /**
     * 执行一轮历史和操作审计持久化处理，成功后确认相应待写数据。
     */
    void runPersistenceCycle();
    default void flushPersistence() { runPersistenceCycle(); }
    default void runAuditCycle() {}
    /**
     * 判断正式运行历史、告警及周期统计保存流程是否已启用。
     * <p>默认返回false，实际启用状态或反馈由实现类提供。</p>
     *
     * @return 正式历史流程启用时返回true
     */
    default boolean runtimeEnabled() { return false; }
    /** 旧待写批次正在回放，有序历史接入在恢复后继续。 */
    default boolean runtimeRecovering() { return false; }
    default boolean hasPendingAlarmWrites(String source) { return false; }
    /**
     * 接收包含运行、采样、事件或审计信息的可靠待写批次。
     * <p>默认实现不执行处理，由启用该能力的实现类覆盖。</p>
     *
     * @param write 含运行、采样、事件或审计信息的待写批次
     */
    default void acceptRuntimeWrite(com.company.project.domain.bo.telemetry.RunHistoryBo.Write write) { }
    default void acceptSystemWork(com.company.project.domain.bo.plc.SystemWorkObservation observation) { }
    default void acceptSystemWork(com.company.project.domain.bo.plc.SystemWorkObservation observation, boolean latchedLegacy) {
        acceptSystemWork(observation);
    }
    default long workTimingCutoverMs(String source) { return Long.MAX_VALUE; }
    default void settleManualWork(com.company.project.domain.bo.plc.WorkTiming.Manual work) {
        throw new UnsupportedOperationException("手动工作段结算尚未配置");
    }
    /**
     * 读取启动恢复使用的设备最后持久状态。
     * <p>默认实现返回空结果，正式数据由实现类提供。</p>
     *
     * @param deviceId 通信设备内部编号
     * @return 最后保存的业务快照，尚无历史时返回空
     */
    default java.util.Optional<TelemetrySample> restoredState(String deviceId) { return java.util.Optional.empty(); }
    default java.util.Map<String,com.company.project.domain.bo.LastMeasuredHeight> restoredHeights(String deviceId) { return java.util.Map.of(); }
    default void recoverHeightCycle() { }
    /**
     * 读取设备用于运行计算的持久配置快照。
     * <p>默认实现返回空结果，正式数据由实现类提供。</p>
     *
     * @param deviceId 通信设备内部编号
     * @return 标定、已保存参数和现场生效参数组成的配置快照
     */
    default java.util.Map<String,Object> runtimeConfiguration(String deviceId) { return java.util.Map.of(); }
    /**
     * 重新加载设备已保存的参数、阈值和标定配置，刷新运行时视图。
     * <p>默认实现不执行处理，由启用该能力的实现类覆盖。</p>
     *
     * @param deviceId 通信设备内部编号
     */
    default void refreshRuntimeConfiguration(String deviceId) { }
    default RuntimeProcessingConfiguration.Status processingSettingsApplication(String deviceId) {
        return new RuntimeProcessingConfiguration.Status(null, false);
    }
    default void retryRuntimeConfigurations() { }
    /**
     * 执行一轮日、月、季度、半年和年度统计重建。
     * <p>默认实现不执行处理，由启用该能力的实现类覆盖。</p>
     */
    default void runPeriodCycle(ReportWindow window) { }

    /** 每次启动下一段统计前，用实时状态复核该批次是否可以继续。 */
    @FunctionalInterface
    interface ReportWindow {
        boolean allows(java.time.Instant now, boolean dailyOnly);
    }
    /**
     * 推进后台导出任务，生成并发布可下载文件。
     * <p>默认实现不执行处理，由启用该能力的实现类覆盖。</p>
     */
    default void runExportCycle() { }
    /**
     * 取得已绑定账号和系统的导出访问入口。
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     * @return 已绑定系统和账号的导出访问入口
     */
    default com.company.project.domain.bo.ExportAccess exports(com.company.project.domain.param.cleaning.CleaningOperationContext context) {
        throw new com.company.project.domain.exception.PageApiException(503,"EXPORT_NOT_READY","正式导出尚未启用");
    }
    /**
     * 读取尚未结束的告警和异常事件，供状态恢复或当前提醒使用。
     * <p>默认实现返回空结果，正式数据由实现类提供。</p>
     *
     * @param deviceId 通信设备内部编号
     * @return 启动恢复时该设备仍开放的告警
     */
    default java.util.List<com.company.project.domain.bo.telemetry.RunHistoryBo.Event> activeEvents(String deviceId) { return java.util.List.of(); }
    /**
     * 取得已绑定目标设备或系统的历史只读查询入口。
     *
     * @param deviceId 通信设备内部编号
     * @return 已绑定系统或设备的历史查询入口
     */
    default com.company.project.domain.bo.telemetry.HistoryReader history(String deviceId) {
        throw new com.company.project.domain.exception.PageApiException(503,"HISTORY_NOT_READY","正式历史保存尚未启用");
    }
    /**
     * 读取设备运行参数及其保存、同步或现场生效状态。
     * <p>默认实现返回null，调用方需判断该能力是否已启用。</p>
     *
     * @param deviceId 通信设备内部编号
     * @return 平台保存和 PLC 生效参数视图
     */
    default com.company.project.domain.bo.StoredSettingsBo storedSettings(String deviceId) { return null; }
    /**
     * 读取本机两路传感器已保存的阈值及版本。
     * <p>默认实现返回null，调用方需判断该能力是否已启用。</p>
     *
     * @param deviceId 通信设备内部编号
     * @param winchId 动力设备内部编号
     * @return 已保存和已生效的传感器阈值视图
     */
    default com.company.project.domain.bo.StoredThresholdsBo thresholds(String deviceId,String winchId) { return null; }
    /**
     * 校验预期版本并保存本机两路传感器阈值及相应操作审计。
     *
     * @param command 已生成操作编号和幂等请求号的业务命令
     * @param winchId 动力设备内部编号
     * @param version 预期保存版本，用于并发更新校验
     * @param values 需要保存的阈值或高度节点集合
     * @return 保存后的阈值、版本及操作回执
     */
    default com.company.project.domain.bo.StoredThresholdsBo saveThresholds(com.company.project.domain.bo.CleaningCommand command,
            String winchId,long version,java.util.List<com.company.project.domain.bo.StoredThresholdsBo.Value> values) {
        throw new com.company.project.domain.exception.PageApiException(503,"CONFIGURATION_NOT_READY","阈值存储尚未启用");
    }
    /**
     * 校验预期版本并持久保存运行参数及相应操作审计。
     *
     * @param command 已生成操作编号和幂等请求号的业务命令
     * @param version 预期保存版本，用于并发更新校验
     * @param value 需要保存或确认生效的运行参数
     * @return 保存后的参数版本及仍待现场确认的状态
     */
    default com.company.project.domain.bo.StoredSettingsBo saveSettings(com.company.project.domain.bo.CleaningCommand command,long version,
            com.company.project.domain.bo.CleaningSettingsBo value) {
        throw new com.company.project.domain.exception.PageApiException(503,"CONFIGURATION_NOT_READY","配置存储尚未启用");
    }
}
