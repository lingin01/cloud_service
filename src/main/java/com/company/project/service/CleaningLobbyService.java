package com.company.project.service;

import com.company.project.domain.bo.CleaningCommandStatusBo;
import com.company.project.domain.bo.CleaningSettingsViewBo;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.param.cleaning.*;
import java.util.Optional;

/** 用户大厅：协调安全检查、清洗操作及查询，不处理设备协议报文。 */
public interface CleaningLobbyService {
    /**
     * 校验并提交远程急停申请，返回当前处理状态。
     *
     * @param request 控制操作请求参数
     * @return 急停命令当前状态及供后续查询的编号
     */
    CleaningCommandStatusBo emergencyStop(EmergencyStopParam request);
    /**
     * 提交运行参数写入申请，返回处理状态，现场生效需结合反馈确认。
     *
     * @param request 控制操作请求参数
     * @return 参数命令的当前受理或拒绝状态
     */
    CleaningCommandStatusBo updateSettings(SettingsUpdateParam request);
    /**
     * 按目标设备查询最近一次实时快照。
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<TelemetrySample> queryRealtime(CleaningOperationContext context);
    Optional<com.company.project.domain.bo.plc.NextStartReading> nextStartTime(CleaningOperationContext context);
    /** 从该设备已加载的保存参数中读取首轮启动时分，供首页回显。 */
    Optional<java.time.LocalTime> savedStartTime(CleaningOperationContext context);
    default java.util.Map<String,com.company.project.domain.bo.LastMeasuredHeight> lastMeasuredHeights(CleaningOperationContext context) { return java.util.Map.of(); }
    void acceptRealtimeSnapshot(com.company.project.domain.bo.plc.PlcDeviceSnapshotBo snapshot);
    /**
     * 读取设备运行参数及其保存、同步或现场生效状态。
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     * @return 目标设备的兼容参数视图
     */
    CleaningSettingsViewBo querySettings(CleaningOperationContext context);
    /**
     * 按目标设备及请求号或操作编号查询远程操作状态。
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     * @param requestId 原请求的幂等编号
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<CleaningCommandStatusBo> queryOperation(CleaningOperationContext context, String requestId);
    /**
     * 按目标设备和平台操作编号查询命令状态。
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     * @param commandCode 平台操作编号
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<CleaningCommandStatusBo> queryOperationByCommandCode(CleaningOperationContext context, String commandCode);
    /**
     * 接收PLC读取快照，交由业务流程更新实时数据及识别运行和告警。
     *
     * @param snapshot PLC读取快照，含设备编号、采样时间和点位值
     */
    void acceptDeviceSnapshot(com.company.project.domain.bo.plc.PlcDeviceSnapshotBo snapshot);
    /**
     * 处理PLC协议写入结果，更新远程命令状态及审计处理。
     *
     * @param result PLC写入结果或运行结果筛选条件
     */
    void acceptDeviceWriteResult(com.company.project.domain.bo.plc.PlcOperationResultBo result);
    /**
     * 查询当前进程内设备样本数量、极值和平均值等统计。
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     * @return 目标设备在本进程中的累计采样统计
     */
    com.company.project.domain.bo.statistics.CleaningStatisticsBo queryStatistics(CleaningOperationContext context);
    /**
     * 读取页面系统映射，用于公开编号解析和系统访问校验。
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     * @param systemCode 页面使用的系统公开编号
     * @param permission 要求具备的权限标识
     * @return 账号获准访问的系统档案
     */
    com.company.project.domain.bo.page.PageSystemBo pageSystem(CleaningOperationContext context,
            String systemCode, String permission);
    /**
     * 读取系统映射集合，供调用方筛选可访问系统。
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     * @return 当前账号可读取的系统档案列表
     */
    java.util.List<com.company.project.domain.bo.page.PageSystemBo> pageSystems(CleaningOperationContext context);
    /**
     * 取得已绑定目标设备或系统的历史只读查询入口。
     * <p>默认实现返回null，调用方需判断该能力是否已启用。</p>
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     * @return 已绑定系统或设备的历史查询入口
     */
    default com.company.project.domain.bo.telemetry.HistoryReader history(CleaningOperationContext context) { return null; }
    /**
     * 取得已绑定账号和系统的导出访问入口。
     * <p>默认实现返回null，调用方需判断该能力是否已启用。</p>
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     * @return 已绑定系统和账号的导出访问入口
     */
    default com.company.project.domain.bo.ExportAccess exports(CleaningOperationContext context) { return null; }
    /**
     * 读取设备运行参数及其保存、同步或现场生效状态。
     * <p>默认实现返回null，调用方需判断该能力是否已启用。</p>
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     * @return 平台保存值、PLC 生效值和关联回执
     */
    default com.company.project.domain.bo.StoredSettingsBo storedSettings(CleaningOperationContext context) { return null; }
    /** 查询当前账号和设备是否处于允许保存运行参数的窗口。 */
    default String parameterEditBlockedReason(CleaningOperationContext context) { return "参数设置条件未确认"; }
    /**
     * 读取本机两路传感器已保存的阈值及版本。
     * <p>默认实现返回null，调用方需判断该能力是否已启用。</p>
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     * @param winchId 动力设备内部编号
     * @return 目标设备的平台阈值与已确认的现场阈值
     */
    default com.company.project.domain.bo.StoredThresholdsBo thresholds(CleaningOperationContext context,String winchId) { return null; }
    /**
     * 校验预期版本并保存本机两路传感器阈值及相应操作审计。
     * <p>默认实现返回null，调用方需判断该能力是否已启用。</p>
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     * @param winchId 动力设备内部编号
     * @param version 预期保存版本，用于并发更新校验
     * @param values 需要保存的阈值或高度节点集合
     * @return 已保存的平台阈值、版本及关联操作
     */
    default com.company.project.domain.bo.StoredThresholdsBo saveThresholds(CleaningOperationContext context,String winchId,long version,
            java.util.List<com.company.project.domain.bo.StoredThresholdsBo.Value> values) { return null; }
    /**
     * 保存运行参数版本并交给清洗服务提交下发任务，返回当前处理状态。
     * <p>默认实现返回null，调用方需判断该能力是否已启用。</p>
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     * @param version 预期保存版本，用于并发更新校验
     * @param value 需要保存或确认生效的运行参数
     * @return 平台保存值、现场生效值及本次下发的回执
     */
    default com.company.project.domain.bo.StoredSettingsBo saveSettings(CleaningOperationContext context,long version,
            com.company.project.domain.bo.CleaningSettingsBo value) { return null; }
    default com.company.project.domain.bo.StoredSettingsBo saveSettings(SettingsUpdateParam request) {
        return saveSettings(request.context(),request.expectedVersion(),request.settings());
    }
}
