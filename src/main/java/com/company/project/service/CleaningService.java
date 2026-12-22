package com.company.project.service;
import com.company.project.domain.bo.*;
import com.company.project.domain.param.cleaning.*;
import java.util.Optional;
import com.company.project.domain.bo.plc.*;

/** 清洗业务入口：接收 PLC 快照和写应答，提供实时查询，并编排急停、运行参数及拉力阈值操作。 */
public interface CleaningService {
    default boolean allowsReports(java.time.Instant now, boolean dailyOnly) { return false; }
    default boolean hasActiveAutomaticRun(String source) { return false; }
    default <T> T withAutomaticRunState(java.util.function.Supplier<T> action) { return action.get(); }
    default void finishInterruptedManualWork(String source) { }
    default boolean prepareAlarmState(String source) { return true; }
    default boolean hasPendingAlarmWrites(String source) { return false; }
    default void expireRuntimeRuns(java.time.Instant now) { }
    default void expireRuntimeRuns(java.time.Instant now, java.util.Set<String> sourcesWithPendingHistory) {
        expireRuntimeRuns(now);
    }
    /**
     * 接收PLC读取快照，交由业务流程更新实时数据及识别运行和告警。
     *
     * @param snapshot PLC读取快照，含设备编号、采样时间和点位值
     */
    void acceptDeviceSnapshot(PlcDeviceSnapshotBo snapshot);
    /**
     * 处理PLC协议写入结果，更新远程命令状态及审计处理。
     *
     * @param result 含原操作、写应答结果及已确认写入次数的 PLC 结果
     */
    void acceptDeviceWriteResult(PlcOperationResultBo result);
    /**
     * 提交远程急停申请。通过操作编号继续查询写应答和现场反馈。
     *
     * @param request 目标设备、操作者、请求编号和急停原因
     * @return 当前命令状态
     */
    CleaningCommandStatusBo emergencyStop(EmergencyStopParam request);
    /**
     * 兼容入口：校验业务参数及待机条件后提交写入，现场生效由读回值确认。
     *
     * @param request 目标设备、操作者、请求编号、预期版本及运行参数
     * @return 当前命令状态
     */
    CleaningCommandStatusBo updateSettings(SettingsUpdateParam request);
    /**
     * 按目标设备查询最近一次实时快照。
     *
     * @param deviceId 通信设备内部编号
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<TelemetrySample> latest(String deviceId);
    default Optional<TelemetrySample> displaySample(String deviceId) { return latest(deviceId); }
    Optional<com.company.project.domain.bo.plc.NextStartReading> nextStartTime(String deviceId);
    default java.util.Map<String,com.company.project.domain.bo.LastMeasuredHeight> lastMeasuredHeights(String deviceId) { return java.util.Map.of(); }
    void acceptRealtimeSnapshot(com.company.project.domain.bo.plc.PlcDeviceSnapshotBo snapshot);
    /**
     * 读取设备运行参数及其保存、同步或现场生效状态。
     *
     * @param deviceId 通信设备内部编号
     * @return 兼容参数视图，包含同步状态以及收到写应答的参数副本
     */
    CleaningSettingsViewBo settings(String deviceId);
    /**
     * 按目标设备及原请求编号查询远程操作状态。
     *
     * @param deviceId 通信设备内部编号
     * @param requestId 原请求的幂等编号
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<CleaningCommandStatusBo> operation(String deviceId, String requestId);
    /**
     * 按目标设备和平台操作编号查询命令状态。
     *
     * @param deviceId 通信设备内部编号
     * @param commandCode 平台操作编号
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<CleaningCommandStatusBo> operationByCommandCode(String deviceId, String commandCode);
    /**
     * 读取页面系统映射，用于公开编号解析和系统访问校验。
     *
     * @param systemCode 页面使用的系统公开编号
     * @return 公开系统编号及其设备映射
     */
    com.company.project.domain.bo.page.PageSystemBo pageSystem(String systemCode);
    /**
     * 读取系统映射集合，供调用方筛选可访问系统。
     *
     * @return 已配置的公开系统与 PLC 映射列表
     */
    java.util.List<com.company.project.domain.bo.page.PageSystemBo> pageSystems();
    /**
     * 保存运行参数版本并提交下发任务，返回保存和反馈状态。
     * <p>默认实现返回null，调用方需判断该能力是否已启用。</p>
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     * @param version 预期保存版本，用于并发更新校验
     * @param value 待保存和下发的运行参数
     * @return 平台保存值、PLC 生效值及关联的命令回执
     */
    default StoredSettingsBo saveStoredSettings(CleaningOperationContext context,long version,CleaningSettingsBo value) { return null; }
    default StoredSettingsBo saveStoredSettings(SettingsUpdateParam request) {
        return saveStoredSettings(request.context(),request.expectedVersion(),request.settings());
    }
    /** 返回当前参数设置受限的原因，允许时返回空值。 */
    default String parameterEditBlockedReason(String deviceId) { return "参数设置条件未确认"; }
    /**
     * 校验预期版本，保存本机两路传感器的平台阈值及相应操作审计。
     * <p>默认实现返回null，调用方需判断该能力是否已启用。</p>
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     * @param winchId 动力设备内部编号
     * @param version 预期保存版本，用于并发更新校验
     * @param values 两路传感器各自的提示阈值和保护值
     * @return 保存后的阈值版本、值及关联操作
     */
    default StoredThresholdsBo saveStoredThresholds(CleaningOperationContext context,String winchId,long version,
            java.util.List<StoredThresholdsBo.Value> values) { return null; }
}
